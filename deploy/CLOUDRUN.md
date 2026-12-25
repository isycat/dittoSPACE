# Host dittoSPACE for your team

dittoSPACE runs in your own Google Cloud project, and your team's tasks and wiki live in your own private GitHub repository.
The files in [`tofu/`](tofu/) list everything it needs, and [OpenTofu](https://opentofu.org) creates it. You see the whole
list first, and nothing is created until you type `yes`.

The server sleeps when nobody uses it, so a small team should stay in or near Google's free tiers. Google bills you, so
look at the prices of [Cloud Run](https://cloud.google.com/run/pricing) and [Firestore](https://cloud.google.com/firestore/pricing).

## What you need

- A [Google Cloud project](https://console.cloud.google.com/projectcreate) with billing turned on. A new one is best.
- Firebase's terms accepted once with your Google account: open https://console.firebase.google.com, and add Firebase to
  that project if you have never used it.
- A GitHub account.
- [gcloud](https://cloud.google.com/sdk/docs/install) and [OpenTofu](https://opentofu.org/docs/intro/install/) 1.11 or newer on your computer.

## Set it up

1. In a copy of this repository, go to `deploy/tofu`, copy `terraform.tfvars.example` to `terraform.tfvars`, and fill it in.
   It holds no secrets.
2. Sign in to Google (this opens the browser), and hand OpenTofu a token that lasts about an hour:
   ```bash
   gcloud auth login
   export GOOGLE_OAUTH_ACCESS_TOKEN=$(gcloud auth print-access-token)
   ```
   In PowerShell the second line is `$env:GOOGLE_OAUTH_ACCESS_TOKEN = gcloud auth print-access-token`.
3. Create everything:
   ```bash
   tofu init
   tofu apply
   ```
4. It ends with a link. Open it and sign in with Google. The page creates a GitHub App of your own that can open only your data repository. Its key
   goes straight to Google Secret Manager, so there is nothing to copy.

That's it. You are the owner.

If `tofu apply` stops because a Google service was only just turned on, wait a minute and run it again. It goes on where it stopped.

Keep `terraform.tfstate`: it is how OpenTofu knows what it created. It holds no secrets, but it does name your project and the owner.

## Add people

Add them to `config/members.yaml` in the data repository. They can sign in a minute or so later.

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

## Change or update it

Change `terraform.tfvars` and run `tofu apply` again. It shows what will change and asks first. All settings are described in
[`tofu/variables.tf`](tofu/variables.tf).

- **A newer version:** change the number at the end of `image`.
- **Robots:** `ai_enabled = true`. Turning it off again deletes nothing. How to connect them is in the main README, under "Connect your apps".
- **Search engines:** `search_engines = true`. Until then every answer carries `X-Robots-Tag: noindex` and `robots.txt` asks
  crawlers to stay away. Well-behaved bots follow that, but it is not access control: sign-in decides what a visitor can read.

OpenTofu puts back what you change by hand in Google's console, so make changes in the file.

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

**Publishing your own builds** needs your own key. `companion/scripts/release-key.ps1` makes it, saves it in Windows
Credential Manager and copies it to Secret Manager or a password manager; its first lines list the commands.
Then
`companion/scripts/release.ps1 -Bucket <bucket>/companion-releases/` builds and signs `origin/dev` on this PC and
uploads it.

Companions that are already installed accept only the key they were built with. After a change of key, everyone installs
the next build by hand.

Check: `curl -s <your address>/companion/update/latest.json`.

## Take it down

Chat and pictures are protected until you say otherwise:

```bash
tofu apply -var allow_delete=true
tofu destroy -var allow_delete=true
```

Your tasks and wiki stay in the data repository. Firebase stays turned on in the project; deleting the Google Cloud project removes that too.
