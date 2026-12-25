# Deploy dittoSPACE's backend to Cloud Run

Every value that belongs to one deployment (GCP project, region, budget, database, bucket,
URLs) comes from `deploy.yaml`, kept outside the code repo (spec §0). Copy
`deploy/deploy.example.yaml` to `~/.dittospace/deploy.yaml`, fill it in, and
`source deploy/env.sh` before the commands below. The project may host other
services: the budget counts the whole project. It only sends warnings: nothing stops
dittoSPACE or the spending automatically. Run from `backend/` on a machine where `gcloud` is
signed in as the owner. Git Bash syntax.

What gets created (all in one project, all deletable): APIs enabled, one
service account, one private bucket, one secret, one Cloud Run service, one Artifact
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
source deploy/env.sh     # P, R, BUDGET, DB, B, SA from ~/.dittospace/deploy.yaml
gcloud config set project $P

# 1. APIs
gcloud services enable run.googleapis.com cloudbuild.googleapis.com artifactregistry.googleapis.com \
  secretmanager.googleapis.com storage.googleapis.com billingbudgets.googleapis.com \
  cloudbilling.googleapis.com

# 2. Service account for the backend
gcloud iam service-accounts create dittospace-run --display-name "dittoSPACE backend"

# 3. Private bucket for the state snapshot
gcloud storage buckets create gs://$B --location=$R --uniform-bucket-level-access --public-access-prevention
gcloud storage buckets add-iam-policy-binding gs://$B --member=serviceAccount:$SA --role=roles/storage.objectUser

# 4. One YAML secret: the owner key. Never written to a file (no
#    credentials in flat files). The owner key lives only in Secret Manager; read it
#    when needed with the owner's gcloud sign-in:
#    gcloud secrets versions access latest --secret dittospace-secrets | grep owner_key
OK=$(openssl rand -base64 32 | tr -d '\r\n')       # Windows openssl adds \r
echo "owner_key: \"$OK\"" \
  | gcloud secrets create dittospace-secrets --replication-policy=user-managed --locations=$R --data-file=-
unset OK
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

# 4c. Web bundle into the build context. Needed before every deploy from backend/; the image build stops if it is missing.
(cd ../web && ./gradlew --no-daemon jsBrowserDistribution)
rm -rf web-dist && cp -r ../web/build/dist/js/productionExecutable web-dist

# 5. Budget from deploy.yaml, in the billing account's currency [I]. It only e-mails at 10/50/90/100 %; it stops nothing.
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud billing budgets create --billing-account=$BA --display-name="dittoSPACE" --budget-amount=$BUDGET \
  --filter-projects=projects/$P \
  --threshold-rule=percent=0.1 --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0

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
  --set-env-vars DS_SECRETS_FILE=/secrets/ds.yaml,DS_STATE_GCS=$B/proof/state.yaml,DS_PUBLIC_URL=$URL,DS_FIREBASE_PROJECT_ID=$P,DS_FIREBASE_API_KEY=$KEY,DS_OWNER_GOOGLE=$OWNER_GOOGLE,DS_OWNER_GITHUB_ID=$OWNER_GITHUB_ID,DS_AUTH_PROVIDERS=${AUTH_PROVIDERS:-google},DS_FIRESTORE_DB=$DB,DS_WAKE_SECRET=projects/$P/secrets/dittospace-wake-tokens,DS_AI_ENABLED=$AI,DS_SEARCH_ENGINES=$SEARCH
gcloud run services describe dittospace --region $R --format='value(status.url,metadata.annotations."run.googleapis.com/urls")'
# If $URL is not in that list, redeploy with --update-env-vars DS_PUBLIC_URL=<the listed URL>.
# Redeploying an existing service: use --update-env-vars, never --set-env-vars. The list above is
# only the first-deploy set; --set-env-vars would drop live settings added later
# (DS_FIRESTORE_PROJECT, DS_DATA_REPO, DS_DATA_APP_ID, DS_CHAT_INDEX_GCS, DS_UPDATE_GCS).
# Check the path rewrite did not happen: both lines must show /secrets/ds.yaml exactly.
gcloud run services describe dittospace --region $R --format=yaml | grep -n "ds.yaml"

# 7. Smoke test
curl -s $URL/health
curl -s $URL/ | grep -c '<title>dittoSPACE'                          # expect 1
curl -s -o /dev/null -w '%{http_code}\n' -X POST -d '{"idToken":"x"}' $URL/api/session   # expect 401
curl -s $URL/.well-known/oauth-authorization-server | head -c 200; echo
curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'Content-Type: application/json' -d '{}' $URL/mcp     # expect 401
```

Budget e-mails lag behind cost
[V: https://docs.cloud.google.com/billing/docs/how-to/disable-billing-with-notifications].

Tear down everything:
```bash
gcloud billing budgets delete <budget id> --billing-account=$BA   # gcloud billing budgets list --billing-account=$BA
gcloud run services delete dittospace --region $R
gcloud secrets delete dittospace-secrets
gcloud storage rm -r gs://$B
gcloud iam service-accounts delete $SA
gcloud artifacts repositories delete cloud-run-source-deploy --location $R   # only if it held nothing else
```

## Turn the AI module on or off

Robots, MCP, wakes and their pages are off unless the service has `DS_AI_ENABLED=true`. `ai_enabled` in
`deploy.yaml` sets it, at the first deploy above and at every `local-build.ps1 -Deploy`. To change a running service:
`gcloud run services update dittospace --region $R --update-env-vars DS_AI_ENABLED=true`
Any value but `true` or `false` stops the server at start. Turning it off deletes nothing: the stored robots,
wakes and lawbook are there again when it is turned back on.

## Search engines and other bots

Every page and answer carries `X-Robots-Tag: noindex`, and `robots.txt` asks crawlers to stay away; link previews in chat
apps still work. To let search engines list the site, set `search_engines: true` in `deploy.yaml` and deploy the website
and the server. On a running server it is `DS_SEARCH_ENGINES=true`. These are requests that well-behaved bots follow, not
access control: what a visitor can read is decided by sign-in.

## Companion self-update

Clicking Restart in the companion asks the server for a newer build, checks its signature and hash, installs it and
starts it. There is no timer and no sign-in. The public half of the release key is built into the companion, and the
server, its domain and its bucket never hold the private half, so none of them can ship a build of their own.
A build without a release key never updates itself.

One-time setup of the server:
`gcloud run services update dittospace --region $R --update-env-vars DS_UPDATE_GCS=$B/companion-releases/`

**Passing on releases that somebody else signed** needs no key. Put the two files of a GitHub release in the bucket, the
exe first. `<build>` is the `build` number in `latest.json`:
```bash
gcloud storage cp dittospace-companion.exe gs://$B/companion-releases/<build>/dittospace-companion.exe
gcloud storage cp latest.json gs://$B/companion-releases/latest.json
```

**Publishing your own builds** needs your own key. `companion/scripts/release-key.ps1` makes it, saves it in Windows
Credential Manager and copies it to Secret Manager or a password manager; its first lines list the commands.
Then
`companion/scripts/release.ps1 -Bucket <bucket>/companion-releases/` builds and signs `origin/dev` on this PC and
uploads it.

Companions that are already installed accept only the key they were built with. After a change of key, everyone installs
the next build by hand.

Check: `curl -s $URL/companion/update/latest.json`.
