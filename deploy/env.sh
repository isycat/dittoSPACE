# Loads deploy settings for gcloud commands on an installation that has a deploy.yaml.
# Usage, from repo root:  source deploy/env.sh  [path to deploy.yaml]
# Default file: ~/.dittospace/deploy.yaml (outside the code repo).
DS_DEPLOY_FILE=${1:-${DS_DEPLOY_FILE:-$HOME/.dittospace/deploy.yaml}}
if [ ! -f "$DS_DEPLOY_FILE" ]; then
  echo "env.sh: $DS_DEPLOY_FILE not found; copy deploy/deploy.example.yaml there and fill it in" >&2
  return 1 2>/dev/null || exit 1
fi
_ds() { sed -n "s/^$1:[[:space:]]*\([^#]*\).*/\1/p" "$DS_DEPLOY_FILE" | tr -d '\r"' | sed 's/[[:space:]]*$//' | head -1; }
P=$(_ds gcp_project); R=$(_ds region); BUDGET=$(_ds budget); DB=$(_ds firestore_db)
B=$(_ds state_bucket); DATA_REPO=$(_ds data_repo); WEB_URL=$(_ds web_url); SITE=$(_ds hosting_site); PUBLIC_URL=$(_ds public_url)
AI=$(_ds ai_enabled); AI=${AI:-false}
SEARCH=$(_ds search_engines); SEARCH=${SEARCH:-false}
AUTH_PROVIDERS=$(_ds auth_providers); AUTH_PROVIDERS=${AUTH_PROVIDERS:-google}
DEFAULT_PROJECT=$(_ds default_project); DEFAULT_PROJECT_NAME=$(_ds default_project_name)
unset -f _ds
for v in P R BUDGET DB B; do
  if [ -z "${!v}" ]; then echo "env.sh: $v is empty in $DS_DEPLOY_FILE" >&2; return 1 2>/dev/null || exit 1; fi
done
SA=dittospace-run@$P.iam.gserviceaccount.com
export MSYS2_ARG_CONV_EXCL='/secrets;DS_SECRETS_FILE=;^@^'   # Git Bash only; harmless elsewhere
echo "deploy settings: project $P, region $R, budget $BUDGET, database $DB, AI module $AI"
