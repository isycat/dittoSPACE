# Deploy the proof stub to Cloud Run

Owner approved Cloud Run in her `isycat` GCP project (2026-12-15). Run from
`backend/` on a machine where `gcloud` is signed in as the owner. Git Bash
syntax.

What gets created (all in one project, all deletable): APIs enabled, one
service account, one private bucket, one secret, one Cloud Run service, one
Artifact Registry repo (made by `--source` deploys), one budget.

Region `us-central1`: Cloud Storage's always-free tier only covers some US
regions [V: https://cloud.google.com/storage/pricing#cloud-storage-always-free].

```bash
P=<project id>            # the isycat project
R=us-central1
SA=dittospace-run@$P.iam.gserviceaccount.com
B=$P-dittospace-proof
gcloud config set project $P

# 1. APIs
gcloud services enable run.googleapis.com cloudbuild.googleapis.com artifactregistry.googleapis.com \
  secretmanager.googleapis.com storage.googleapis.com billingbudgets.googleapis.com

# 2. Service account (least privilege: only this bucket and this secret)
gcloud iam service-accounts create dittospace-run --display-name "dittoSPACE backend"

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

# 5. Deploy. Bill guards from spec §10: one instance max, scale to zero,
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

# 6. Budget alert, USD 10 a month (spec Q14), emails at 10/50/90/100 %
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud billing budgets create --billing-account=$BA --display-name="dittoSPACE" --budget-amount=10USD \
  --filter-projects=projects/$P \
  --threshold-rule=percent=0.1 --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0

# 7. Smoke test
curl -s $URL/healthz
curl -s $URL/.well-known/oauth-authorization-server | head -c 200; echo
curl -s -o /dev/null -w '%{http_code}\n' -X POST $URL/mcp     # expect 401
```

Not yet in place (spec §10, follow-up): the soft stop at 50 % and the
billing kill switch at 100 % (Pub/Sub + small function). Until then the
guards are max one instance, scale to zero, the budget e-mails and the
stub's own wake budgets.

Tear down everything:
```bash
gcloud run services delete dittospace --region $R
gcloud secrets delete dittospace-secrets
gcloud storage rm -r gs://$B
gcloud iam service-accounts delete $SA
gcloud artifacts repositories delete cloud-run-source-deploy --location $R
```
