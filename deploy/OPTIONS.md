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
JDK 21, Node.js 22 and Docker. It tests and builds the pushed commit you are on and prints the SHA-256 of the package:
```bash
node deploy/build.mjs
```
The second needs only Node.js 22 and a signed-in gcloud, so it can run on another computer or in a CI job:
```bash
node deploy/deploy.mjs up build/deploy/package <sha256>
```
It starts the new server without visitors, checks that it answers, sends the visitors over and publishes the website.
`node deploy/deploy.mjs back` undoes that. The comments at the top of both files tell the rest.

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
