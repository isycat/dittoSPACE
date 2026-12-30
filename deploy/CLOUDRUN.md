# Host dittoSPACE for your team

Three commands, then one page in your browser. It takes about ten minutes, and most of that is waiting for Google.

Everything runs in your own Google Cloud project, and your tasks and wiki are saved in your own private GitHub repository.
[OpenTofu](https://opentofu.org) creates it from the files in [`tofu/`](tofu/). It shows you the whole list first, and
creates nothing until you type `yes`.

The server sleeps when nobody uses it, so a small team should stay in or near Google's free tiers. Google bills you, so look
at the prices of [Cloud Run](https://cloud.google.com/run/pricing) and [Firestore](https://cloud.google.com/firestore/pricing).

## Before you start

Read [Before you put it online](../README.md#before-you-put-it-online). You need:

- A [Google Cloud project](https://console.cloud.google.com/projectcreate) with billing turned on. Use a new, empty one.
- If you have never used [Firebase](https://console.firebase.google.com), open it once and accept its terms.
- An empty, private [GitHub repository](https://github.com/new) for your tasks and wiki, such as `dittospace-data`.
- [gcloud](https://cloud.google.com/sdk/docs/install) and [OpenTofu](https://opentofu.org/docs/intro/install/) 1.11 or newer on your computer.

## Set it up

1. Get a copy of this repository. In `deploy/tofu`, copy `terraform.tfvars.example` to `terraform.tfvars` and fill it in.
   The file says what each line is for. It holds no secrets.
2. In that directory, sign in to Google. Your browser opens:
   ```bash
   gcloud auth login
   export GOOGLE_OAUTH_ACCESS_TOKEN=$(gcloud auth print-access-token)
   ```
   In PowerShell the second line is `$env:GOOGLE_OAUTH_ACCESS_TOKEN = gcloud auth print-access-token`. The token lasts about
   an hour.
3. Create everything:
   ```bash
   tofu init
   tofu apply
   ```
4. Open the link it prints, and follow the page:
   - Sign in with the Google account you wrote under `owner`.
   - Press **Create the GitHub App**, and confirm on GitHub. This App is yours. It is how your server reads and writes the
     repository.
   - Install it, and choose **only** the repository from above.

When the page says **GitHub is connected**, you're done, and you are the owner.

**If something goes wrong**

- `tofu apply` stops because a Google service was only just turned on: wait a minute and run it again. It goes on where it stopped.
- `tofu apply` says you aren't signed in: the hour is over. Run the second line of step 2 again.
- You closed the page halfway: open the link again. It goes on with the step that is missing.
- The App's page on GitHub lists one failed delivery from the moment you created it: that is normal, the server didn't have the
  App's key yet.

Keep the file `terraform.tfstate`. It is how OpenTofu knows what it created. It holds no secrets, but it does name your project
and the owner.

## Add people

Add them on the website, in Settings under People. They can sign in a minute or so later.

You can also list people in `config/members.yaml` in the data repository. Those can only be removed there:

```yaml
members:
  - id: alex
    name: Alex
    role: owner
    google: alex@example.com
  - id: sam
    name: Sam
    role: contributor        # or visitor, for somebody from outside: sees what is public, and their items wait for approval
    google: sam@example.com
    github_id: 1234567          # only for GitHub sign-in: the "id" at https://api.github.com/users/<login>
```

## Change or update it

Change `terraform.tfvars` and run `tofu apply` again. It shows what will change and asks first. All settings are described in
[`tofu/variables.tf`](tofu/variables.tf).

- **A newer version:** change the number at the end of `image`. The versions are listed under "Packages" on this repository's page on GitHub.
- **Robots:** `ai_enabled = true`. Turning it off again deletes nothing. How to connect them is in the main README, under "Connect your apps".
- **Search engines:** `search_engines = true`. Until then every answer carries `X-Robots-Tag: noindex` and `robots.txt` asks
  crawlers to stay away. Well-behaved bots follow that, but it is not access control: sign-in decides what a visitor can read.
- **Privacy page:** `privacy_contact = "Example Ltd (privacy@example.com)"`. The page at `/privacy` then says who runs the site, and
  the sign-in page links to it. Everybody can read it. Set it before you let other people in.

OpenTofu puts back what you change by hand in Google's console, so make changes in the file.

[OPTIONS.md](OPTIONS.md) has the rest: your own domain, sign-in with GitHub, commits and pull requests, building the image
yourself, and updates for the companion.

## Take it down

This deletes the server, the chat and the pictures. The first line takes off the safety catch that protects them:

```bash
tofu apply -var allow_delete=true
tofu destroy -var allow_delete=true
```

Then delete the GitHub App at https://github.com/settings/apps (for an organization, in its settings). Your tasks and wiki
stay in the data repository until you delete that too.

Firebase, Google sign-in and the Google services that were turned on stay in the Google Cloud project. To remove those as well,
delete the project.
