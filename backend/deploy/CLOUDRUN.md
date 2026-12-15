# Deploy the proof stub to Cloud Run

Owner approved Cloud Run in her existing `isycat` GCP project, with a budget guard
of about USD 50 a month (500 SEK, the billing account's currency) (2026-12-15). `isycat` also hosts her package repo
(`isycat-repo`, Artifact Registry): the budget counts the whole project, and
the hard stop at 100 % removes billing from all of `isycat`, package repo
included. She chose this knowingly over a separate project. Run from
`backend/` on a machine where `gcloud` is signed in as the owner. Git Bash
syntax.

What gets created (all in one project, all deletable): APIs enabled, two
service accounts, one private bucket, one secret, one Pub/Sub topic and push
subscription, two Cloud Run services (backend and kill switch), one Artifact
Registry repo (made by `--source` deploys), one budget. No grant on the
billing account: unlinking needs only Project Billing Manager + Browser on
the project [V today: https://docs.cloud.google.com/billing/docs/how-to/modify-project].

Region `us-central1`: Cloud Storage's always-free tier only covers some US
regions [V: https://cloud.google.com/storage/pricing#cloud-storage-always-free].

Git Bash on Windows, two fixes before anything else:
- gcloud may pick up a system Python and fail at start. Point it at its bundled one:
  `export CLOUDSDK_PYTHON='D:\Program Files\Google Cloud SDK\google-cloud-sdk\platform\bundledpython\python.exe'`
  (path on the owner's PC).
- Git Bash rewrites arguments that look like POSIX paths (`/secrets/ds.yaml` becomes
  `E:/Program Files/git/secrets/ds.yaml`). The `MSYS2_ARG_CONV_EXCL` export below
  stops that for the two arguments that need it; step 6 checks the result.

```bash
P=isycat
export MSYS2_ARG_CONV_EXCL='/secrets;DS_SECRETS_FILE='   # Git Bash only; harmless elsewhere
R=us-central1
SA=dittospace-run@$P.iam.gserviceaccount.com
B=$P-dittospace-proof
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

# 4. One YAML secret: owner key + signing key. The owner key stays on this PC.
mkdir -p ~/.dittospace && chmod 700 ~/.dittospace
openssl rand -base64 32 | tr -d '\n' > ~/.dittospace/owner-key.txt
KEY=$(openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt)
{ echo "owner_key: \"$(cat ~/.dittospace/owner-key.txt)\""; echo "signing_key_pem: |"; echo "$KEY" | sed 's/^/  /'; } > ~/.dittospace/secrets.yaml
gcloud secrets create dittospace-secrets --replication-policy=automatic --data-file=$HOME/.dittospace/secrets.yaml
rm ~/.dittospace/secrets.yaml
gcloud secrets add-iam-policy-binding dittospace-secrets --member=serviceAccount:$SA --role=roles/secretmanager.secretAccessor

# 5. Kill switch BEFORE the backend (bill protection from day one, spec §10).
#    Budget → Pub/Sub topic → push to the kill-switch service:
#    ≥ 50 % sets the backend's ingress to internal (soft stop, R24),
#    ≥ 100 % removes billing from the project
#    [V: https://docs.cloud.google.com/billing/docs/how-to/disable-billing-with-notifications].
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud pubsub topics create dittospace-budget
#    Kill-switch rights, all on this project only: update Cloud Run services (and act
#    as the backend's service account to do so), and unlink billing
#    (resourcemanager.projects.deleteBillingAssignment via Project Billing Manager).
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/run.developer --condition=None
gcloud iam service-accounts add-iam-policy-binding $SA --member=serviceAccount:$KSA --role=roles/iam.serviceAccountUser
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/billing.projectManager --condition=None
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/browser --condition=None
#    Same image, kill-switch mode, private (no unauthenticated calls), simulate first.
gcloud run deploy dittospace-kill --source . --region $R --service-account $KSA \
  --no-allow-unauthenticated --max-instances 1 --min-instances 0 --memory 256Mi --cpu-throttling --timeout 60 \
  --set-env-vars DS_MODE=killswitch,DS_KILL_PROJECT=$P,DS_KILL_REGION=$R,DS_KILL_SERVICE=dittospace,DS_KILL_BUDGET=dittoSPACE,DS_KILL_SIMULATE=true
KURL=$(gcloud run services describe dittospace-kill --region $R --format='value(status.url)')
gcloud run services add-iam-policy-binding dittospace-kill --region $R --member=serviceAccount:$KSA --role=roles/run.invoker
gcloud pubsub subscriptions create dittospace-budget-push --topic dittospace-budget \
  --push-endpoint=$KURL --push-auth-service-account=$KSA --ack-deadline=60
#    Budget about USD 50 a month (owner, 2026-12-15). The amount must be in the billing
#    account's currency [I]; her account is in SEK, so 500SEK. E-mails at 10/50/90/100 %.
BUDGET=${BUDGET:-500SEK}
gcloud billing budgets create --billing-account=$BA --display-name="dittoSPACE" --budget-amount=$BUDGET \
  --filter-projects=projects/$P \
  --threshold-rule=percent=0.1 --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0 \
  --notifications-rule-pubsub-topic=projects/$P/topics/dittospace-budget
#    Test in simulate mode: a fake 120 % notification must log both SIMULATE lines.
gcloud pubsub topics publish dittospace-budget \
  --message='{"budgetDisplayName":"dittoSPACE","costAmount":12,"budgetAmount":10,"currencyCode":"USD"}'
sleep 20
gcloud logging read 'resource.type="cloud_run_revision" AND resource.labels.service_name="dittospace-kill" AND jsonPayload.msg:"killswitch"' --limit 10 --freshness 5m --format='value(jsonPayload.msg)'
#    Expect "killswitch SIMULATE: would set ingress internal" and "... would disable billing".
#    Then arm it:
gcloud run services update dittospace-kill --region $R --update-env-vars DS_KILL_SIMULATE=false

# 6. Deploy the backend. Bill guards: one instance max, scale to zero,
#    request-based CPU, 512 MiB, 60 s timeout.
N=$(gcloud projects describe $P --format='value(projectNumber)')
URL=https://dittospace-$N.$R.run.app
gcloud run deploy dittospace --source . --region $R --service-account $SA \
  --max-instances 1 --min-instances 0 --concurrency 40 --memory 512Mi --cpu 1 --cpu-throttling --timeout 60 \
  --allow-unauthenticated \
  --set-secrets /secrets/ds.yaml=dittospace-secrets:latest \
  --set-env-vars DS_SECRETS_FILE=/secrets/ds.yaml,DS_STATE_GCS=$B/proof/state.yaml,DS_PUBLIC_URL=$URL
gcloud run services describe dittospace --region $R --format='value(status.url,metadata.annotations."run.googleapis.com/urls")'
# If $URL is not in that list, redeploy with --update-env-vars DS_PUBLIC_URL=<the listed URL>.
# Check the path rewrite did not happen: both lines must show /secrets/ds.yaml exactly.
gcloud run services describe dittospace --region $R --format=yaml | grep -n "ds.yaml"

# 7. Smoke test
curl -s $URL/healthz
curl -s $URL/.well-known/oauth-authorization-server | head -c 200; echo
curl -s -o /dev/null -w '%{http_code}\n' -X POST $URL/mcp     # expect 401
```

After a soft stop, turn traffic back on with
`gcloud run services update dittospace --region $R --ingress all`.
After a hard stop, billing must be re-linked by hand in the console; check that
nothing was deleted.

Caveats from Google's guide: budget notifications lag behind cost, so the cap
is not guaranteed; removing billing stops every service in the project,
free tier included, and resources might be irretrievably deleted.
Unverified [I]: that the budget service can publish to the topic without an
extra grant (gcloud is expected to set it up when the topic is attached).

Tear down everything:
```bash
gcloud billing budgets delete <budget id> --billing-account=$BA   # gcloud billing budgets list --billing-account=$BA
gcloud projects remove-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/billing.projectManager
gcloud projects remove-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/browser
gcloud projects remove-iam-policy-binding $P --member=serviceAccount:$KSA --role=roles/run.developer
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
