# Owner rulings on this review (2026-12-15, applied in plan.md)
- E3 fix REJECTED: Claude wakes are NOT stateless runs. The coordinator is per project, keeps its full context and checks its dittoSPACE inbox when woken. A wake task can be bound to an existing session (create_trigger persistent_session_id); fallback: the run send_messages the coordinator's session. API trigger on a project task being tested.
- E7 policy concern DROPPED: the Antigravity wake is a fixed line authored by the owner ("new notifications, check dittoSPACE inbox immediately"); Antigravity using a project management site is fine. No Google confirmation or manual mode needed.
- G1/E9: Cloud Run runs our code. Dispatch inside the request (or instance-based CPU); a failed wake stays undelivered and is resent on the next event/inbox read. No extra retry infrastructure.
- E11 accepted: ~1.76 MB Compose HTML bundle is fine.
- Browser Firestore access is via Firebase Auth + rules (one sign-in). Human sign-in: Google AND GitHub.
- Accepted: OAuth for MCP connectors (runtime-level credentials), ack protocol, loop protection, member allow-list, two GitHub Apps, board docs, config in git, image proxy, bill protection (max 1 instance, scale to zero).
- Open: G15 presence (heartbeat vs event-based).

# Review of hub/plan.md (2026-12-15)

Legend: **[V]** = checked today against the vendor's own page (URL given). **[I]** = inferred, not confirmed by a doc. Nothing was built or run.

## Verdict

1. The shape is sound: git as truth, Firestore as rebuildable index, one Go service, per-runtime wake adapters, pull-based inbox.
2. Two assumptions are wrong and block everything: "bearer token per agent" does not work for Claude cloud threads or ChatGPT (both need OAuth), and a Claude fire cannot name a thread.
3. The pipeline needs a retry trigger, an agent ack protocol, and scoped credentials for the bridge before it is safe. All three are fixable inside the owner's constraints.

## Errors

### E1. MCP auth: static bearer does not work for two of four runtimes [V]
- Claude: custom connectors accept OAuth (DCR or CIMD) or no auth. Static headers are "Beta, for a limited set of organizations", entered by an organization Owner. https://claude.com/docs/connectors/building/authentication.md
- Claude project cloud threads get MCP only from the account's claude.ai connectors. A repo `.mcp.json` is not loaded. https://code.claude.com/docs/en/claude-projects.md
- ChatGPT: OAuth 2.1 + PKCE (CIMD or DCR) or noauth. It cannot "present custom API keys". https://developers.openai.com/plugins/build/auth.md
- Codex local: `bearer_token_env_var` works. https://learn.chatgpt.com/docs/extend/mcp.md
- Antigravity: `headers: {Authorization: Bearer ...}` works. https://antigravity.google/docs/mcp.md
- Fix: the hub must be a small OAuth 2.1 authorization server (authorize, token, register or CIMD, PKCE S256, refresh rotation, protected-resource metadata, `401` with `resource_metadata`). Consent screen = Google sign-in by the owner. Keep static bearer for Codex local and Antigravity.
- Claude limits: discovery, registration and token endpoints must answer in 10 s. Redirect URI `https://claude.ai/api/mcp/auth_callback`. ChatGPT redirect `https://chatgpt.com/connector_platform_oauth_redirect`.

### E2. "Token per agent identity" is not possible on Claude or ChatGPT [V + I]
- A connector is per account, not per project [V, same pages]. One Claude account can host several project coordinators. They all share one connector credential.
- Fix: the credential identifies the RUNTIME (Claude account 1, Claude account 2, ChatGPT, Codex local, Antigravity). The agent is a tool argument. The hub checks `agent.runtime == token.runtime`. A wake carries a one-time `wake_id` that binds the call to one agent.

### E3. Claude fire cannot target "the exact thread" [V]
- Fire API: "POSTing to it starts a new run", "Each successful request creates a new session", body has only `text`, response returns a new `claude_code_session_id`. https://platform.claude.com/docs/en/api/claude-code/routines-fire.md
- Routines page: "In a project, a run can continue a thread rather than start a new session." No parameter or rule is documented for which thread or when. Projects page: a scheduled task created from a project "runs as threads in that project". https://code.claude.com/docs/en/routines , https://code.claude.com/docs/en/claude-projects.md
- So the plan line "exact conversation/thread id to wake" is false for Claude. The address is the routine (`trig_...`), nothing finer.
- Fix: do not depend on thread continuity. A Claude wake = a run in the project that reads the hub inbox. State lives in the hub and project memory. Proof 2 then passes either way.
- Verified as stated in the plan: URL, bearer `sk-ant-oat01-`, `anthropic-version`, 65,536 chars, 30/h per routine (shared with Run now), 100/h per account, no idempotency, experimental. Also: `429` has `Retry-After`; overload is `503`; token shown once; API trigger can only be added in the web UI.
- New fact: fire `text` arrives wrapped in `<routine-fire-payload>` and is labelled untrusted. The saved routine prompt must opt in to read it. [V, routines page]

### E4. Claude already wakes threads on PR activity [V]
- "an idle thread wakes up ... when CI fails or a review comment arrives on its pull request." https://code.claude.com/docs/en/claude-projects.md
- Hub PR events to a Claude agent will double-wake and double-spend. Fix: per agent, a flag `pr_events: native | hub`. Default `native` for Claude.

### E5. MCP Events is not documented for Codex [V]
- Availability text: "Work chats on ChatGPT web, in Work chats in the desktop app with Cloud selected". Codex is not mentioned. Based on the "draft MCP Events specification". https://developers.openai.com/plugins/build/mcp-events.md
- Verified as stated: `events/list|subscribe|unsubscribe`, `delivery.url` + `whsec_` secret, Standard Webhooks headers, 256 KiB, one event per request, same event id on retry.
- Missing from the plan: a signed verification challenge before activation; `refreshBefore` renewals; no retry on `410`/`413`; events can arrive out of order; "Polling, streaming, and the draft's gap and terminated control notifications are not supported"; ChatGPT may batch events into one task run.
- The hub POSTs to a client-supplied URL. That is an SSRF hole unless the host is allow-listed.

### E6. Codex app-server: desktop-thread attach is undocumented [V]
- Verified: stdio default; `thread/resume`; `turn/start`; `turn/steer` needs `expectedTurnId` and fails with no active turn; `initialize` first; `--listen unix://` is "Codex's default app-server control socket". WebSocket is "experimental and unsupported". https://learn.chatgpt.com/docs/app-server.md
- The page does not mention the desktop app, or two processes on one thread. Windows support of `unix://` is not stated.
- Risk if assumed: bridge and desktop app both append to one thread log. Treat the fallback (bridge-owned thread) as the plan, attach as a bonus.
- Also on the page: "App-server authentication has never been permitted for commercial or hosted services." Personal local use only.

### E7. Antigravity: `agentapi` is only documented inside a sidecar, and policy is against relaying [V]
- "automatically added to the sidecar's path and available as `agentapi`." Nothing says an outside process can call it. Sidecars are off until enabled in `~/.gemini/config/config.json`. `restart_policy` default is already `always`. Windows is not mentioned. https://antigravity.google/docs/sidecars.md
- So the bridge line "Antigravity via local agentapi" is unproven. The caller must be the sidecar itself.
- Google staff, 2026-10-15: no supported way for third-party agents to inject prompts into an existing consumer-plan conversation; sidecars are for your own scripting and local events; GUI automation can lead to suspension. https://discuss.ai.google.dev/t/supported-automation-into-an-existing-antigravity-conversation-on-a-consumer-plan/188220
- Fix: the wake prompt is a fixed, hub-authored string plus an event id. No agent-written text ever passes through `send-message`. Ask Google about exactly that design before relying on it. Until answered, Antigravity is "manual wake" (inbox badge only).

### E8. Firestore listener billing: one detail wrong [V]
- Verified: 50k reads, 20k writes, 20k deletes per day, 1 GiB, one free database per project. Read charged per doc added or updated in the result set. Minimum one read per query. https://firebase.google.com/docs/firestore/pricing
- The 30-minute rule applies only with offline persistence. "If persistence is disabled" you are charged as a new query on every reconnect. The Go client has no persistence [I]. Cost is still tiny (the result set is near empty).
- Bigger issue: see G2. The Go Firestore client normally uses a service account and bypasses security rules.

### E9. Cloud Run: free tier is right, two usage assumptions are wrong [V]
- Verified: 2M requests, 180,000 vCPU-seconds, 360,000 GiB-seconds per month (request-based), per billing account. https://cloud.google.com/run/pricing
- "CPU is only allocated during request processing." Goroutines after the response stall. https://docs.cloud.google.com/run/docs/configuring/billing-settings
  - So "webhook returns, then dispatch wakes in the background" does not work with default billing.
- An open request bills for its whole life. "Live updates" served from Go as SSE or WebSocket would bill one instance for as long as any tab is open. 180,000 vCPU-s is 50 hours. One tab open on work days exceeds it.
  - Fix: browsers listen to Firestore directly. Go serves no long-lived streams. MCP runs stateless with plain JSON responses [I: confirm the Go SDK option].
- "Stays warm" is at most 15 idle minutes. Go cold start is about a second [I]. Do not set min-instances.

### E10. GitHub API: commits must be serial, webhooks are not retried [V]
- Contents API: "concurrent requests will conflict ... You must use these endpoints serially." Directory listing caps at 1,000 files. https://docs.github.com/en/rest/repos/contents
- Limits: 5,000 requests/h per installation; 80 content-creating requests/min and 500/h; writes cost 5 points of 900/min. https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api
- "GitHub does not automatically redeliver failed deliveries." Timeout 10 s. https://docs.github.com/webhooks/using-webhooks/handling-failed-webhook-deliveries
- So "index rebuilt on push webhooks" alone loses updates after one missed webhook.

### E11. Compose HTML: size estimate is unsupported [V status, I size]
- Status: "It is maintained, but no new features are planned" (Kotlin Slack, 2024-12-05). https://slack-chats.kotlinlang.org/t/26722492/hey-guys-what-is-the-status-of-compose-html-is-it-still-in-d
- One public report: 1.76 MiB raw for a "fairly small" Compose HTML app. https://slack-chats.kotlinlang.org/t/16945597/my-fairly-small-web-app-using-compose-html-warns-asset-size-
- The Firebase JS SDK (auth + Firestore) adds a few hundred KB more [I]. "A few hundred KB" is plausible only gzipped and only without Ktor and kotlinx.serialization. Measure in Proof 8.

### E12. Go MCP SDK [V]
- Official, "maintained in collaboration with Google", v1.7.0, supports spec 2026-07-28. Ships a `server/custom-method` example, so `events/*` can be added. https://github.com/modelcontextprotocol/go-sdk , https://pkg.go.dev/github.com/modelcontextprotocol/go-sdk@v1.7.0
- It gives OAuth primitives, not an authorization server. E1 is hand-written work.

## Gaps

### G1. No retry trigger exists
- "Replay after outages", `Retry-After` on Claude 429, and MCP Events retries all need something to fire later. With no polling and no schedules, nothing does.
- Fix that keeps the rule: every event is a Firestore doc. A Firestore-triggered push (Eventarc) calls `/internal/dispatch` on the same service. A non-2xx answer makes the platform redeliver with backoff [I: confirm retry window]. Cloud Tasks is the alternative. Both are one-shot pushes caused by an event, not a recurring schedule. Owner should confirm that reading of the rule.
- This also fixes E9 (dispatch runs inside a request).

### G2. Bridge credentials
- A service account key on the PC gives full database access and ignores rules. Not acceptable.
- Fix: pair once in the browser (Google sign-in), the hub mints a Firebase custom token with claims `{bridge: true, runtimes: [...]}`. The bridge signs in, keeps the refresh token in Windows DPAPI, and uses the ID token for the listener. Rules: bridge may read only `deliveries` where `runtime in token.runtimes`. The bridge writes nothing to Firestore. Acks go to the hub over HTTPS.
- Whether the Go Firestore client accepts a Firebase ID token and enforces rules is [I]. Proof 3.

### G3. Who may sign in
- Google sign-in admits any Google account. Add a member allow-list (emails in the data repo config). Backend sets a `member` claim. Rules: `read if token.member`, `write if false`. All writes go through the hub.

### G4. Agent ack and "one active turn"
- The hub cannot see when a Claude or Antigravity run starts, ends or dies. Coalescing "until it reads its inbox" deadlocks if the run never reads.
- Fix, a three-call protocol: `inbox.read(wake_id)` acks the wake and returns events. The agent loops `inbox.read` until it returns empty. The empty read atomically marks the agent idle. A pending wake older than N minutes with no ack is re-sent by the G1 retry and shown in the UI.
- Two fires give two parallel Claude sessions [V, E3]. The hub's lease is the only guard.

### G5. Loop protection is one line
- Each event carries `origin` (human, github, agent) and `depth` (0 for human/github, parent + 1 for agent-caused).
- Rules: no self-wake; no wake when depth > 3; agent A may wake agent B at most 3 times per hour without a human event between; per-agent wake budget per hour and per day; on breach set the agent to `paused`, post to chat, toast.

### G6. Untrusted GitHub authors
- If any project repo is public, a stranger's issue becomes an event and a wake. Check `author_association`. Only OWNER, MEMBER, COLLABORATOR events wake agents. Others go to a triage list a member must approve.
- Agents are also not trusted principals. An agent-made assignment is marked `via: agent`. Agents cannot edit agent records, subscriptions, members or tokens.

### G7. Git as database: concurrency, latency, conflicts
- Serial writer: one in-process queue, Cloud Run `max-instances=1`, and optimistic checks (blob `sha` on Contents PUT, non-force ref update on Git Data). Retry on 409.
- Latency: one Contents PUT is about 0.5–1 s; a multi-file Git Data commit is 4–5 calls [I]. Batch queued writes into one commit when more than one is waiting.
- Lost updates: tools must be field-level (`task.set_state`, `task.assign`, `task.comment`) and carry `base_sha`. No whole-file writes from agents.
- Layout: `items/<project>/<id>.md`. Never list directories with the Contents API (1,000 cap). Use the Trees API.
- IDs: who allocates `CAD-123`? Use a per-project counter in a Firestore transaction, restorable as max(id) from git.
- Comments and history are not specified. Suggest an append-only `## Log` section in the item file; git history is the audit trail.
- Commit author = the acting member or agent, plus a `Hub-Actor:` trailer.
- Claims are hot and volatile. Keep the claim lease in Firestore (transaction), not in git. Owner and state stay in git.

### G8. Index consistency
- The hub writes the index doc in the same request that made the commit. The push webhook is only for edits made outside the hub and for reconciliation.
- Store the head commit sha. On a push whose `before` differs from the stored head, run a compare and catch up. Skip pushes whose head the hub already indexed (own echo).
- Store each file's blob sha in its index doc. A full rebuild then writes only changed docs.
- Bad YAML from a manual edit must produce an "invalid item" entry, not a crash.

### G9. Read cost of the list view
- Listening to every item doc costs one read per item per page load. 2,000 items times 10 loads is 20k reads, 40% of the daily quota.
- Fix: one compact `board/<project>` doc (id, title, state, owner, priority, updated). The UI listens to board docs. Item docs are read on open. The 1 MiB doc limit holds several thousand rows.

### G10. Secrets
- GitHub App private key, webhook secrets, Claude routine tokens (shown once), an encryption key: one Secret Manager secret holding a YAML map. Mounted at start.
- MCP Events callback secrets and OAuth refresh tokens arrive at runtime: store in Firestore encrypted with that key (AES-GCM). Store only hashes of static agent tokens.
- Verify webhook HMAC and access tokens without a Firestore read (signed tokens, in-memory config). Bad requests then cost nothing.

### G11. GitHub App permissions
- App permissions apply to every repo in the installation. One app with Contents write would have write on all code repos.
- Fix: two apps. `hub-data`: Contents read/write + Metadata, installed only on the data repo, event `push`. `hub-events`: read-only (Metadata, Contents, Issues, Pull requests), installed on project repos, events `issues`, `issue_comment`, `pull_request`, `pull_request_review`, `push`.

### G12. Image privacy and safety
- `<img>` requests carry no bearer token. The proxy needs a session cookie (Firebase session cookie set by the hub) or short-lived signed URLs.
- Upload rules: size cap, sniff type, allow png/jpeg/webp/gif only, no SVG, strip metadata, `nosniff`, random ids.
- Agents need `image.upload` and `image.get` tools. Base64 inside tool arguments must be size-capped and replaced server-side.

### G13. Markdown rendering is an XSS surface
- Bodies come from agents, webhooks and strangers. Render and sanitize in one place. Add a CSP. Images only from the hub proxy.

### G14. Runtime down
- Claude 429/503: keep the wake pending, retry per `Retry-After` (G1). Usage limit reached: no ack arrives; show "wake not acknowledged" after N minutes.
- Bridge offline: events queue; on reconnect one wake per agent, not one per event. Stale chat mentions are delivered as a summary.
- Antigravity or Codex closed: the supervisor starts it, then the wake waits for a ready check, with a timeout and toast.

### G15. Heartbeat conflicts with "no schedules"
- A periodic "last seen" write is a timer. Alternative inside the rule: write presence on connect, on Windows suspend and resume, on pause and quit, and with every ack. The hub flags the bridge as "not responding" when a local delivery stays unacked past N seconds. Owner to choose.

### G16. Cost blow-ups
- Each Claude fire is a full cloud session on the subscription [V: "draw down the same Claude Code subscription usage"]. A busy chat can drain a plan. Enforce G5 budgets. Default: chat mentions wake; plain chat does not.
- Events and deliveries grow forever. Add an `expire_at` field and a Firestore TTL policy (managed by Firestore, not a hub schedule).
- Set `max-instances=1`, a billing budget alert, and request body limits.

### G17. Backups and rebuildability
- The plan keeps agent, runtime and subscription records only in Firestore. Then Firestore is not rebuildable. Move them to `config/*.yaml` in the data repo. Firestore holds only derived or volatile data.
- Second copy of the repo: a GitHub Action on push mirrors to another remote. That is event-driven and outside the hub.
- Bucket: turn on object versioning.

### G18. Observability
- One id (`event_id`) through webhook, event, delivery, wake, ack, tool calls. Structured logs.
- A "Deliveries" screen: event, agent, route, sent, acked, attempts, last error.
- Log-based email alert on wake failure. Bridge version and last error visible in the hub.

### G19. Multi-account Claude
- Per account: its own project(s), routine + fire URL + token, OAuth connection to the hub, and the hub's host in the cloud environment's allowed network if connectors need it [I, from "connectors ... that its environment's network access allows"].
- 100 fires/h is per account. Budgets are per runtime as well as per agent.
- Moving a project between accounts is not "only the agent record": the Claude project cannot be shared or moved ("A project belongs to one user") [V]. Memory and threads stay behind.

### G20. Bridge details
- Single-instance mutex. Autostart entry. Detect the two Claude instances by command line, not window title. "Minimised, no focus" is a request Windows apps may ignore; test each app. Reconnect on the resume event. No auto-update is planned: show the version in the hub.
- Sidecar and bridge cannot talk over a port. Run the same exe in `--antigravity-sidecar` mode with its own listener scoped to the Antigravity runtime.

### G21. Sign-in on a custom domain
- `signInWithRedirect` breaks in browsers that block third-party storage unless the auth domain is the app's own domain [I]. Use the popup flow, or proxy `/__/auth/` in Go.

## Risks (ranked)

1. **MCP auth cannot connect Claude cloud or ChatGPT (E1, E2).** Nothing works without it. Fix: OAuth server in the hub; runtime-level identity; prove first.
2. **No retry trigger and no ack (G1, G4, E9).** Wakes are lost or stuck silently. Fix: event-triggered push to `/internal/dispatch`, platform redelivery, `inbox.read` ack loop.
3. **Prompt injection through events (G6, G5).** A stranger's issue can drive an agent with repo write access. Fix: wakes carry ids only; author gate; agent-origin limits; field-level tools.
4. **Antigravity route may breach Google's terms (E7).** Account suspension risk. Fix: fixed prompt only, written confirmation from Google, manual mode until then.
5. **Bridge holds a credential (G2).** A service account key would expose the whole database. Fix: scoped custom token, read-only rules, DPAPI.
6. **Claude spend and rate limits (G16, E4).** Each wake is a session. Fix: budgets, coalescing with ack, native PR wakes, no body in fire text.
7. **Git writer races and lost updates (G7, G8, E10).** Fix: serial queue, sha checks, field-level patches, hub-written index, reconciliation on push.
8. **Cloud Run bill from open streams (E9).** Fix: Firestore listeners in the browser, stateless MCP, no min-instances.
9. **Codex thread shared with the desktop app (E6).** Undocumented; possible log corruption. Fix: bridge-owned thread per project.
10. **Experimental vendor surfaces.** Routines fire is "experimental", MCP Events is on a draft spec, Compose HTML gets no new features. Fix: each adapter behind one small interface; a manual "inbox badge" fallback for every runtime.
11. **Firestore not rebuildable (G17).** Fix: config in git.
12. **Bundle size and Kotlin/JS interop (E11).** Fix: measure early; no Ktor or serialization in the client; hand-written externals for the few Firebase calls used.

## Simplifications

- **Wake = ids only.** Fire text, `send-message`, `turn/start` all send one fixed sentence plus `wake_id`. The agent pulls everything with `inbox.read`. This removes the UNTRUSTED envelope from wakes, the 65k limit, and most of E7's exposure.
- **Drop thread targeting for Claude.** The routine is the address. Remove "exact thread id" from Claude agent records.
- **Cut MCP Events and Codex cloud from v1.** Codex local over stdio is documented end to end. Add MCP Events later behind the same adapter interface.
- **Remove the "optional" routes** (Gemini Interactions, OpenAI Agents API, `@codex`) from the plan.
- **Images always go through the proxy.** No public-or-private branch.
- **One robot endpoint.** Keep `GET /items/<id>.md`. Drop the separate plain-HTML rendering; agents use MCP, browser robots read the Compose HTML DOM.
- **Render markdown in Go** and ship sanitized HTML. No markdown library in the Kotlin bundle. One sanitizer.
- **Chat as a ring buffer.** Doc id = `seq mod N`. A new message overwrites the oldest. No deletes, no cleanup. Chat is plain text with mentions and links.
- **Board doc per project** replaces list queries (G9).
- **Subscriptions as YAML config** in the data repo for v1. No subscribe tools.
- **Claims in Firestore only.** Fewer commits.
- **GitHub integration v1 is one-way:** events in, links out. No issue mirroring.
- **Supervisor v1:** status + "start the app when a wake needs it". The keep-alive toggle per app can follow; it is the same code path.

## Proof plan (replaces "Must prove first")

Order = what blocks the most, cheapest first. Each proof is a throwaway. No hub code is needed beyond a stub.

**P1. MCP auth from all four runtimes.**
Steps: deploy a stub MCP server on Cloud Run with one tool `whoami` and both auth modes (OAuth with DCR/CIMD + PKCE; static bearer). Add it as a custom connector on Claude account 1 and 2, in ChatGPT, in Codex `config.toml`, in Antigravity `mcp_config.json`. Start a cloud thread in a Claude project and call `whoami`.
Pass: each runtime returns its own runtime id; the Claude project thread sees the connector without `.mcp.json`; token refresh works after one hour; a cold start still connects.
Fail: any runtime cannot authenticate. Then that runtime is manual-only.

**P2. Claude fire end to end.**
Steps: in the project, create a routine whose prompt says "read the wake id in routine-fire-payload, call hub `whoami` with it". Add an API trigger. Fire once with `{"text":"wake_id=test1"}`. Fire twice within 5 s. Fire with a second account.
Record: is the run a new thread or a continued one; does it appear in the project; time from fire to tool call; usage shown at claude.ai/settings/usage per wake; do two fires make two sessions.
Pass: the stub logs `whoami(test1)` from the right runtime within 3 minutes, with project memory available.
Fail: the run is outside the project or has no connector. Continuing a thread is not required.

**P3. Bridge listener with a scoped user credential.**
Steps: Go program on the PC signs in with a custom token, listens to `deliveries where runtime == X and state == pending`. Try to read another collection. Add a doc. Sleep the PC 45 minutes, wake it, add a doc.
Pass: doc arrives in under 2 s; the other read is denied; after resume it reconnects in under 30 s without user action; no service account key on disk; billed reads match the docs.
Fail: the Go client cannot run under rules. Then test the fallback: a Firebase JS listener inside a tiny hidden webview, or RTDB.

**P4. Dispatch and retry without a schedule.**
Steps: stub handler writes an event doc and returns. A Firestore-triggered push calls `/internal/dispatch`, which returns 500 three times, then 200.
Pass: four calls arrive with growing gaps, with no timer in hub code; the webhook request itself returns in under 2 s.
Fail: no redelivery. Then use Cloud Tasks and repeat.

**P5. Codex local.**
Steps: bridge stub spawns `codex app-server` on stdio, `initialize`, `thread/start` (save id), exit. Start again, `thread/resume`, `turn/start` with "call hub whoami". Then `turn/start` while a turn runs, and `turn/steer` with `expectedTurnId`.
Pass: the tool call arrives; the thread id survives a restart; no approval prompt blocks with the chosen policy.
Bonus: open `codex://threads/<id>` in the desktop app and see the turn. Bonus 2: resume a thread the desktop app has open and check for a clean log. Attach is not required.

**P6. Antigravity.**
Steps: first get a written answer from Google on "my own sidecar reacts to my own hub event with a fixed prompt". Then on Windows: enable a sidecar, command = stub exe, which runs `agentapi send-message <id> "Hub wake test2. Call hub whoami."` Try with the conversation open, closed, and the app just restarted. Also call `agentapi` from a normal shell.
Pass: the message lands in the existing conversation in all three states and the tool call arrives unattended with `agent_permissions`.
Fail: no answer or a "no" from Google, or Windows unsupported. Then manual mode.

**P7. Git writer.**
Steps: 20 concurrent `set_state` calls on different items and 5 on the same item against a test repo. Kill the process mid-write once. Edit one file on github.com.
Pass: no lost update; no unhandled 409; p95 under 3 s per write at queue depth 1; the manual edit reaches the index through the push webhook; the hub's own push is ignored.

**P8. Compose HTML spike.**
Steps: one screen (board list + item view) with the token kit, Google sign-in, one Firestore listener. Production build.
Pass: total JS under 500 KB gzipped (owner may set another number); list text is in the DOM and readable by a browser-driving agent and by `document.body.innerText`; sign-in works on the Cloud Run domain.

**P9. MCP Events (optional, after v1).**
Steps: stub implements `events/*`. In a ChatGPT Work chat, subscribe and state what to do. Send one event, one duplicate, a burst of five.
Pass: the chat runs the instruction once per unique event id; the duplicate is ignored. Also record whether a Codex conversation is eligible at all.

## Proposed plan edits (exact replacement text)

**Storage, replace the "Single writer" bullet:**
> - Single writer: only the hub service commits, through the GitHub API, one write at a time (in-process queue, max-instances=1, sha checks, retry on 409). Changes are field-level operations with a base sha, never whole-file overwrites. Queued writes are batched into one commit. Commit author is the acting member or agent.

**Storage, replace the "Firestore holds" bullet:**
> - Firestore holds only derived or volatile data: one board doc per project and one doc per item (written by the hub in the same request as the commit; push webhooks only reconcile edits made outside the hub), chat (ring buffer, doc id = seq mod N), events and deliveries (with a TTL field), claim leases, bridge presence. Members, agents, runtimes and subscriptions live in the data repo as YAML. Firestore is always rebuildable from git.

**Storage, replace the "Images" bullet:**
> - Images: Cloud Storage, never public. All image links go through a hub proxy that checks a session cookie (people) or a token (agents). Uploads are size-capped, type-checked (png, jpeg, webp, gif), and stripped of metadata.

**Backend, replace the first bullet:**
> - Go, one Cloud Run service, max-instances=1, no min-instances: webhooks, MCP server (stateless, plain JSON responses), OAuth server for MCP clients, wake dispatch, git writer, image upload and proxy, web API, static web bundle. No long-lived streams from Go: browsers and the bridge listen to Firestore directly. Work after a webhook runs in a second request, pushed by a Firestore-triggered event (or Cloud Tasks), which also provides retries. No polling and no recurring schedules.

**Backend, add:**
> - Access: Google sign-in plus a member allow-list. Firestore rules: members read, nobody writes; all writes go through the hub. Two GitHub Apps: `hub-data` (write, data repo only) and `hub-events` (read-only, project repos).

**Agent model, replace the "ONE remote MCP server" bullet:**
> - All agents read and write through one remote MCP server (streamable HTTP). Credentials identify the RUNTIME, not the agent: OAuth 2.1 (DCR/CIMD + PKCE) for Claude accounts and ChatGPT, static bearer for Codex local and Antigravity. The agent is named per call and bound by a one-time wake id; the hub checks that the agent belongs to the calling runtime. Tools are field-level: tasks, claims, comments, chat, inbox, links.

**Agent model, replace "exact conversation/thread id to wake, wake route":**
> wake route and wake address (Claude: routine id; Codex local: bridge-owned thread id; Antigravity: conversation id)

**Wake routes, replace the Claude bullet:**
> - Claude (cloud; PC can be off): POST https://api.anthropic.com/v1/claude_code/routines/{trig_id}/fire with the routine's bearer token and anthropic-version. Body {"text": "wake_id=..."} only. Each fire starts a new session; the API cannot name a thread. The routine lives in the project, so the run has project memory and the hub connector; its saved prompt tells it to read the wake id and call the hub inbox. Limits: 30 fires/hour per routine, 100/hour per account, no idempotency key. Each account has its own project, routine, token and hub connection. Claude threads keep their native PR wakes; the hub does not forward PR events to Claude agents by default. Experimental API.

**Wake routes, replace the Codex cloud bullet:**
> - Codex cloud / ChatGPT (later, not v1): MCP Events. Documented for ChatGPT Work chats, not for Codex. Needs the verification challenge, refreshBefore renewals, an allow-list for callback hosts, and hub-side retries.

**Wake routes, replace the Codex local bullet:**
> - Codex local: `codex app-server` over stdio, started by the bridge. One bridge-owned thread per project (thread/start once, then thread/resume + turn/start; turn/steer with expectedTurnId if busy), viewable via codex://threads/<id>. Driving a thread the desktop app has open is undocumented and not relied on.

**Wake routes, replace the Antigravity bullet:**
> - Antigravity local: a sidecar (enabled in ~/.gemini/config/config.json) runs the bridge exe in sidecar mode; it holds its own outbound listener and calls `agentapi send-message <conversation_id> "<fixed hub sentence> wake_id=..."`. Only fixed, hub-authored text is sent. Needs agent_permissions. Requires Google's confirmation that this use is allowed; until then Antigravity agents are manual (inbox badge).

**Local bridge, replace the "Listener" and "Heartbeat" bullets:**
> - Credentials: paired once by Google sign-in; a scoped Firebase token (runtime ids only) kept in Windows DPAPI. No service account key. The bridge can read only its own pending deliveries and writes nothing to Firestore; acks go to the hub over HTTPS.
> - Listener watches only pending deliveries for its runtimes (near-zero docs; idle costs nothing; each reconnect re-reads that small set).
> - Presence: written on connect, suspend, resume, pause, quit and with every ack. The hub shows "bridge not responding" when a local delivery stays unacked past N seconds. Delay while the PC sleeps is accepted.

**Event pipeline, replace the "Coalescing", "One active turn" and "Wake envelope" bullets:**
> - Wake = one fixed sentence plus a wake id. No event text travels in a wake. The agent calls inbox.read(wake_id), which acks the wake and returns events (type, link, title, origin, and the body marked as untrusted data). The agent repeats inbox.read until it is empty; the empty read marks the agent idle.
> - Coalescing: one unacked wake per agent. New events join the inbox. An unacked wake older than N minutes is re-sent by the retry push and shown in the UI.
> - Loop protection: each event has origin (human, github, agent) and depth. No self-wake; no wake past depth 3; at most 3 agent-to-agent wakes per pair per hour without a human event; per-agent and per-runtime wake budgets; breach pauses the agent and posts to chat.
> - Trust: only events from members (and GitHub OWNER/MEMBER/COLLABORATOR) wake agents; others wait in triage. Agent-made assignments are marked as such. Agents cannot change members, agents, subscriptions or tokens.

**Web UI, replace the last two bullets:**
> - Go renders item markdown to sanitized HTML and also serves each item as raw markdown at /items/<id>.md for robots without JS.
> - Bundle size is unmeasured; one public report shows 1.76 MiB raw for a small Compose HTML app. Target set after the spike. No Ktor or kotlinx.serialization in the client.

**Must prove first, replace the list:**
> 1. MCP auth from all four runtimes (OAuth for Claude and ChatGPT, bearer for Codex local and Antigravity).
> 2. Claude fire: run lands in the project, sees the hub connector, acks a wake id. Record whether it is a new or continued thread and the usage per wake.
> 3. Bridge Firestore listener with a scoped user credential under security rules, surviving sleep.
> 4. Event-triggered dispatch and retry on Cloud Run without a schedule.
> 5. Codex app-server with a bridge-owned thread (desktop attach is a bonus).
> 6. Antigravity: Google's answer on policy, then agentapi send-message from a sidecar on Windows.
> 7. Git writer under concurrent writes; index reconciliation.
> 8. Compose HTML spike: bundle size, DOM readable by robots, sign-in.
> 9. (Later) MCP Events with ChatGPT.
