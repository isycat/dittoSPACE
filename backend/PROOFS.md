# Proof runbook: spec §12 proofs 2 and 1

Run proof 2 first: proof 1 needs its OAuth connector (spec R30).

Legend as in the spec: **[V]** vendor page checked (URL), **[I]** unverified.

## 0. Host the stub

Claude connects to a custom connector "from Anthropic's cloud infrastructure",
and the server "must be reachable over the public internet from Anthropic's IP
ranges", on port 443 [V today: https://support.claude.com/en/articles/11175166-get-started-with-custom-connectors-using-remote-mcp].
So `localhost` is not enough.
Two options, owner to choose:

- **A. PC + temporary tunnel (no cloud account, no bill).** Run the stub on the
  PC and expose it with a Cloudflare quick tunnel:
  `cloudflared tunnel --url http://localhost:8080`. It prints a random
  `https://<words>.trycloudflare.com` URL. The URL changes each time the
  tunnel restarts, so connectors must be re-added; the PC must stay on.
  Quick tunnels need no Cloudflare account, are for testing, have no uptime
  guarantee, cap 200 in-flight requests and do not support SSE (fine: `/mcp`
  answers plain JSON) [V today: https://developers.cloudflare.com/tunnel/get-started/quick-tunnels/].
  Whether Claude accepts a `trycloudflare.com` host is [I], checked in step 1.
  This cannot test "cold start within 10 s" (proof 2) – that needs B.
- **B. Cloud Run.** Needs a GCP project with billing and the §10 guards
  (max-instances=1, budget alert, kill switch). Not created yet: owner approval required.

Start the stub (Git Bash on Windows; `go` 1.25+):

```
cd backend
export DS_PUBLIC_URL=https://<host>      # exactly the tunnel / Cloud Run origin, no trailing slash
export DS_OWNER_KEY=<a long random secret>   # local runs only; on Cloud Run it is in Secret Manager
go run ./cmd/dittospace
```

On Cloud Run, load the owner key into the shell only (never a file):
`export DS_OWNER_KEY=$(gcloud secrets versions access latest --secret dittospace-secrets --project isycat | sed -n 's/^owner_key: "\(.*\)"/\1/p')`

Admin calls below use `K="X-DS-Owner-Key: $DS_OWNER_KEY"` and `H=$DS_PUBLIC_URL`.
Watch the state at any time: `curl -s -H "$K" $H/admin/state`.

## Proof 2: MCP auth from every runtime

1. **Claude account 1 (claude.ai, DCR or CIMD).** Settings → Connectors → Add
   custom connector, URL `$H/mcp`. The browser opens the consent page: pick
   runtime `claude-1`, enter the owner key, Approve. Record whether Claude used
   CIMD (client id is an `https://claude.ai/...` URL on the consent page) or
   DCR (`dcr.` prefix).
2. **Claude account 2.** Same, pick `claude-2`.
3. **Local Claude Code session.** `claude mcp add --transport http dittospace $H/mcp`,
   then `/mcp` → authenticate (loopback redirect `http://localhost:<port>/callback`).
   Pick `claude-1`.
4. **Codex.** Mint a token: `curl -s -H "$K" -X POST $H/admin/static-token -d '{"runtime":"codex-local"}'`.
   In `~/.codex/config.toml`:
   ```toml
   [mcp_servers.dittospace]
   url = "https://<host>/mcp"
   bearer_token_env_var = "DITTOSPACE_TOKEN"
   ```
   and set `DITTOSPACE_TOKEN` [V review E1; key names to recheck against Codex docs at test time].
   Owner rule: the token never goes in a file. Keep it in Windows Credential
   Manager and set the env var from there for the Codex process only (the
   companion does this in production, spec §6.6).
5. **Antigravity.** Add the server URL `$H/mcp` in Antigravity's MCP settings
   with no token: it signs in with OAuth (DCR or CIMD) like Claude, and keeps
   its tokens in its own store (owner, 2026-12-15 12:19). Pick runtime
   `antigravity` on the consent page. Record its redirect URI (shown on the
   consent page) [I].
6. From each: call `whoami`. **Pass:** each returns its own `runtime`
   (`claude-1`, `claude-2`, `claude-1`, `codex-local`, `antigravity`). Static tokens exist for `codex-local` only.
7. From a Claude **cloud** session (claude.ai/code), run `curl -sI $H/healthz`.
   **Pass:** 200 (the cloud environment can reach the host; needed for
   `image_upload_url`, R13).
8. Wait 70 minutes, call `whoami` again from each Claude client and Antigravity. **Pass:** works
   (refresh after the 60-minute access token expired). Codex
   static tokens don't expire.
9. Revoke claude-2: `curl -s -H "$K" -X POST $H/admin/grants/revoke -d '{"runtime":"claude-2"}'`.
   **Pass:** claude-2's next call fails with 401 and Claude offers to
   reconnect; reconnecting works.
10. Cross-runtime: from Codex call `task_get` with `agent: proof-coord, id: PROOF-1`.
    **Pass:** error `forbidden_runtime`.
11. (Option B only) Cold start: wait for the service to scale to zero, then
    reconnect from Claude. **Pass:** connects (Claude's 10 s limit).

Fail on any runtime → that runtime is `manual` (spec §12).

## Proof 1: Claude API fire → run → send_message to the coordinator

Setup:
1. A **test coordinator** session in a Claude project (account 1) with the
   dittoSPACE connector. Tell it, in its standing instructions (owner's own
   words, spec R19): a message that is exactly a dittoSPACE wake sentence means
   call `inbox_read` with that wake id until idle, then carry on. Then ask it
   to call `register` with `agent: proof-coord`, `where: cloud`,
   `address: {kind: claude_session, id: <its own session id>}`.
   **Record:** did it find its own session id without help? [I, R18]
2. A **wake task** (routine) in the same project with the connector and this
   saved prompt:
   > You are the dittoSPACE wake relay for agent proof-coord. Call dittoSPACE `wake_relay` with agent proof-coord and your own session id. If `self` is true, follow `sentence` yourself. Otherwise call send_message once to `target_session_id` with exactly `sentence`, then stop. Do nothing else.
3. Add an **API trigger** in the claude.ai web UI (Add another trigger → API →
   Generate token). Store URL and token in the stub:
   `curl -s -H "$K" -X POST $H/admin/wake-task -d '{"agent":"proof-coord","fire_url":"https://api.anthropic.com/v1/claude_code/routines/trig_.../fire","token":"sk-ant-oat01-..."}'`
   [V: https://platform.claude.com/docs/en/api/claude-code/routines-fire — the token is shown once].

Each run: fire a human event, which makes a wake and fires the routine with an
**empty body**:

```
curl -s -H "$K" -X POST $H/admin/events \
  -d '{"type":"item.assigned","project":"proof","item":"PROOF-1","title":"Proof wake","targets":["proof-coord"]}'
```

The reply shows `result: new_wake`, the `wake_id` and `delivery_state: sent`.
`/admin/state` shows the delivery move `sent` → `relayed` (wake_relay called) →
`acked` (coordinator's first `inbox_read`), and `fire_session` is the new run's
session id from the fire response.

Runs (spec §12):
- 5 fires, 10 minutes apart.
- once while the coordinator is busy (give it a long task first).
- two fires 5 s apart (the second should say `coalesced` and not fire).
- once from account 2 (`proof2-coord` on `claude-2`, its own wake task).

**Pass**, for each: the wake sentence reaches the coordinator within 3 min;
it calls `inbox_read(w)` and then `task_comment` on PROOF-1 unprompted
(check `/admin/state`, delivery `acked`); the busy case delivers after the
current turn. **Record:** whether the fire continued the bound session or
started a new run that relayed (and whether that run posted in project chat);
`self` value; usage per wake (relay run + coordinator turn); whether a fire
returns 200 while the run is skipped at the concurrent-task limit (R31);
whether a local Claude session receives send_message (R17).

**Fail:** the sentence does not arrive, the run cannot see the connector, or
the relay run does anything besides the one relay → Claude agents use `manual`.

## What the automated tests already cover

`go test ./...` runs the whole flow in-process with a fake fire endpoint:
discovery and 401 challenge, DCR (signed, stateless) and CIMD (allow-list,
2 s / 64 KB caps, client_id match), consent, PKCE, refresh after 70 min,
refresh-token reuse revoking the grant, revoke then re-auth, static tokens and
rotation, `forbidden_runtime`, register → event → fire → coalesce →
`wake_relay` (self and relay) → `inbox_read` ack → `task_comment` → idle,
429 with Retry-After, depth limit on agent ping-pong, pair cap, wake budget
pause and resume, working timeout re-delivery.

What only the live proof can show: real Claude/Codex/Antigravity clients,
the routine fire's real behaviour with an empty body, session ids, timing,
usage.
