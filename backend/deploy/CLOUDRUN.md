# Deploy dittoSPACE's backend to Cloud Run

Every value that belongs to one deployment (GCP project, region, budget, database, bucket,
URLs) comes from `deploy.yaml`, kept outside the code repo (spec §0). Copy
`deploy/deploy.example.yaml` to `~/.dittospace/deploy.yaml`, fill it in, and
`source deploy/env.sh` before the commands below. The project may host other
services: the budget counts the whole project, but the guard only ever stops
dittoSPACE and never touches billing. At 50 % of the budget the backend's ingress
goes internal; at 100 % its public access is removed and the Firestore rules go
deny-all. Nothing is deleted. Run from `backend/` on a machine where `gcloud` is
signed in as the owner. Git Bash syntax.

What gets created (all in one project, all deletable): APIs enabled, two
service accounts, one private bucket, one secret, one Pub/Sub topic and push
subscription, two Cloud Run services (backend and kill switch), one Artifact
Registry repo (made by `--source` deploys), one budget. No billing rights for
anyone new.

Every regional resource goes in `region` from deploy.yaml. Cloud Storage's always-free tier
covers US regions only [V: https://cloud.google.com/storage/pricing]; the state object is a few KB.

Git Bash on Windows, two fixes before anything else:
- gcloud may pick up a system Python and fail at start. Point it at its bundled one:
  `export CLOUDSDK_PYTHON='<Cloud SDK folder>\google-cloud-sdk\platform\bundledpython\python.exe'`.
- Git Bash rewrites arguments that look like POSIX paths (`/secrets/ds.yaml` becomes
  `E:/Program Files/git/secrets/ds.yaml`). The `MSYS2_ARG_CONV_EXCL` export below
  stops that for the two arguments that need it (env.sh sets it); step 6 checks the result.

```bash
source deploy/env.sh     # P, R, BUDGET, DB, B, SA, KSA from ~/.dittospace/deploy.yaml
gcloud config set project $P

# 1. APIs
gcloud services enable run.googleapis.com cloudbuild.googleapis.com artifactregistry.googleapis.com \
  secretmanager.googleapis.com storage.googleapis.com billingbudgets.googleapis.com \
  pubsub.googleapis.com cloudbilling.googleapis.com

# 2. Service accounts: one for the backend, one for the kill switch
gcloud iam service-accounts create dittospace-run --display-name "dittoSPACE backend"
gcloud iam service-accounts create dittospace-kill --display-name "dittoSPACE budget kill switch"
KSA=dittospace-kill@$P.iam.gserviceaccount.com

# 3. Private bucket for the state snapshot
gcloud storage buckets create gs://$B --location=$R --uniform-bucket-level-access --public-access-prevention
gcloud storage buckets add-iam-policy-binding gs://$B --member=serviceAccount:$SA --role=roles/storage.objectUser

# 4. One YAML secret: owner key + signing key. Never written to a file (owner rule:
#    no credentials in flat files). The owner key lives only in Secret Manager; read it
#    when needed with the owner's gcloud sign-in:
#    gcloud secrets versions access latest --secret dittospace-secrets | grep owner_key
OK=$(openssl rand -base64 32 | tr -d '\r\n')       # Windows openssl adds \r
KEY=$(openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt | tr -d '\r')
{ echo "owner_key: \"$OK\""; echo "signing_key_pem: |"; echo "$KEY" | sed 's/^/  /'; } \
  | gcloud secrets create dittospace-secrets --replication-policy=user-managed --locations=$R --data-file=-
unset OK KEY
gcloud secrets add-iam-policy-binding dittospace-secrets --member=serviceAccount:$SA --role=roles/secretmanager.secretAccessor

# 4b. Firebase: Firestore database $DB, web app, Google
#     sign-in, authorised domain, rules. Only the named database is used, never "(default)".
gcloud services enable firestore.googleapis.com firebaserules.googleapis.com identitytoolkit.googleapis.com
gcloud firestore databases create --database=$DB --location=$R --type=firestore-native --delete-protection
#     Web app "dittoSPACE" and Google sign-in: POST firebase.googleapis.com/v1alpha/firebase:provisionFirebaseApp,
#     the call behind `firebase deploy --only auth` (firebase-tools 15.40.0); it makes the OAuth client itself.
#     Authorised domains (Identity Toolkit admin v2 config): <project>.firebaseapp.com and the service's host.
#     Own domain (optional, custom_domain in deploy.yaml): POST firebasehosting.googleapis.com/v1beta1/
#     projects/$P/sites/$SITE/customDomains?customDomainId=<domain>, add the DNS records in its
#     requiredDnsUpdates (a CNAME to $SITE.web.app plus the _acme-challenge TXT), and add the domain to
#     the authorised domains. The __session cookie is host-only, so it works on any domain unchanged.
#     Rules: deploy/firestore.rules, released as cloud.firestore/$DB (Firebase Rules API).
#     Indexes: deploy/firestore.indexes.json (chat history, threads, announcements), e.g.
#     firebase deploy --only firestore:indexes with "database": $DB in the firestore block.
#     GitHub sign-in (optional, auth_providers in deploy.yaml): one GitHub OAuth App (not the data App, which
#     has write rights on the data repo) at https://github.com/settings/applications/new with
#       Application name: dittoSPACE    Homepage URL: $WEB_URL
#       Authorization callback URL: https://$P.firebaseapp.com/__/auth/handler  (the authDomain the web app uses)
#     Then turn on the GitHub provider with its Client ID and a new client secret. The secret goes only into
#     Firebase Auth, never into a file: either Firebase console > Authentication > Sign-in method > GitHub, or
#     POST identitytoolkit.googleapis.com/admin/v2/projects/$P/defaultSupportedIdpConfigs?idpId=github.com
#     with {"enabled":true,"clientId":...,"clientSecret":...} (PATCH ...defaultSupportedIdpConfigs/github.com
#     ?updateMask=enabled,clientId,clientSecret if it exists). Firebase keeps one account per email, so a
#     GitHub sign-in whose email already signs in with Google is linked on the next Google sign-in (web app).
#     Members match GitHub sign-ins by numeric github_id (owner: DS_OWNER_GITHUB_ID below) or verified email.
#     The backend may only read users, set claims and create session cookies:
gcloud iam roles create dittospaceSession --project $P --title "dittoSPACE session check" --stage GA \
  --permissions firebaseauth.users.get,firebaseauth.users.update,firebaseauth.users.createSession
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$SA --role=projects/$P/roles/dittospaceSession --condition=None

# 4c. Web bundle into the build context. Needed before every deploy from backend/, the kill
#     switch included (same image); the image build stops if it is missing.
(cd ../web && ./gradlew --no-daemon jsBrowserDistribution)
rm -rf web-dist && cp -r ../web/build/dist/js/productionExecutable web-dist

# 5. Kill switch BEFORE the backend (bill protection from day one, spec §10).
#    Budget → Pub/Sub topic → push to the kill-switch service:
#    ≥ 50 % sets the backend's ingress to internal (soft stop, R24),
#    ≥ 100 % also removes allUsers from the backend's invoker role and sets the
#    Firestore database's rules to deny-all (hard stop).
#    Billing is never touched.
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud pubsub topics create dittospace-budget
#    Kill-switch rights: change the backend service's ingress and IAM policy
#    (roles/run.admin), and act as the backend's service account to update it.
#    Granted after step 6 on the backend service only (see there), so it cannot
#    touch anything else in the project. Here only the actAs grant:
gcloud iam service-accounts add-iam-policy-binding $SA --member=serviceAccount:$KSA --role=roles/iam.serviceAccountUser
#    Rules lock at the hard stop: only these four Firebase Rules permissions.
gcloud iam roles create dittospaceRulesLock --project $P --title "dittoSPACE rules lock" --stage GA \
  --permissions firebaserules.rulesets.create,firebaserules.rulesets.get,firebaserules.releases.get,firebaserules.releases.update
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$KSA --role=projects/$P/roles/dittospaceRulesLock --condition=None
#    Same image, kill-switch mode, private (no unauthenticated calls), simulate first.
gcloud run deploy dittospace-kill --source . --region $R --service-account $KSA \
  --no-allow-unauthenticated --max-instances 1 --min-instances 0 --memory 256Mi --cpu-throttling --timeout 60 \
  --set-env-vars DS_MODE=killswitch,DS_KILL_PROJECT=$P,DS_KILL_REGION=$R,DS_KILL_SERVICE=dittospace,DS_KILL_BUDGET=dittoSPACE,DS_KILL_FIRESTORE_DB=$DB,DS_KILL_SIMULATE=true
KURL=$(gcloud run services describe dittospace-kill --region $R --format='value(status.url)')
gcloud run services add-iam-policy-binding dittospace-kill --region $R --member=serviceAccount:$KSA --role=roles/run.invoker
gcloud pubsub subscriptions create dittospace-budget-push --topic dittospace-budget \
  --push-endpoint=$KURL --push-auth-service-account=$KSA --ack-deadline=60
#    Budget from deploy.yaml, in the billing account's currency [I]. E-mails at 10/50/90/100 %.
gcloud billing budgets create --billing-account=$BA --display-name="dittoSPACE" --budget-amount=$BUDGET \
  --filter-projects=projects/$P \
  --threshold-rule=percent=0.1 --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0 \
  --notifications-rule-pubsub-topic=projects/$P/topics/dittospace-budget
#    Test in simulate mode: a fake 120 % notification must log both SIMULATE lines.
gcloud pubsub topics publish dittospace-budget \
  --message='{"budgetDisplayName":"dittoSPACE","costAmount":12,"budgetAmount":10,"currencyCode":"USD"}'
sleep 20
gcloud logging read 'resource.type="cloud_run_revision" AND resource.labels.service_name="dittospace-kill" AND jsonPayload.msg:"killswitch"' --limit 10 --freshness 5m --format='value(jsonPayload.msg)'
#    Expect "killswitch SIMULATE: would set ingress internal", "... would remove public access"
#    and "... would lock Firestore rules".
#    Then arm it:
gcloud run services update dittospace-kill --region $R --update-env-vars DS_KILL_SIMULATE=false

# 6. Deploy the backend. Bill guards: one instance max, scale to zero,
#    request-based CPU, 512 MiB, 60 s timeout.
N=$(gcloud projects describe $P --format='value(projectNumber)')
URL=${PUBLIC_URL:-https://dittospace-$N.$R.run.app}   # public_url from deploy.yaml when the app has its own domain
#    Public web API key (not a secret) and the owner's Google account (kept out of git):
KEY=$(gcloud run services describe dittospace --region $R --format=yaml | grep -A1 DS_FIREBASE_API_KEY | sed -n 's/.*value: //p')   # first time: Firebase console, Project settings
OWNER_GOOGLE=$(gcloud config get-value account)
#    Owner's numeric GitHub id (kept out of git) and the sign-in buttons to show (auth_providers in deploy.yaml):
OWNER_GITHUB_ID=$(gh api user -q .id)
AUTH_PROVIDERS=$(sed -n 's/^auth_providers:[[:space:]]*\([^#]*\).*/\1/p' "$DS_DEPLOY_FILE" | tr -d ' \r"' | tr ',' ';')   # ; because gcloud splits env vars on commas
# Claude routine fire tokens: one secret, readable and appendable by the service only.
gcloud secrets describe dittospace-wake-tokens >/dev/null 2>&1 || gcloud secrets create dittospace-wake-tokens --replication-policy=user-managed --locations=$R
for role in roles/secretmanager.secretAccessor roles/secretmanager.secretVersionAdder; do
  gcloud secrets add-iam-policy-binding dittospace-wake-tokens --member=serviceAccount:$SA --role=$role >/dev/null
done
# Use `run deploy --source` (stages in run-sources-<project>-$R). If you ever run `gcloud builds submit`
# instead, pass `--region $R --gcs-source-staging-dir gs://run-sources-$P-$R/source`: its default is a US bucket (<project>_cloudbuild).
gcloud run deploy dittospace --source . --region $R --service-account $SA \
  --max-instances 1 --min-instances 0 --concurrency 40 --memory 512Mi --cpu 1 --cpu-throttling --timeout 60 \
  --allow-unauthenticated \
  --set-secrets /secrets/ds.yaml=dittospace-secrets:latest \
  --set-env-vars DS_SECRETS_FILE=/secrets/ds.yaml,DS_STATE_GCS=$B/proof/state.yaml,DS_PUBLIC_URL=$URL,DS_FIREBASE_PROJECT_ID=$P,DS_FIREBASE_API_KEY=$KEY,DS_OWNER_GOOGLE=$OWNER_GOOGLE,DS_OWNER_GITHUB_ID=$OWNER_GITHUB_ID,DS_AUTH_PROVIDERS=${AUTH_PROVIDERS:-google},DS_FIRESTORE_DB=$DB,DS_WAKE_SECRET=projects/$P/secrets/dittospace-wake-tokens
gcloud run services describe dittospace --region $R --format='value(status.url,metadata.annotations."run.googleapis.com/urls")'
# If $URL is not in that list, redeploy with --update-env-vars DS_PUBLIC_URL=<the listed URL>.
# Redeploying an existing service: use --update-env-vars, never --set-env-vars. The list above is
# only the first-deploy set; --set-env-vars would drop live settings added later
# (DS_FIRESTORE_PROJECT, DS_DATA_REPO, DS_DATA_APP_ID, DS_CHAT_INDEX_GCS, DS_BUDGET, DS_UPDATE_GCS).
# Give the kill switch admin rights on this one service only (not project-wide).
gcloud run services add-iam-policy-binding dittospace --region $R --member=serviceAccount:$KSA --role=roles/run.admin
# Check the path rewrite did not happen: both lines must show /secrets/ds.yaml exactly.
gcloud run services describe dittospace --region $R --format=yaml | grep -n "ds.yaml"

# 7. Smoke test
curl -s $URL/health
curl -s $URL/ | grep -c '<title>dittoSPACE'                          # expect 1
curl -s -o /dev/null -w '%{http_code}\n' -X POST -d '{"idToken":"x"}' $URL/api/session   # expect 401
curl -s $URL/.well-known/oauth-authorization-server | head -c 200; echo
curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'Content-Type: application/json' -d '{}' $URL/mcp     # expect 401
```

Turn dittoSPACE back on after a stop:
`gcloud run services update dittospace --region $R --ingress all` and, after a
hard stop, `gcloud run services add-iam-policy-binding dittospace --region $R --member=allUsers --role=roles/run.invoker`,
then put the Firestore rules back by pointing the release at the ruleset it had before the
lock (the newest one is the deny-all ruleset, the one below it the real rules):
```bash
T=$(gcloud auth print-access-token); RA=https://firebaserules.googleapis.com/v1/projects/$P
curl -s -H "Authorization: Bearer $T" "$RA/rulesets?pageSize=5" | grep '"name"'   # newest first [I]
RS=projects/$P/rulesets/<id of the ruleset before the lock>
curl -s -X PATCH -H "Authorization: Bearer $T" -H 'Content-Type: application/json' \
  -d "{\"release\":{\"name\":\"projects/$P/releases/cloud.firestore/$DB\",\"rulesetName\":\"$RS\"}}" \
  "$RA/releases/cloud.firestore/$DB"
```

Budget notifications lag behind cost, so the cap is not guaranteed
[V: https://docs.cloud.google.com/billing/docs/how-to/disable-billing-with-notifications].
**Gap:** spec §10 also wants the hard stop to remove public read on the image bucket
once that bucket exists.
Unverified [I]: that the budget service can publish to the topic without an
extra grant (gcloud is expected to set it up when the topic is attached).

Tear down everything:
```bash
gcloud billing budgets delete <budget id> --billing-account=$BA   # gcloud billing budgets list --billing-account=$BA
gcloud pubsub subscriptions delete dittospace-budget-push
gcloud pubsub topics delete dittospace-budget
gcloud run services delete dittospace-kill --region $R
gcloud iam service-accounts delete $KSA
gcloud run services delete dittospace --region $R
gcloud secrets delete dittospace-secrets
gcloud storage rm -r gs://$B
gcloud iam service-accounts delete $SA
gcloud artifacts repositories delete cloud-run-source-deploy --location $R   # only if it held nothing else
```

## Companion self-update

The backend serves companion builds from a folder in the state bucket and signs
the manifest with `update_key` (base64 32-byte ed25519 seed) from `dittospace-secrets`.
The key never leaves Secret Manager. One-time setup (no temp files):
```bash
CUR=$(gcloud secrets versions access latest --secret dittospace-secrets) && grep -q '^owner_key:' <<<"$CUR" \
  || { echo "could not read the secret; stopping"; unset CUR; false; } &&
grep -q '^update_key:' <<<"$CUR" || printf '%s\nupdate_key: %s\n' "$CUR" "$(head -c32 /dev/urandom | base64 -w0)" \
  | gcloud secrets versions add dittospace-secrets --data-file=-
unset CUR
gcloud run services update dittospace --region $R --update-env-vars DS_UPDATE_GCS=$B/companion-releases/
```
Publish a build made with `companion/scripts/release.sh build`:
`DSP_UPDATE_GCS=$B/companion-releases/ DSP_URL=$URL companion/scripts/release.sh publish`.
That also tells every paired PC to update now (the companion has no update timer).
Check: `curl -s $URL/companion/update/latest.json`.
