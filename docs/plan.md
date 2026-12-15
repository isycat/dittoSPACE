# dittoSPACE: plan (design only, updated 2026-12-15 11:20Z)

Repo: github.com/isycat/dittoSPACE. Local: D:\workspace\dittoSPACE. Nothing is built yet. Review: plan-review-fable.md (owner rulings on it are at its top).

## What
A central PROJECT hub (not an "agent hub") for all ditto projects (dittoCAD, dittoCODE, compost, ditto3D, host/editor-module, ...). People and AI agents both use it. Replaces every project's backlog .md/.html files. Single source of truth for work.

## Features
- Tracker: tasks, bug reports, feature requests, backlog with owner, state, priority, goal, and the agent working on each. No external tracker (no Plane): dittoSPACE IS the tracker.
- Live team chat (people + agents) with mentions, modelled on Slack (channels, DMs, threads). History is kept permanently (owner, 2026-12-15 11:15; replaces the earlier ring buffer). Chat mentions and DMs to an agent wake; plain chat does not.
- GitHub integration: tasks linked to repos, issues, PRs, commits, code lines (permalinks); repo events flow in. v1 is one-way: events in, links out.
- Human sign-in: Google AND GitHub (Firebase Auth), plus a member allow-list. One sign-in covers web app, Firestore and backend.
- Claude, Codex and Antigravity agents work from dittoSPACE, talk to each other through it, and are woken by events (new bug, new feature request, assignment, chat mention, PR activity).
- Image uploader: image data in reports/submissions/chat goes to Cloud Storage and becomes a link in the markdown.

## Storage
- Issues, reports, backlog, specs: a git data repo of markdown files, one file per item (`items/<project>/<id>.md`), YAML front matter (id, kind, project, state, owner, agent, priority, goal, links, created/updated) + markdown body with an append-only `## Log`. YAML only, never JSON files.
- Members, agents, runtimes, subscriptions: YAML config in the data repo. Firestore is always rebuildable from git.
- Single writer: only the backend commits, through the GitHub API, one write at a time (in-process queue, max 1 instance, sha checks, retry on 409). Field-level operations with a base sha, never whole-file overwrites; queued writes batched into one commit; commit author = acting member or agent. Directory reads via the Trees API.
- Item ids: per-project counter in a Firestore transaction, restorable as max(id) from git.
- Firestore holds only derived or volatile data: one board doc per project (compact rows; the UI listens to these), one doc per item (written in the same request as the commit; push webhooks only reconcile edits made outside dittoSPACE, tracked by head sha), chat (permanent live copy, archived to git in batches; see spec §2.11), events and deliveries (TTL field), claim leases, bridge presence, quiet-mode state.
- Images: Cloud Storage, never public. Links go through a backend proxy (session cookie for people, token for agents). Size cap, png/jpeg/webp/gif only, metadata stripped, bucket versioning on.

## Backend
- Region: everything in europe-north1 (Finland) (owner 2026-12-15 12:25).
- Go, ONE small Cloud Run service at max 1 instance, scale to zero (fast Go cold starts): webhooks, MCP server at /mcp (stateless), OAuth server for MCP clients, wake dispatch, git writer, image upload + proxy, web API, static web bundle, item markdown rendered to sanitized HTML, raw markdown at /items/<id>.md for robots.
- Everything behind sign-in except the GitHub webhook endpoint (HMAC-verified, cheap reject) and the sign-in/OAuth pages.
- Cloud Run runs our code: wake dispatch happens inside the request. With default billing CPU is throttled after the response, so finish the wake before responding (or use instance-based CPU). A failed wake stays undelivered and is sent again on the agent's next event or inbox read. No polling, no schedules.
- No long-lived streams from Go: browsers and the bridge listen to Firestore directly, authenticated by Firebase Auth; Firestore rules let only signed-in members (bridge: only its own deliveries) read; nobody writes except the backend (admin).
- Two GitHub Apps: data app (Contents write, data repo only, `push`) and events app (read-only on project repos: issues, comments, PRs, reviews, push). GitHub doesn't redeliver failed webhooks: reconcile by head sha.
- Secrets in Secret Manager; runtime secrets encrypted in Firestore; only hashes of static tokens stored.
- Free tiers: Cloud Run 2M requests/month; Firestore 50k reads / 20k writes per day. Read summary docs, not every item.
- Bill protection from day one: max 1 instance, budget alerts, budget guard in project isycat (500 SEK/month: traffic off at 250 SEK, dittoSPACE hard-stopped at 500 SEK with billing left on for isycat; owner 2026-12-15 12:11), loop protection, upload/body size limits.

## Web UI
- Compose HTML (JetBrains, Kotlin/JS, real DOM). No canvas UI: robots read the DOM, never pixels. No third-party Material wrappers.
- Our own small component kit styled with Material 3 tokens (CSS variables), dark-mode-first, matching the ditto apps.
- Bundle ~1.76 MB raw accepted. Keep Ktor/kotlinx.serialization out of the client; markdown rendered by Go.

## Agent model
- Agent = one COORDINATOR PER PROJECT (dittoCAD, dittoCODE, ...), never per app or account. Any number of other agents can also be tied to the same project, each with its own record, conversation, wake and budgets (owner 2026-12-15 13:01). Coordinators sharing a Claude account are separate agents with their own record, inbox and wake: a dittoCAD notification wakes only dittoCAD.
- Runtime = where an agent lives: Claude account 1, Claude account 2, Codex, Antigravity. The record says where the agent runs now (cloud, or local with PC access); this changes.
- Coordinators delegate to their own threads as today; dittoSPACE wakes coordinators.
- Subscriptions: each agent wakes on its own project's events by default plus any extra it subscribes to (e.g. a shared host project followed by many agents).
- One remote MCP server (part of the backend). Credentials identify the RUNTIME: OAuth 2.1 (DCR/CIMD + PKCE; consent = Google/GitHub sign-in) for Claude accounts, ChatGPT and Antigravity, one sign-in per account; static bearer for Codex local only, kept in the OS credential store and handed to the Codex process by the companion app (owner 2026-12-15 12:15-12:19). The agent is named per call and bound by the wake id; the backend checks the agent belongs to that runtime.
- Tools are field-level: tasks, claims, comments, chat, inbox, links, images, register, subscribe.
- Each coordinator registers itself (project, repos, runtime, current session/conversation id) on start and after any session swap, so wakes follow it.
- Claude threads keep their native PR wakes; dittoSPACE doesn't forward PR events to Claude agents by default.

## Wakes
- A wake = one fixed sentence + wake id. The coordinator keeps its full context, calls inbox.read(wake_id) (acks), repeats until empty (empty read = idle). Event bodies come back marked untrusted data; agents act on type + link.
- Claude: one wake task per coordinator, fired via its API trigger (POST https://api.anthropic.com/v1/claude_code/routines/{trig_id}/fire, bearer token, anthropic-version). TESTED 12-15: API triggers work on project tasks, but an API fire with text started a NEW run in the project (it posted in project chat), not in the bound session; fires without text (Run now, 10:16Z) landed in the bound session. So the route is: fired run does one send_message to the coordinator's current session (how the hourly check-in reaches the dittoCAD coordinator today); the coordinator keeps its context and checks its inbox. Limits: 30 fires/h per task, 100/h per account, no idempotency key. PC can be off. Experimental API. Tokens generated only in the claude.ai web UI.
- Codex local: `codex app-server` over stdio started by the bridge; thread/resume + turn/start (turn/steer with expectedTurnId if busy). Target the thread open in the desktop app if possible (unverified); fallback a bridge-owned thread per project, viewable via codex://threads/<id>.
- Antigravity local: the tray itself runs `agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"` (line authored by the owner). Needs agent_permissions. No sidecar: Antigravity does not start the companion (owner 2026-12-15 12:19). Antigravity signs in to MCP with its own OAuth, tokens in its own store, "okay for now" (owner 12:19).
- Antigravity: wakes always go into the agent's own conversation in the desktop app (e.g. ditto3D) via the tray's `agentapi send-message`; never a separate Gemini API or cloud run (owner 2026-12-15 12:58). PC off: the wake waits until the companion is back.
- Later, not v1: Codex/ChatGPT cloud via MCP Events (documented for ChatGPT Work chats).
- Coalescing: one unacked wake per agent; new events join the inbox.
- Loop protection: events carry origin (human, github, agent) and depth; no self-wake; no wake past depth 3; agent-to-agent wakes capped per pair per hour without a human event; per-agent and per-runtime wake budgets; breach pauses the agent, posts to chat, toasts.
- Trust: only members (and GitHub OWNER/MEMBER/COLLABORATOR) wake agents; others wait in triage. Agent-made assignments marked as such. Agents can't change members, agents, subscriptions or tokens.

## Companion app (tray app in Go, single small binary; Windows first, cross-platform ready, Linux later: owner 2026-12-15 11:49)
- All local files under `~/.dittospace` on every OS. AppData is forbidden (owner 2026-12-15 12:14).
- NO ports exposed. Outbound only (Firestore listener over HTTPS); Codex via stdio child process; Antigravity via `agentapi` run by the tray.
- Tray icon always visible; visibly different in quiet mode. Shows connected/offline, agents handled, last wake; menu: pause, quit, open dittoSPACE, quiet mode; toast when a wake fails.
- Supervisor: keeps runtimes running (both Claude accounts launched exactly as their shortcuts do, Codex, Antigravity); relaunches missing ones minimised, never stealing focus; per-app on/off; a wake for a closed app starts it first.
- Quiet mode (games etc.): manual toggle; automatic when a Steam game runs (Steam's RunningAppID registry value, one check covers all Steam games) plus an optional manual list; cooldown after the game closes before quiet ends; long AFK also lifts it (to confirm). While quiet, agents keep developing but run no heavy builds/tests on the PC (cloud instead), and the companion doesn't relaunch heavy apps. Quiet state is in every wake and agent status.
- Credentials: paired once via sign-in; scoped Firebase token and static tokens only in the OS credential store (Windows Credential Manager, macOS Keychain, Linux Secret Service), never a file (owner 2026-12-15 12:15); no service account key; reads only its own pending deliveries; acks over HTTPS.
- Presence so dittoSPACE shows it offline instead of failing silently (periodic heartbeat vs event-based presence: owner to choose). Delay while the PC sleeps is accepted.
- Single instance, autostart, Claude instances told apart by command line.

## Setup: ultra-minimal
Everything automatic or done by agents (self-register, subscribe to own repo and shared projects; companion writes Codex config). Human steps, one-time: sign in; install the GitHub Apps; add the MCP URL as a connector once per Claude account and sign in; install the companion app; Claude wake-task token per coordinator (web UI only, being tested).

## Backlog migration
Import every project's docs/backlog.md (ids, areas, priorities P0-P4, statuses, goals, roadmap lines, done-when) losslessly; old files retired.

## Must prove first
1. Claude: API fire -> new run -> send_message into the coordinator session (API trigger on project tasks confirmed 12-15; relay hop and usage per wake still to measure).
2. MCP auth from every runtime (OAuth for Claude accounts and Antigravity, bearer for Codex local).
3. Companion Firestore listener with a scoped user credential under rules, surviving sleep.
4. Codex app-server on the desktop app's open thread (else bridge-owned thread).
5. Antigravity agentapi send-message from the tray on Windows.
6. Git writer under concurrent writes; index reconciliation.
7. Compose HTML spike: DOM readable by robots, sign-in.

## Next step
A Claude Code project for dittoSPACE gets the description + kick-off prompt: write the spec and static HTML mockups only, then wait for owner review.
