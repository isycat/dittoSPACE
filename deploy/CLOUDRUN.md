# Host dittoSPACE for your team

This takes you from nothing to a running dittoSPACE on your own Google Cloud account, with sign-in and your team's data
in a private GitHub repository. The service scales to zero when nobody uses it, so a small team
should stay near the free tiers, but Google bills you, not us: check [Cloud Run](https://cloud.google.com/run/pricing),
[Firestore](https://cloud.google.com/firestore/pricing) and [Cloud Storage](https://cloud.google.com/storage/pricing) prices for your region.

## What you need

- A Google account, and a Google Cloud project with billing turned on. A new project is best: the budget in step 9
  counts everything in the project, and taking dittoSPACE down again is then one command.
- A GitHub account.
- On your computer: [gcloud](https://cloud.google.com/sdk/docs/install), [Docker](https://docs.docker.com/get-docker/),
  [Node.js](https://nodejs.org) 22 or newer, git, and the [GitHub CLI](https://cli.github.com) (`gh`).
- A Bash shell: Terminal on macOS or Linux, Git Bash on Windows.

What you get, all in that one Google Cloud project: a Cloud Run service, a service account, a storage bucket for
pictures, a Firestore database for chat, one secret, a store for the server's image, and a budget that e-mails you.

## 1. Settings

Everything that belongs to your installation goes in one file outside this repository. It holds no secrets.

```bash
git clone <address of this repository> dittospace && cd dittospace
mkdir -p ~/.dittospace && cp -n deploy/deploy.example.yaml ~/.dittospace/deploy.yaml
```

Open `~/.dittospace/deploy.yaml` and fill in `gcp_project`, `region`, `budget`, `state_bucket`, `data_repo`,
`default_project` and `default_project_name`. Leave `public_url` empty for now, and the rest as it is.

Sign in, then load the settings. Run every block below from the root of this repository **in this same shell**. In a new
shell, run the block that starts with `source deploy/env.sh` again first.

```bash
gcloud auth login
gh auth login
```

```bash
source deploy/env.sh
gcloud config set project $P
N=$(gcloud projects describe $P --format='value(projectNumber)')
URL=${PUBLIC_URL:-https://dittospace-$N.$R.run.app}     # where the service will answer
IMAGE=$R-docker.pkg.dev/$P/cloud-run-source-deploy/dittospace-kotlin:latest
firebase() { npx -y firebase-tools@latest "$@"; }           # no install needed
echo "$URL"
```

On Windows, if gcloud fails at start because it found another Python, point it at its own:
`export CLOUDSDK_PYTHON='<Cloud SDK directory>\google-cloud-sdk\platform\bundledpython\python.exe'`.

## 2. Turn on the Google services

```bash
gcloud services enable run.googleapis.com artifactregistry.googleapis.com secretmanager.googleapis.com \
  storage.googleapis.com firestore.googleapis.com firebaserules.googleapis.com identitytoolkit.googleapis.com \
  securetoken.googleapis.com firebase.googleapis.com firebasehosting.googleapis.com \
  cloudbilling.googleapis.com billingbudgets.googleapis.com
```

## 3. The data repository

Tasks, the wiki, projects and the list of people live as text files in a private GitHub repository. Only people in
`config/members.yaml` can sign in, so put yourself there first. Change the name and handle, then run it:

```bash
D=$(mktemp -d)
mkdir "$D/config"
cat > "$D/config/members.yaml" <<EOF
members:
  - id: alex                    # your @handle: lowercase letters, digits and dashes
    name: Alex
    role: owner
    google: $(gcloud config get-value account 2>/dev/null)
EOF
cat > "$D/config/projects.yaml" <<EOF
projects:
  - key: DEMO                   # starts the id of every task: DEMO-1, DEMO-2, ...
    id: $DEFAULT_PROJECT
    name: "$DEFAULT_PROJECT_NAME"
EOF
gh repo create $DATA_REPO --private
gh auth setup-git
git -C "$D" init -b main
git -C "$D" add config
git -C "$D" -c user.name=dittoSPACE -c user.email=setup@example.com commit -m "First member and project"
git -C "$D" push https://github.com/$DATA_REPO.git main
rm -rf "$D"
```

`google` is the Google account you will sign in to dittoSPACE with. If that isn't the one gcloud uses, correct it.

## 4. Let the server into that repository

The server reads and writes the data repository as a GitHub App of your own. Make a webhook secret first:

```bash
HOOK=$(openssl rand -hex 32 | tr -d '\r\n')
echo "Webhook URL:    $URL/github/webhook"
echo "Webhook secret: $HOOK"
```

Open https://github.com/settings/apps/new (for an organisation: its **Settings › Developer settings › GitHub Apps**) and fill in:

- **Name:** anything that is free on GitHub. **Homepage URL:** the address from step 1.
- **Webhook:** active, with the URL and secret above. It tells the server when somebody edits the files by hand.
- **Repository permissions:** Contents: **Read and write**. Metadata: Read-only is added by itself. Nothing else.
- **Subscribe to events:** Push.
- **Where can it be installed:** only on this account.

After **Create GitHub App**, note the **App ID**, click **Generate a private key** (it downloads a `.pem` file), then
**Install App** and choose **only the data repository**.

Now put the three values in Secret Manager. Fill in the first two lines:

```bash
APP_ID=123456
PEM=~/Downloads/my-app.private-key.pem
[ -f "$PEM" ] && { echo "data_app_id: $APP_ID"; echo "data_webhook_secret: $HOOK"; echo "data_app_key_pem: |"; sed 's/^/  /' "$PEM"; } | tr -d '\r' \
  | gcloud secrets create dittospace-secrets --replication-policy=user-managed --locations=$R --data-file=-
```

When that has worked, delete the downloaded key: Secret Manager has the only copy the server needs, and you can always
generate another one on the App's page.

```bash
rm "$PEM"; unset HOOK
```

## 5. The service account and the bucket

The server runs as an account that can do only what is listed here: use Firestore, read its secret, keep pictures in its
bucket, and check and create sign-in sessions.

```bash
gcloud iam service-accounts create dittospace-run --display-name "dittoSPACE server"
gcloud storage buckets create gs://$B --location=$R --uniform-bucket-level-access --public-access-prevention
gcloud storage buckets add-iam-policy-binding gs://$B --member=serviceAccount:$SA --role=roles/storage.objectUser
gcloud secrets add-iam-policy-binding dittospace-secrets --member=serviceAccount:$SA --role=roles/secretmanager.secretAccessor
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$SA --role=roles/datastore.user --condition=None
gcloud iam roles create dittospaceSession --project $P --title "dittoSPACE session check" --stage GA \
  --permissions firebaseauth.users.get,firebaseauth.users.update,firebaseauth.users.createSession
gcloud projects add-iam-policy-binding $P --member=serviceAccount:$SA --role=projects/$P/roles/dittospaceSession --condition=None
```

If a binding says that the service account does not exist, wait a minute and run that line again.

## 6. The database and sign-in

Create the database, add Firebase to the project, and put the access rules and indexes in place. `firebase login` opens
the browser. If `projects:addfirebase` is refused, add the project once by hand at https://console.firebase.google.com
(that is where you accept Firebase's terms), then go on with the next line.

```bash
gcloud firestore databases create --database=$DB --location=$R --type=firestore-native --delete-protection
firebase login
firebase projects:addfirebase $P
firebase apps:create WEB dittoSPACE --project $P
F=$(mktemp -d)
cp deploy/firestore.rules deploy/firestore.indexes.json "$F/"
echo '{"firestore":[{"database":"'$DB'","rules":"firestore.rules","indexes":"firestore.indexes.json"}]}' > "$F/firebase.json"
(cd "$F" && firebase deploy --only firestore --project $P)
rm -rf "$F"
```

Then turn on Google sign-in, in the [Firebase console](https://console.firebase.google.com), under **Authentication**:

1. **Get started**, then **Sign-in method › Google › Enable**. Choose a support e-mail and save.
2. **Settings › Authorised domains › Add domain**: the address from step 1 without `https://`.

Without the second one, the sign-in window closes with `auth/unauthorized-domain`.

## 7. Build the server

One image holds the server and the website. The build runs in Docker on your computer, runs the tests, and needs
about 8 GB of memory for Docker. The first one downloads a lot and takes a while; later ones reuse it.

```bash
gcloud artifacts repositories create cloud-run-source-deploy --repository-format=docker --location=$R
docker build --platform linux/amd64 -f Dockerfile.kotlin -t $IMAGE .
gcloud auth print-access-token | docker login -u oauth2accesstoken --password-stdin https://$R-docker.pkg.dev
docker push $IMAGE
docker logout https://$R-docker.pkg.dev
```

On a computer with an ARM processor, such as a recent Mac, Docker has to emulate and the build is much slower. A PC or a
rented x86 machine is the better place for it.

## 8. Start it

The limits keep the bill small: at most one instance, none when idle.

```bash
KEY=$(firebase apps:sdkconfig WEB --project $P | grep -oE 'AIza[0-9A-Za-z_-]+' | head -1)   # public web key, not a secret
gcloud run deploy dittospace --image $IMAGE --region $R --service-account $SA --allow-unauthenticated \
  --max-instances 1 --min-instances 0 --concurrency 40 --memory 256Mi --cpu 1 --cpu-throttling --timeout 60 \
  --set-secrets /secrets/ds.yaml=dittospace-secrets:latest \
  --set-env-vars "^@^DS_SECRETS_FILE=/secrets/ds.yaml@DS_PUBLIC_URL=$URL@DS_FIREBASE_PROJECT_ID=$P@DS_FIRESTORE_PROJECT=$P@DS_FIRESTORE_DB=$DB@DS_FIREBASE_API_KEY=$KEY@DS_DATA_REPO=$DATA_REPO@DS_IMAGES_BUCKET=$B@DS_AUTH_PROVIDERS=$AUTH_PROVIDERS@DS_BOARD=$DEFAULT_PROJECT@DS_BOARD_NAME=$DEFAULT_PROJECT_NAME@DS_AI_ENABLED=$AI@DS_SEARCH_ENGINES=$SEARCH"
```

`--allow-unauthenticated` lets browsers reach the sign-in page. What anybody can see or do is decided by dittoSPACE's own sign-in.

Check it:

```bash
curl -s $URL/api/health; echo
curl -s $URL/ | grep -c '<title>dittoSPACE'                    # 1
curl -s $URL/config.js; echo                                   # your project id and an apiKey that isn't empty
curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'Content-Type: application/json' -d '{"idToken":"x"}' $URL/api/session    # 401
gcloud run services describe dittospace --region $R --format=yaml | grep ds.yaml    # /secrets/ds.yaml, not a Windows path
```

Then open the address and sign in. You are the owner. If it doesn't work:

| What you see | What to look at |
|---|---|
| The sign-in window closes with `auth/unauthorized-domain` | The authorised domain in step 6. |
| You are not a member | `google` in `config/members.yaml` must be the account you chose; the file must be on the `main` branch; the App must be installed on that repository (step 4). A correction works within a minute or so. |
| Sign-in answers "unavailable" | The `dittospaceSession` role in step 5. |
| Chat stays empty or won't load | The rules and indexes in step 6. New indexes take a few minutes to build. |
| Anything else | `gcloud run services logs read dittospace --region $R --limit 50` |

## 9. A budget

It e-mails you at 10, 50, 90 and 100 % of `budget`, counted over the whole project. It is only a warning: it stops
neither dittoSPACE nor the spending, and the e-mails come later than the cost.

```bash
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud billing budgets create --billing-account=$BA --display-name="dittoSPACE" --budget-amount=$BUDGET \
  --filter-projects=projects/$P \
  --threshold-rule=percent=0.1 --threshold-rule=percent=0.5 --threshold-rule=percent=0.9 --threshold-rule=percent=1.0
```

You're done. Everything below is optional or for later.

## Add people

Add them to `config/members.yaml` in the data repository, on GitHub or in a clone. They can sign in a minute or so later.

```yaml
members:
  - id: alex
    name: Alex
    role: owner
    google: alex@example.com
  - id: sam
    name: Sam
    role: member
    google: sam@example.com
    github_id: 1234567          # only for GitHub sign-in: the "id" at https://api.github.com/users/<login>
```

## Update to a newer version

Every setting stays as it is. On Windows, `deploy/local-build.ps1 -Deploy` does the same in PowerShell, except for the
last step: it leaves the new version without visitors until you run
`gcloud run services update-traffic dittospace --region <region> --to-latest`.

```bash
git pull
docker build --platform linux/amd64 -f Dockerfile.kotlin -t $IMAGE .
gcloud auth print-access-token | docker login -u oauth2accesstoken --password-stdin https://$R-docker.pkg.dev
docker push $IMAGE
docker logout https://$R-docker.pkg.dev
gcloud run deploy dittospace --image $IMAGE --region $R
```

If you use Firebase Hosting (below), publish the website again too. If `deploy/firestore.rules` or
`deploy/firestore.indexes.json` changed, repeat their lines from step 6.

To change one setting, use `gcloud run services update dittospace --region $R --update-env-vars NAME=value`. Don't use
`--set-env-vars` for that: it removes every setting you don't name.

## Your own domain

Firebase Hosting can serve the website from its own network, at `https://<site>.web.app` or on your own domain, and pass
the rest on to Cloud Run.

1. Choose a site name that is free, put it in `deploy.yaml` as `hosting_site`, set `web_url` to `https://<site>.web.app`, and
   set `public_url` to the address people will use (your domain, or the same `web.app` address). Load the settings again (the `source deploy/env.sh` block in step 1).
2. Create the site, linked to the web app from step 6, and publish the website. This needs Java 21:
   ```bash
   APP=$(firebase apps:sdkconfig WEB --project $P | grep -oE '1:[0-9]+:web:[0-9a-f]+' | head -1)
   firebase hosting:sites:create $SITE --app $APP --project $P
   ./gradlew :web:jsBrowserDistribution
   gcloud auth print-access-token | node web/deploy/hosting.mjs
   ```
3. For your own domain: Firebase console, **Hosting**, your site, **Add custom domain**, and add the DNS records it shows.
4. Add the new address to **Authentication › Settings › Authorised domains**, as in step 6.
5. Tell the server: `gcloud run services update dittospace --region $R --update-env-vars DS_PUBLIC_URL=$URL`, and change the
   webhook URL on the page of your GitHub App to `$URL/github/webhook`.

## Sign in with GitHub

1. Make a GitHub **OAuth App** (not the GitHub App from step 4, which can write to your data) at https://github.com/settings/applications/new.
   Its callback URL is `https://<gcp_project>.firebaseapp.com/__/auth/handler`.
2. Firebase console, **Authentication › Sign-in method › GitHub**: enable it with the client id and a new client secret. The
   secret goes nowhere else.
3. Set `auth_providers: google,github` in `deploy.yaml`, load the settings again as in step 1, and run
   `gcloud run services update dittospace --region $R --update-env-vars "^@^DS_AUTH_PROVIDERS=$AUTH_PROVIDERS"`.
   With Firebase Hosting, publish the website again as well.
4. Give each person who uses it a `github_id` in `config/members.yaml`.

Firebase keeps one account per e-mail address, so somebody who already signs in with Google gets the two linked at their next Google sign-in.

## Show commits, pull requests and issues

A second GitHub App, which can only read, brings news from your code repositories into chat and links it to tasks. The server
stores its key itself, in a secret that you create empty:

```bash
gcloud secrets create dittospace-events-app --replication-policy=user-managed --locations=$R
for role in roles/secretmanager.secretAccessor roles/secretmanager.secretVersionAdder; do
  gcloud secrets add-iam-policy-binding dittospace-events-app --member=serviceAccount:$SA --role=$role
done
gcloud run services update dittospace --region $R --update-env-vars DS_EVENTS_APP_SECRET=projects/$P/secrets/dittospace-events-app
```

Then, signed in as the owner, open `<your address>/github/app-manifest/start` and follow GitHub's pages. Install the App on
the code repositories you want to see.

## Turn the AI module on or off

Robots, MCP, wakes and their pages are off unless the service has `DS_AI_ENABLED=true`. To turn them on, set
`ai_enabled: true` in `deploy.yaml` so that later deploys keep it, and give the server a place for the tokens it wakes robots with:

```bash
gcloud secrets create dittospace-wake-tokens --replication-policy=user-managed --locations=$R
for role in roles/secretmanager.secretAccessor roles/secretmanager.secretVersionAdder; do
  gcloud secrets add-iam-policy-binding dittospace-wake-tokens --member=serviceAccount:$SA --role=$role
done
gcloud run services update dittospace --region $R \
  --update-env-vars DS_AI_ENABLED=true,DS_WAKE_SECRET=projects/$P/secrets/dittospace-wake-tokens
```

Any value but `true` or `false` stops the server at start. Turning it off deletes nothing: the stored robots,
wakes and lawbook are there again when it is turned back on. Set `mcp_url` in `deploy.yaml` to your address plus `/mcp`:
`integrations/install.sh` reads it. How to connect the robots is in the main README, under "Connect your apps".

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

One-time setup of the server (`$B`, `$R` and `$URL` come from step 1):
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

## Take it down

If the Google Cloud project holds nothing else, `gcloud projects delete $P` removes all of it. Otherwise:

```bash
BA=$(gcloud billing projects describe $P --format='value(billingAccountName)' | sed 's#billingAccounts/##')
gcloud billing budgets list --billing-account=$BA                 # find the id of the dittoSPACE budget
gcloud billing budgets delete <budget id> --billing-account=$BA
gcloud run services delete dittospace --region $R
gcloud firestore databases update --database=$DB --no-delete-protection
gcloud firestore databases delete --database=$DB                  # chat is gone for good
gcloud storage rm -r gs://$B                                      # and so are the pictures
gcloud secrets delete dittospace-secrets                          # also dittospace-events-app and dittospace-wake-tokens, if you made them
gcloud projects remove-iam-policy-binding $P --member=serviceAccount:$SA --role=roles/datastore.user --condition=None
gcloud projects remove-iam-policy-binding $P --member=serviceAccount:$SA --role=projects/$P/roles/dittospaceSession --condition=None
gcloud iam roles delete dittospaceSession --project $P
gcloud iam service-accounts delete $SA
gcloud artifacts repositories delete cloud-run-source-deploy --location $R    # only if it holds nothing else
```

Your tasks and wiki stay in the data repository. Delete that, the GitHub App, the Firebase web app and the sign-in accounts by hand if you want them gone too.
