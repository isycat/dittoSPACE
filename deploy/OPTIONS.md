# More options for your server

None of this is needed to get started. [CLOUDRUN.md](CLOUDRUN.md) sets the server up.

## Sign in with GitHub too

1. Make a GitHub **OAuth App** at https://github.com/settings/applications/new, with the callback URL
   `https://<project>.firebaseapp.com/__/auth/handler`.
2. Turn on **GitHub** at `https://console.firebase.google.com/project/<project>/authentication/providers`, with that App's client id and a new client secret.
3. Set `github_sign_in = true` and run `tofu apply`.
4. Give each person who uses it a `github_id` in `config/members.yaml`.

## Show commits, pull requests and issues

As the owner, open **Settings › GitHub › Connect GitHub App**. This second App can only read. Install it on the code
repositories you want to see.

## Your own domain

Firebase Hosting serves the website on your domain and passes everything else on to the server.

1. Set `public_url` in `terraform.tfvars` to your address and run `tofu apply`.
2. In the [Firebase console](https://console.firebase.google.com), open **Hosting**, add a site, link it to the web app
   "dittoSPACE", and add your custom domain. Firebase shows the DNS records to create.
3. Copy `deploy/deploy.example.yaml` to `~/.dittospace/deploy.yaml` and fill it in with the same project, region and site.
4. Publish the website, now and after each update. This needs Java 21 and Node.js 22:
   ```bash
   ./gradlew :web:jsBrowserDistribution
   gcloud auth print-access-token | node web/deploy/hosting.mjs
   ```
5. If GitHub was already connected, change the webhook URL on the page of each GitHub App to `<your address>/github/webhook`.

## Build the image yourself

```bash
docker build --platform linux/amd64 -f Dockerfile.kotlin -t ghcr.io/<you>/dittospace:<version> .
docker push ghcr.io/<you>/dittospace:<version>
```

Make the package public on GitHub, because Google fetches it without signing in. It holds only the program, none of your data or settings.

## Deploy your own build with two commands

For an installation with a `deploy.yaml` and Firebase Hosting (see "Your own domain"). The first command needs Linux with
JDK 21, Node.js 22, Docker and Chrome. It tests and builds the pushed commit you are on and prints the SHA-256 of the package:
```bash
node deploy/build.mjs
```
The second needs only Node.js 22 and a signed-in gcloud, so it can run on another computer or in a CI job:
```bash
node deploy/deploy.mjs up build/deploy/package <sha256>
```
It starts the new server without visitors, checks that it answers, sends the visitors over and publishes the website.
`node deploy/deploy.mjs back` undoes that. The comments at the top of both files tell the rest.

## Deploy from GitHub with a tag

Every push to `main` is tested and built. To deploy a commit whose build has passed, run the workflow "Tag a release" on
GitHub's Actions page, or:
```bash
gh workflow run tag.yml -f version=1.2.0          # the latest commit of main; -f commit=<full id> for an older one
```
It writes the tag `release-1.2.0`, and `.github/workflows/deploy.yml` then runs both commands above on that tag. Pushing
the tag yourself does the same. When the new version is live, the server image is published as
`ghcr.io/<owner>/<repository>:1.2.0`. The companion for Windows, macOS and Linux is built, signed and attached to the
tag's GitHub Release. To undo a deploy, run `deploy.mjs back` yourself.

The companion is signed with `COMPANION_RELEASE_KEY`, a secret of the Actions environment `companion-release`. Allow only
tags like `release-*` to use that environment, because whoever has the key can ship an update to every companion. Without
the secret, the server is still deployed and only the companion fails.

GitHub signs in to Google with Workload Identity Federation, so no key is stored. Set it up once:
1. Make a service account for deploys, with these roles and no others: Cloud Run Developer on the `dittospace` service,
   Service Account User on the account the service runs as, Artifact Registry Writer on the repository with the server's
   image, and on the project a custom role with `firebasehosting.sites.get`, `firebasehosting.sites.update`,
   `firebase.clients.get` and `serviceusage.services.use`.
2. Make a workload identity pool with an OIDC provider for `https://token.actions.githubusercontent.com`, the mapping
   `google.subject=assertion.sub,attribute.repository_id=assertion.repository_id`, and this condition with your
   repository's number (`gh api repos/<owner>/<repository> --jq .id`):
   ```
   assertion.repository_id == '<number>' && assertion.ref_type == 'tag' && assertion.ref.startsWith('refs/tags/release-') && assertion.workflow_ref.contains('/.github/workflows/deploy.yml@')
   ```
3. Give `principalSet://iam.googleapis.com/projects/<project number>/locations/global/workloadIdentityPools/<pool>/attribute.repository_id/<number>`
   the role Workload Identity User on that service account.
4. In the repository's Actions secrets, save `DEPLOY_YAML` (the whole file), `GCP_WORKLOAD_IDENTITY_PROVIDER`
   (`projects/<project number>/locations/global/workloadIdentityPools/<pool>/providers/<provider>`) and `GCP_SERVICE_ACCOUNT` (its e-mail address).

### Old server images

Every deploy adds an image to the registry. `deploy.mjs up` removes all but the newest two when you run it yourself. The
account that deploys from GitHub can't, because Artifact Registry Writer may add images but not delete them, and it says
so in the log. Leave it that way, and let the registry clean up by itself. Save this as `cleanup.json`:
```json
[
  {"name": "keep-latest-2", "action": {"type": "Keep"}, "mostRecentVersions": {"keepCount": 2}},
  {"name": "delete-old-untagged", "action": {"type": "Delete"}, "condition": {"tagState": "untagged", "olderThan": "1h"}}
]
```
```bash
gcloud artifacts repositories set-cleanup-policies <repository> --project=<project> --location=<region> --policy=cleanup.json --no-dry-run
```
The rule applies to every image in that repository. Images with a tag stay until you delete them; `deploy.mjs` adds none.

## A preview of main

Every push to `main` can publish the website to a second address, so you can try it before a release. Only the website is
new there. It uses your live server, so what you change in the preview changes your real tasks and chat, and a page that
needs a newer server works only after the release. A second server on the same data is not safe: each server keeps tasks,
wiki pages and message numbers in memory and would overwrite what the other one wrote.

This needs "Deploy from GitHub with a tag" and "Your own domain".
1. In Firebase Hosting, add a second site. It needs no link to a web app. Add your domain for it, such as
   `preview.dittospace.example.com`, and also add that domain under **Authentication › Settings › Authorized domains**.
2. Make a second service account with only the custom role from step 1 above, and Cloud Run Viewer on the `dittospace` service.
3. Make a second workload identity **pool**, not a second provider in the first pool, because the first pool lets this
   repository act as the account that deploys. Use the same mapping, and this condition:
   ```
   assertion.repository_id == '<number>' && assertion.event_name == 'push' && assertion.ref == 'refs/heads/main' && assertion.workflow_ref.contains('/.github/workflows/deploy.yml@')
   ```
   Give that pool's `principalSet` for your repository the role Workload Identity User on the second account.
4. Save the Actions secrets `PREVIEW_SITE` (the site's name), `PREVIEW_WORKLOAD_IDENTITY_PROVIDER` and `PREVIEW_SERVICE_ACCOUNT`.

## Companion self-update

Clicking Restart in the companion asks the server for a newer build, checks its signature and hash, installs it and
starts it. There is no timer and no sign-in. The public half of the release key is built into the companion, and the
server, its domain and its bucket never hold the private half, so none of them can ship a build of their own.
A build without a release key never updates itself.

The server looks for releases in its bucket, `<project>-dittospace`, under `companion-releases/`.

**Passing on releases that somebody else signed** needs no key. Put the two files of a GitHub release in the bucket, the
exe first. `<build>` is the `build` number in `latest.json`:
```bash
gcloud storage cp dittospace-companion.exe gs://<project>-dittospace/companion-releases/<build>/dittospace-companion.exe
gcloud storage cp latest.json gs://<project>-dittospace/companion-releases/latest.json
```
With a `deploy.yaml`, `node deploy/deploy.mjs companion <directory with both files>` does this and checks them first.

**Publishing your own builds** needs your own key. `companion/scripts/release-key.ps1` makes it, saves it in Windows
Credential Manager and copies it to Secret Manager or a password manager; its first lines list the commands.
Then
`companion/scripts/release.ps1 -Bucket <bucket>/companion-releases/` builds and signs `origin/dev` on this PC and
uploads it.

Companions that are already installed accept only the key they were built with. After a change of key, everyone installs
the next build by hand.

Check: `curl -s <your address>/companion/update/latest.json`.
