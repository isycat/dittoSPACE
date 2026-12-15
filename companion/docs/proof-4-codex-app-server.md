# Proof 4: Codex app-server (runbook)

Spec §12 proof 4. Goal: a wake reaches a Codex thread through `codex app-server`, and the coordinator calls `inbox_read` with the wake id.

Needs the owner's PC with Codex installed and signed in. Not run yet.

## What the code does

`internal/codex` (checked against openai/codex `codex-rs/app-server-protocol` on 2026-12-15):
- starts `codex app-server` with `DITTOSPACE_TOKEN` in the child's environment only;
- `initialize` with `clientInfo {name: dittospace_companion}`, then the `initialized` notification;
- no thread id: `thread/start {cwd, approvalPolicy}`. With an id: `thread/resume {threadId}`;
- `turn/start {threadId, input: [{type: text, text: <wake sentence>}]}`;
- while a turn runs (seen from `turn/started` and `turn/completed`): `turn/steer {threadId, input, expectedTurnId}`;
- approval requests from the server are declined, because nobody is at the keyboard for a wake.

## Steps

1. Put the dittoSPACE MCP entry in `~/.codex/config.toml`. Pairing writes it:
   ```toml
   [mcp_servers.dittospace]
   url = "https://<backend>/mcp"
   bearer_token_env_var = "DITTOSPACE_TOKEN"
   ```
   Until the backend exists, point it at the MCP stub from proof 2.
2. Set `codex.cwd` and `codex.approval_policy` in `companion.yaml` (Q9: no prompts for dittoSPACE tools).
3. Add a test delivery: `route: codex-app-server, device: pc-main, state: pending, coordinator: test-coord, attempts: 1`, with no `session`. The companion starts a bridge-owned thread and acks with `address: <thread id>`.
4. Quit and restart the companion. Add a delivery with `session: <that thread id>`. It must resume the same thread.
5. Add a delivery while the coordinator is mid-turn. The log must show `turn/steer` with `expectedTurnId`.
6. Open `codex://threads/<id>` and check the turns are there.
7. Bonus: try the thread id that the desktop app has open, and see if the turn shows live.

## Pass / fail

Pass: the coordinator calls `inbox_read` with the wake id each time, the thread id survives a restart, steer works, no approval prompt blocks, and the thread is visible.
Fail: no tool call, or blocked by approvals. Then Codex uses `manual`.
