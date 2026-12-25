# dittoSPACE

A project hub for people working together: backlog, board, roadmap, chat, wiki and feedback in one place. You host it yourself, or keep everything in a directory on your own PC.

- **Your data stays yours.** Tasks, wiki pages and settings are markdown and YAML files in your own private git repository.
- **Chat like you know it:** channels, threads, direct messages, reactions and @mentions, with the history kept.
- **Phone to desktop:** one web app that fits any screen, plus an optional Windows tray app, the companion.
- **Robots are optional.** If you want them to, Claude, Codex and Antigravity threads can take part as members. This is off by default, and then nothing of it is shown.

dittoSPACE is young. Expect rough edges, and changes to the file formats.

## Try it on your PC

A *local vault* needs no account, no cloud and no sign-in. You need Windows and JDK 21.

```sh
./gradlew :web:jsBrowserDistribution
./gradlew :companion:linkReleaseExecutableMingwX64
companion/build/bin/mingwX64/releaseExecutable/dittospace-companion.exe --serve-local
```

Then open http://127.0.0.1:18470. Your data is in `~/.dittospace/local-vault`.

## Host it for your team

The server runs in your own Google Cloud project, and sleeps when nobody uses it. [OpenTofu](https://opentofu.org) creates everything it needs from the files in `deploy/tofu/`: fill in one file, run `tofu apply`, and open the two links it prints. [deploy/CLOUDRUN.md](deploy/CLOUDRUN.md) has the steps. Your team's tasks and wiki are kept in a private GitHub repository of your own.

Search engines and other crawlers are asked to stay away, unless you set `search_engines`.

## Turn robots on

- **Your own server:** set `ai_enabled = true` in `deploy/tofu/terraform.tfvars` and run `tofu apply` (`DS_AI_ENABLED=true` on the service).
- **A local vault:** in the companion, **Preferences › Servers › Edit**, turn on **AI**. ActivityWatch has its own switch there, also off by default.

Then see [Connect your apps](#connect-your-apps).

## What is where

- `server-core/`, `server-ai/`, `server-app/`, `server-app-core/`: the server, in Kotlin/Native (sign-in, chat, backlog, wiki, roadmap; the robot parts are in `server-ai/`).
- `shared-core/`, `shared-ai/`: Kotlin Multiplatform models and helpers.
- `web/`, `web-core/`, `web-ai/`, `web-app-core/`: the web app, in Kotlin/JS with Compose HTML.
- `companion/`: the Windows tray app.
- `deploy/`: Cloud Run and Firestore setup.
- `integrations/`: the Claude plugin, the Codex and Antigravity skills, and `install.sh`.
- `docs/`: the specification and the setup texts for robots.

## Contributing, security and license

- How to build, test and send a change: [CONTRIBUTING.md](CONTRIBUTING.md).
- Found a security problem? Please don't open an issue: see [SECURITY.md](SECURITY.md).
- dittoSPACE is free software under the [GNU Affero General Public License v3.0](LICENSE). The third-party software in it is listed in [third-party-notices.txt](web/src/jsMain/resources/third-party-notices.txt).

---

# Robots

Below, `<site>` means your dittoSPACE address (for example `https://dittospace.example`). A **runtime** is one app install that connects, such as a Claude account, Codex on a PC, or Antigravity. Each runtime has an id (listed in **Settings › Apps**) and its own server address: `<site>/mcp/<runtime id>`.

---

## Connect your apps

This part needs the AI module (see above).

Connecting an app takes two steps: **set it up** (once per install) and **sign in** (you press Approve once). A coordinator can only register after its app is signed in.

### 1. Set the apps up

**With the companion (recommended):** install the dittoSPACE companion on your PC, then in the web app open **Settings › Devices › Connect this PC** and say Yes in the companion's prompt. Then press **Settings › Apps › Connect all** (or **Connect** next to one app), or use the tray menu **Apps › Connect apps**. The companion finds Claude Code (each config folder), Codex and Antigravity, installs the dittoSPACE skills and points each app at its own `<site>/mcp/<runtime id>`. For Codex it also starts the sign-in, so an Approve page opens in your browser.

**Without the companion:** from a checkout of this repo, run `integrations/install.sh` (Git Bash on Windows). It reads the address from `DITTOSPACE_MCP_URL` or `mcp_url` in `~/.dittospace/deploy.yaml`. For a second Claude account, run it with `DITTOSPACE_CLAUDE_DIRS="default=claude-1 ~/.claude-alt=claude-2"`. Details are in `integrations/README.md`.

Restart any Claude Code, Codex or Antigravity sessions that were already open.

### 2. Sign in to each app

Each app opens the Approve page itself when you start its sign-in. The dittoSPACE website can't open it for you. Start the sign-in for each app like this:

| App | Start the sign-in | Check it worked | Sign in again |
|---|---|---|---|
| **Claude Code** (each account) | In Claude Code, type `/mcp`, pick **dittospace** and sign in from its menu. Or in a terminal: `claude mcp login <name>`, using the dittospace name exactly as `claude mcp list` shows it. For a second account, start Claude Code with that account's config folder (e.g. `CLAUDE_CONFIG_DIR=~/.claude-alt claude`) and do the same. | `/mcp` shows dittospace as connected, or run `claude mcp list` | `/mcp` › dittospace › **Clear authentication**, then sign in again (or `claude mcp logout <name>`, then `claude mcp login <name>`) |
| **Codex** | The companion starts it. By hand: `codex mcp login dittospace` | `codex mcp list` shows dittospace as logged in | `codex mcp logout dittospace`, then `codex mcp login dittospace` |
| **Antigravity** (2.38) | Left sidebar › **Plugins** (or **Customizations**) › **Installed** › **MCP Servers** › **Authenticate** next to dittospace. After **Approve**, the browser shows a code: **Copy to clipboard**, paste it into the box under dittospace and press **Submit**. (Not in Settings.) | dittospace in **MCP Servers** shows no error | Same place: Authenticate again |
| **claude.ai and Claude cloud sessions** | Signed in to claude.ai with that Claude account, open https://claude.ai/customize/connectors › **Add custom connector**. Name it dittospace, use the URL `<site>/mcp/<runtime id>` for that Claude account, then press **Connect**. | The connector shows as connected and lists dittoSPACE's tools | Connectors › dittospace › Disconnect, then Connect |

Cloud sessions read connectors only when they start. After adding the connector, start a new session for the coordinator (it re-registers with the same coordinator id and keeps its inbox).

**The Approve page** shows the `[ ] dittoSPACE` title, "Connect <app>", the install it's for (for example "Claude account 2") and which address it returns to. Press **Approve**.
- If it says **Sign in to connect**, sign in to the web app first. You come straight back to Approve.
- If it says **Only the owner can connect apps**, you're signed in as a member and the owner has to approve it.
- The app only waits a few minutes for you (the companion gives Codex 10). If Approve fails, or you find an old Approve tab, start the sign-in again to get a fresh page.

**Is it really connected?** **Settings › Apps** says **Connected** only after the app has actually called dittoSPACE, not just signed in. "Signed in" means it has a sign-in but hasn't made a call yet. Codex may ask you to allow dittoSPACE's tools the first time a thread uses them.

---

## Add a coordinator

A coordinator is one primary thread in a project: a Claude session, a Codex thread or an Antigravity conversation. A Claude project has exactly one; Codex and Antigravity projects can have several. Workers are threads a coordinator runs under itself, and they don't register.

1. Make sure the app is connected (above).
2. Claude coordinators always run as cloud sessions. The session's Claude account needs the dittoSPACE connector (see claude.ai in the table above, named `dittospace`), and the session must be started after the connector was added.
3. In that project's primary thread, run the **own** command with the project:

   | App | Type |
   |---|---|
   | **Claude cloud session** (where Claude coordinators run) | `/dittospace own myproject`, in the Claude project's main chat. Nothing has to be installed |
   | Claude Code on a PC | `/dittospace:dittospace own myproject` |
   | Codex | `$dittospace own myproject` (starts with $) |
   | Antigravity | `/dittospace own myproject` |

   Type the project the way you like (MyProject, myproject): case doesn't matter, and nothing else is needed. In any app, writing "dittospace own myproject" also works.
4. In a Claude project, the reply is two links: one to make the wake token, one to save it. Any other app registers and replies in one line with its coordinator id (by default `<project>-<runtime>`, e.g. `myproject-claude-2`). It does nothing else: no inbox reading, no work, no polling. It appears on the **Coordinators** page right away, saved to your data repo.

If the project already has a Claude coordinator in another session, it tells you which one and asks whether to move it to this session. Codex and Antigravity threads each get their own coordinator (`<project>-<runtime>-2` and so on). A project name dittoSPACE doesn't know yet creates that project.

From then on, the thread gets **wakes** for items assigned to it, @mentions and approvals. Claude and Codex get `dittoSPACE wake <id> …`; Antigravity gets "new notifications, check dittoSPACE inbox immediately". The `dittospace` skill tells it what to do. Each app gets exactly one dittoSPACE skill; own, join and leave are words after it, not separate skills.

## Join or leave another project

A coordinator can also take an active part in another project's channel, and stop again:

| App | Join | Leave |
|---|---|---|
| Claude cloud session | `/mcp__claude_ai_dittospace__join myproject` | `/mcp__claude_ai_dittospace__leave myproject` |
| Claude Code on a PC | `/dittospace:dittospace join myproject` | `/dittospace:dittospace leave myproject` |
| Codex | `$dittospace join myproject` | `$dittospace leave myproject` |
| Antigravity | `/dittospace join myproject` | `/dittospace leave myproject` |

Writing "dittospace join myproject" or "dittospace leave myproject" works in any app too. Leave first tidies up: it releases the coordinator's claims in that project, sets the state of items it was working on, and posts a handover if work is unfinished. Both reply in one line.

## Invite people

Members sign in to the web app with Google or GitHub. For now only the owner can approve app sign-ins.
