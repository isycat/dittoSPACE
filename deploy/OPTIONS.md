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

1. In `terraform.tfvars`, set `public_url` to your address and `hosting_site` to a name for the site, and run `tofu apply`.
2. `tofu output dns_records` lists the DNS records to create at your domain's provider. It is up to date after each
   `tofu apply`. An empty list means that nothing is left to do.
3. Copy `deploy/deploy.example.yaml` to `~/.dittospace/deploy.yaml` and fill it in with the same project, region and site.
4. Publish the website, now and after each update. This needs Java 21 and Node.js 22:
   ```bash
   ./gradlew :web:jsBrowserDistribution
   gcloud auth print-access-token | node web/deploy/hosting.mjs
   ```
5. If GitHub was already connected, change the webhook URL on the page of each GitHub App to `<your address>/github/webhook`.

## Sign in on your own address

Google and GitHub tell people which address they sign in to. That is `<project>.firebaseapp.com`, until you change it. This
needs Firebase Hosting (see "Your own domain"). Keep to this order, or sign-in stops working.

1. At `https://console.cloud.google.com/auth/clients?project=<project>`, open the web client and add
   `https://<your address>/__/auth/handler` to **Authorized redirect URIs**. Keep the old one.
2. If you use GitHub sign-in, add the same address as another callback URL of your GitHub OAuth App.
3. Set `sign_in_domains = ["<your address>"]` in `terraform.tfvars`, without `https://`, and run `tofu apply`. This also
   allows the address in Firebase Authentication.
4. Set `sign_in_domains` in `~/.dittospace/deploy.yaml` to the same address, and publish the website again.

If another service passes a second address on to the website, list both. It must pass on `/__/auth/` as well, without a redirect.

## A second address

People can use the website at another address than programs do, also under `/space` on a site you already have. Pages opened
at `public_url` then lead to the same page there, and links in wakes, feedback and GitHub's setup use it. MCP, the companion and
webhooks stay at `public_url`, because many programs don't follow a redirect or lose their sign-in on it.

1. Make the new address pass everything on to the server: `/` or `/space/**`, and `/__/auth/**` from Firebase.
2. Do "Sign in on your own address" for it, and check that you can sign in there.
3. Set `main_url`, such as `https://example.com/space`, in `terraform.tfvars` and run `tofu apply`. With a `deploy.yaml`, set
   `main_url` and `public_url` there as well and deploy.

Everybody signs in once more, because a browser keeps sign-ins per address. To go back, empty `main_url` and deploy again.
Browsers don't remember the redirect; a page of the public site can keep it for five minutes.

## Limits behind a proxy

Some limits for people who aren't signed in go by network address: one report in 30 seconds, new accounts, and downloads. With
Firebase Hosting alone visitors are told apart without a setting, but somebody who calls the server's own `run.app` address can
make up an address; the setting closes that too. When another network, such as Cloudflare, passes requests on to Hosting, the
server sees that network's address, and everybody behind it shares these limits.

`trusted_proxies` names every network on the way, as `range=header`, in any order:
```yaml
trusted_proxies: 203.0.113.0/24=Fastly-Client-IP, 198.51.100.0/24=X-Client-Address
```
The server starts at the address that connected to it. If that is in one of the ranges, it goes on with the address in that
network's header, and so on. Headers from any other address are ignored, so nobody can make one up. List all networks, starting
with the addresses Hosting connects from (`remoteIp` in the server's request log), or everybody shares the limits. Never list a
range where others can rent servers.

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

Set it up once, when the server is running on your own domain:

1. Set `deploy_repository_id` in `terraform.tfvars` to the `id` at `https://api.github.com/repos/<owner>/<repository>`, and run
   `tofu apply`. This lets that repository's release tags deploy, without any key.
2. Set `image_repository` in `~/.dittospace/deploy.yaml` to what `tofu output image_repository` prints.
3. In the repository's settings on GitHub, add the secrets that `tofu output github_secrets` prints, and the secret `DEPLOY_YAML`
   with the content of your `deploy.yaml`.
4. The first deploy replaces a server that `deploy.mjs` didn't put there. Allow that once: set the repository variable
   `DEPLOY_REPLACE` to the name of the running revision.

From then on, releases decide which image runs, and `image` in `terraform.tfvars` is no longer used. Settings that you change
with `tofu apply` go live with the next release. Those that are also in `deploy.yaml` must be the same in both. If you ever
delete the server, set `deploy_repository_id = 0` until `tofu apply` has made it again.

The companion also needs a signing key of your own. Without the key, the server is still deployed and only
the companion fails.

### Old server images

Every deploy adds an image to the registry. `deploy.mjs up` removes all but the newest two when you run it yourself, but
not when it runs on GitHub. The registries that OpenTofu makes clean up by themselves. For one that you made yourself, save this as `cleanup.json`:
```json
[
  {"name": "keep-latest-2", "action": {"type": "Keep"}, "mostRecentVersions": {"keepCount": 2}},
  {"name": "delete-old-server-images", "action": {"type": "Delete"}, "condition": {"tagState": "any", "olderThan": "1h", "packageNamePrefixes": ["<image>"]}}
]
```
```bash
gcloud artifacts repositories set-cleanup-policies <repository> --project=<project> --location=<region> --policy=cleanup.json --no-dry-run
```
`<image>` is the name of the server's image in that repository, without the tag. The rule removes old images with that name,
or a name that starts with it, whether they have a tag or not, and leaves other images alone. The registry cleans up from
time to time, so a third image can stay for a while after a deploy.

## A preview of main

Every push to `main` can publish the website to a second address, so you can try it before a release. Only the website is
new there. It uses your live server, so what you change in the preview changes your real tasks and chat, and a page that
needs a newer server works only after the release. A second server on the same data is not safe: each server keeps tasks,
wiki pages and message numbers in memory and would overwrite what the other one wrote.

This needs "Your own domain" and "Deploy from GitHub with a tag". Then set this in `terraform.tfvars`, with a free name and a
domain of your own, and run `tofu apply`:
```hcl
preview = { site = "my-site-preview", domain = "preview.dittospace.example.com" }
```
Create the DNS records that `tofu output dns_records` lists. Add the new secrets that `tofu output github_secrets` prints, and
the secret `PREVIEW_SITE` with the name of the site.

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
