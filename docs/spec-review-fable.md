# Review of docs/spec.md draft 1 (2026-12-15)

Reviewed against `plan.md` and the owner rulings at the top of `plan-review-fable.md`. Design only; nothing was built or run. `spec.md` was not edited.

Legend: **[V]** = I fetched the vendor page today (URL given). **[I]** = my inference, not confirmed. **[O]** = owner observation in plan.md.

## Verdict

- The spec covers every area the owner asked for, follows the rulings (no retry infrastructure, stateful Claude coordinators, Antigravity fixed line with no Google gate), and is close to buildable.
- Not ready to build from yet: 3 blockers, all in the wake path. The Claude route rests on a test that was not the one the spec cites (1), `wake_relay` cannot compute `self` (2), and an agent that skips its last `inbox_read` stops receiving wakes with no signal (3).
- 22 should-fix items (inconsistencies, missing rules, bill and trust holes) and 9 nits follow.

Vendor pages fetched today:
- Fire API: https://platform.claude.com/docs/en/api/claude-code/routines-fire.md
- Scheduled tasks (routines): https://code.claude.com/docs/en/routines
- Connector authentication: https://claude.com/docs/connectors/building/authentication.md
- Billing kill switch: https://docs.cloud.google.com/billing/docs/how-to/disable-billing-with-notifications

Everything else marked [V] in the spec I did not re-check.

## Blockers

### 1. §5.4, §12 proof 1, Q7: the empty-body API fire is untested, and proof 1 fails the plan's own route
- Wrong: the spec says "[O]: a fire without text landed in the bound session" and builds the route on an API fire with an empty body. Plan.md says the no-text test was **Run now** (10:16Z), not an API fire. The only API fire tested had text and started a new run.
- Vendor: the body is optional [V fire page: "The body is optional"]. The same page says "Each successful request creates a new session". The routines page says "In a project, a run can continue a thread rather than start a new session" with no rule for when [V]. So where an empty-body API fire lands is [I].
- Wrong: proof 1 lists "each fire creates a visible new thread" as a fail. The plan's route is exactly "API fire -> new run -> send_message into the coordinator session". That outcome must pass.
- Fix, §5.4: replace the [O] line with: "Owner tests 2026-12-15 [O]: an API fire with text started a new run that posted in project chat; Run now without text landed in the bound session. An API fire with an empty body is untested [I]. The route works in both cases: the run calls `wake_relay`, then either acts itself (run landed in the coordinator session) or sends one send_message."
- Fix, proof 1: pass = "one wake sentence reaches the coordinator session within 3 min, whether the fire continued the bound session or started a new run that relayed". Record which happened, and whether the relay run posts in project chat. Fail = "the sentence does not arrive, or the run cannot see the connector, or the relay run does anything besides the one relay".
- Fix, Q7: reword to "Does an empty-body API fire continue the bound session or start a new run each time?" Default: support both, measure in proof 1.

### 2. §4 `wake_relay`, §5.4: `self` cannot be computed, and the tool's effects are undefined
- Wrong: MCP credentials identify the runtime only. The backend cannot tell whether the caller is the coordinator's session or a separate relay run, so `self: bool` has no source.
- Wrong: the spec does not say whether `wake_relay` acks, changes delivery state, or what it returns when no wake is pending (a Run now, or a duplicate fire).
- Wrong: `register` takes `wake_task_id?` but nothing says what it is. The fire URL needs the `trig_` id, and nothing says where the backend gets it. The fire page says the web UI shows the full URL with the token [V].
- Fix: `wake_relay` inputs `agent, caller_session_id`. Output `self = (caller_session_id == registered address.id)`. It never acks; it sets the delivery to `relayed` (add that state to §2.5). With no pending wake it returns `{wake_id: null, sentence: "No pending wake. Stop."}`.
- Fix: the member pastes the full fire URL and the token on Agents -> Wake token; drop `wake_task_id` from `register`.
- Fix: add to proof 1: "the relay run can read its own session id" [I].

### 3. §5.5: an agent stuck in `working` gets no more wakes
- Wrong: while `working`, new events only add inbox entries. If the coordinator ends its turn without the final empty read, or its run dies, it stays `working`. Every later event coalesces silently. The only signal is a "stale" label after 2 h. This is the deadlock from review G4, moved one state later.
- Fix: add `working_timeout` (default 15 min since the last `inbox_read`). After it, the next event for that agent sends a new wake (same rule as `ack_timeout`). Add the timeout to `limits.yaml` and Q4. This needs no timer and fits the ruling.
- Fix, same section: `inbox_read` currently marks entries `read` when it returns them, so a run that dies after the read loses them. Mark the previous batch read on the next `inbox_read` call instead, and return unconfirmed entries again after `working_timeout`.

## Should fix

### 4. §3.2: OAuth metadata will not trigger CIMD, and local Claude sessions cannot connect
- Claude uses CIMD only when metadata has both `client_id_metadata_document_supported: true` and `"none"` in `token_endpoint_auth_methods_supported`; otherwise it falls back to DCR [V auth page]. The spec lists only the first.
- Claude Code (a local session, used in proof 2) uses a loopback redirect, `http://localhost:<port>/callback` and `http://127.0.0.1:<port>/callback`, any port [V auth page]. The spec's redirect allow-list has only the claude.ai callback.
- `resource` must equal the MCP URL exactly as typed into Claude [V]. Refresh requests get 30 s, not 10 s [V].
- Fix: add `token_endpoint_auth_methods_supported: ["none"]`, `code_challenge_methods_supported: ["S256"]` and `scopes_supported: ["offline_access"]` to the metadata row. Add the two loopback URIs (port ignored) to the allow-list. Note the exact-match rule next to `resource`.

### 5. §3.2, §10: open DCR lets anyone burn Firestore writes
- `POST /oauth/register` is public and writes `oauth_clients/{id}`. A script can use the 20k free writes per day. Claude itself registers a new client on every fresh connection when DCR is used [V auth page].
- Fix: make DCR stateless: `client_id` = signed blob of the validated metadata (no Firestore write). Write `oauth_grants` only after owner consent. Delete `oauth_clients` from §2.5.

### 6. §5.6: omitting `wake_id` resets depth to 1
- An agent that never passes `wake_id` (Antigravity never receives one in its wake line) creates depth-1 events forever. The depth limit then never trips; only the pair cap and budgets remain.
- Fix: "When `wake_id` is absent, the backend uses the agent's current acked wake (status `working`). Depth is 1 only when the agent is idle."

### 7. §5.6, Q5, §2.6: default budgets allow more than the free tier
- 120 writes/h per agent x 6 agents = 720 field changes/h. That is over GitHub's 500 content-creating requests/h, and 24 h of it is about 52k Firestore writes against 20k free. There is no daily write cap and no global cap.
- Fix: add `writes_per_day: 400` per agent, and a global in-memory breaker: at 15,000 Firestore writes or 40,000 reads in a UTC day, pause all agents and post to chat. State that re-sends count against wake budgets.

### 8. §5.6: "breach" is not defined per rule
- It is unclear whether depth > 3 or the pair cap pauses an agent or only skips the wake, and which agent is paused.
- Fix: "Depth and pair cap: the wake is skipped, delivery state `skipped` with a reason, nobody is paused. Budget exceeded: the actor agent (writes, chat) or the target agent (wakes) is paused."

### 9. §2.4, §2.5, §4: `paused` has two homes and `agent_status` can bypass the ack protocol
- `agents.yaml` has `status: active | paused`; Firestore `agents/{id}.status` has `idle/woken/working/paused`. A loop pause would need a git commit, or it is lost on rebuild.
- `agent_status(state: idle)` lets an agent mark itself idle without the empty read, which is the only thing that clears `pending_wake`.
- Fix: git holds `enabled: true|false` (member decision). Firestore holds `status` and `pause_reason` (volatile; a rebuild resumes loop-paused agents and says so). `agent_status` accepts only `note`; state changes only through `inbox_read`.

### 10. §5.1 vs §5.5: when a failed wake is re-sent
- §5.1 says a failed or unacked wake goes again on the next event. §5.5 says only after `ack_timeout`. A delivery in `failed` (429, companion error) should not wait 10 min.
- Fix, §5.5: "State `failed`: re-sent on the agent's next event once `not_before` has passed. State `sent` and unacked: re-sent on the next event after `ack_timeout`."

### 11. §5.1 vs §5.2: what subscribers receive
- §5.1 targets "project agent + subscribers". The §5.2 table lists only "project agent".
- Fix: add a column "Subscribers get it?" Default: yes for `item.created`, `gh.issue.opened`, and `chat.mention` of them; no for assignment, state and comment events on items not assigned to them.

### 12. §2.1 vs §2.3: `spec` kind
- §2.1 and the plan list specs as items. The `kind` enum is `task | bug | feature`.
- Fix: add `spec` to the enum, glossary, `task_create` and the board row, or state that specs are `task` items with `area: spec`.

### 13. §4, §8, §10: image tools do not work for LLM agents and break the body cap
- `image_upload` allows 2 MB decoded, about 2.7 MB of base64, but `/mcp` bodies are capped at 2 MB.
- An agent must emit the base64 as output tokens, and `image_get` returns up to 5 MB of base64 as JSON text into its context. Both are impractical [I].
- Fix: `image_upload` keeps a 256 KB cap for small images. Add `image_upload_url(agent, filename, mime)` -> `{put_url, expires}`: a one-time 5-minute backend URL the agent's shell can `curl -T` a file to. `image_get` returns an MCP image content block, downscaled to at most 1568 px and 1 MB. Add the upload path to §11. Whether cloud environments can reach the host is [I]; add to proof 2.

### 14. §3.3: token rotation contradicts "stored only as hash"
- Rotation is pressed in the web UI and the companion gets the token "on its next ack response". The backend would have to keep the plaintext until then.
- Fix: the companion generates the new token and POSTs its hash to `/companion/token`. The web button only sets a `rotate` flag that reaches the companion (see 15).

### 15. §6.2, §6.4, §3.5: no channel from web to companion
- Manual quiet from the web, "Pause all", rotation and Resend must reach the companion. It may read only its own deliveries (plan), and rules give it no other read.
- Fix: control messages are deliveries with `route: control` and `cmd: quiet_on | quiet_off | pause | rotate`, same listener, same rule. Add to §5.4 and the §2.5 `deliveries` row.

### 16. §3.4 vs Q18 vs §3.6: who may pair
- §3.4 says "Member signs in ... and approves". Q18 says owner only. §3.6 has no row for pairing or connector approval.
- Fix: §3.4 step 2 "The owner signs in". Add a §3.6 row "Approve connector / pair device: owner only".

### 17. §3.4, §5.4, §2.4: Claude coordinators with `where: local`
- The pairing dialog offers "local delivery for claude-1/claude-2", but no local Claude route exists in §5.4. The spec never says how a wake reaches a Claude coordinator running locally.
- Fix: state "Claude always uses `claude-wake-task`; `where` only tells other agents whether it has PC access" and remove the pairing checkbox. If local sessions cannot receive send_message, say so and add it to proof 1 [I].

### 18. §5.4, §4 `register`: how each agent learns its own address
- Not stated: how a Claude coordinator finds its session id, or how an Antigravity agent finds its conversation id [I for both]. Codex is covered (companion ack).
- Fix: one line per runtime in §5.4 naming the source, each marked [I], and a check in proofs 1 and 5: "the agent registers its own id without human help".

### 19. §5.4, proof 1: send_message arrives as peer data, not as a user turn
- In Claude Code cloud sessions a send_message turn is marked as sent by another session. The receiver is told to treat it as data from a peer and not to take new destructive actions on it alone (this is the tool's own description in the session that ran this review). The routines page also says a fired prompt "can't act as approval or consent" [V].
- Risk: a coordinator may read the inbox but decline follow-up work.
- Fix: add to §5.4: "Each coordinator's standing instructions (written by the owner in its own session) say: a message that is exactly the wake sentence means run the inbox loop." Add to proof 1 pass: "the coordinator then completes a write tool call (`task_comment`) unprompted".

### 20. §7: strangers can cause commits and unlimited triage writes
- "PR titles that mention an item id add a link" has no trust gate. On a public repo a stranger's PR title causes a data-repo commit and a log line.
- Triage events are one Firestore write each with no cap.
- Fix: links are added only from pushes to the default branch and from PRs whose author is OWNER/MEMBER/COLLABORATOR. Triage: at most 50 stored per repo per day; the rest are dropped and counted.

### 21. §7, §5.7: direct pushes to the data repo bypass trust
- Reconciliation applies any outside push, including `members.yaml`, `agents.yaml` and `limits.yaml`. Any agent whose GitHub access includes the data repo can make itself owner or raise its budgets. The spec never says outside pushes create no wakes.
- Fix: "No agent runtime's GitHub access includes the data repo. Outside pushes to `config/` are not applied until the owner confirms them in Settings. Outside pushes to `items/` update the index and create no events."

### 22. §3.1: member removal is not immediate
- The session cookie lasts 14 days. Revoking refresh tokens stops it only if every request verifies with revocation checking, which is a network call. ID tokens keep the `member` claim for up to 1 h for Firestore rules [I].
- Fix: "Every request checks the uid against the in-memory member list after verifying the cookie signature. Firestore reads by a removed member can continue for up to 1 h; accepted."

### 23. §9: import path breaks the single-writer rule and is not in §11
- "Run by the coordinator via a backend admin endpoint or locally" names no endpoint and no auth. Agents have no admin rights, and a local run cannot commit (only the backend commits).
- Legacy ids that are not `<KEY>-<n>` (`#12`, `CAD-012`, `B7`) are "kept as is", which breaks max(n) and can collide (`CAD-012` vs `CAD-12`).
- Goals and roadmap lines are entities in the old files but only free strings here.
- Fix: add MCP tool `import_submit(agent, project, items_yaml, original_md)` that stores a dry run only; the owner commits it from the Import page (`POST /api/import/commit`, owner). Ids are normalised to `<KEY>-<n>` and the original goes in `legacy.id`; non-numeric ids get new numbers. Add `goals[]` and `roadmap[]` lists to `projects.yaml`.

### 24. §10, §2.1: the kill switch can delete images, which are not in git
- Disabling billing "terminate[s] all Google Cloud services in the project, including Free Tier" and "Resources might be irretrievably deleted" [V billing page]. §2.1 says only Firestore volatile data can be lost, but images live only in the bucket.
- Fix: add images to the "not rebuildable" list in §2.1. Add a softer first stage at 50% of budget: the same function sets Cloud Run ingress to internal (stops all traffic, deletes nothing). Billing is removed at 100%. Add an open question for an image backup (default: none in v1, accepted risk).

### 25. §5.3 vs plan: quiet state "in every wake"
- The plan says quiet state is in every wake. The Antigravity line is fixed by the owner and cannot carry it. The spec handles this through `inbox_read` but does not say so. It also does not say which device's quiet state a cloud agent sees.
- Fix: one sentence in §5.3: "Antigravity gets quiet state from `inbox_read` only. Quiet state is that of the device in the agent's runtime record, or of the only paired device."

## Nits

26. §5.4 "budgets sit below these (§5.7)": budgets are in §5.6.
27. §5.5 "[V review G4]": G4 is a gap, not a verified item. Cite the fire page: "If a webhook caller retries, the endpoint creates multiple sessions" [V].
28. §2.6: cold start reads 2 docs, but §7 also needs `sys/git`. Each commit also writes `sys/git` (+1 write, about 210 a day). `boards/{p}.head_sha` duplicates it; keep one. Claim acquire, renew and release are missing from the table, and each rewrites the board row.
29. §2.5: 150 bytes per board row is low with 160-character titles; use 300 (300 items is about 90 KB, still fine).
30. §12: proof 1 needs the OAuth connector from proof 2. Run proof 2 first.
31. §12 proof 1: the routines page shows runs skipped when the account is "at the limit for tasks Claude can work on at the same time" [V]. Record whether a fire returns 200 while the run is skipped.
32. §4: "some clients reject dots [I]" is true for Claude; say "Claude's API accepts only letters, digits, `_` and `-` in tool names" and keep [I] until cited.
33. §7: one webhook URL with two secrets needs a rule. Pick the secret by the `X-GitHub-Hook-Installation-Target-ID` header [I]. Set a 5 s timeout on each Claude fire and send fires in parallel so a webhook with several targets stays under GitHub's 10 s.
34. Q9: the companion can put the token in the `codex app-server` child's environment; a persistent user env var is needed only if the desktop app must also connect.
