# Proof 5: Antigravity sidecar (runbook)

Spec §12 proof 5. Goal: the companion runs as an Antigravity sidecar on Windows and delivers the owner's wake line with `agentapi send-message`.

Needs the owner's PC with Antigravity. Not run yet.

## What the code does

- `antigravity.Install` writes `~/.gemini/config/sidecars/dittospace/sidecar.json`:
  ```json
  {"command": "<path>\\dittospace-companion.exe", "args": ["--antigravity-sidecar"],
   "restart_policy": "always", "display_name": "dittoSPACE", "description": "..."}
  ```
  and sets `{"sidecars": {"dittospace": {"enabled": true}}}` in `~/.gemini/config/config.json`, keeping every other key.
  [V] https://antigravity.google/docs/sidecars.md (fields, folder, `enabled`, restart on crash). [I] the exact nesting in `config.json` and Windows support: the page does not say.
- In sidecar mode the exe listens for `route: antigravity-sidecar` deliveries for its device and runs
  `agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"`
  with no shell, the id checked against `[A-Za-z0-9_\-:.]{1,128}`. Then it acks.

## Steps

1. Pair the companion (it installs the sidecar). Find where Antigravity keeps `mcp_config.json` on Windows and set `antigravity.mcp_config_path` in `companion.yaml`, then use Rotate on the web (or re-pair) so the token header is written.
2. Restart Antigravity. Check its sidecar list shows dittoSPACE running. If not, compare our `config.json` entry with what Antigravity's UI writes and fix the nesting.
3. Find `agentapi` on Windows. If it is not on PATH, set `antigravity.agentapi`.
4. Ask the test agent to register its conversation id (proof 5 also checks it can do this alone).
5. Add a test delivery: `route: antigravity-sidecar, device: pc-main, state: pending, session: <conversation id>, attempts: 1`. Do it three times: conversation open, conversation closed, right after an Antigravity restart.
6. Grant `agent_permissions` so the agent's `inbox_read` (`mcp(dittospace/inbox_read)`) runs unattended.
7. Kill the sidecar process. Antigravity must restart it.

## Pass / fail

Pass: the line lands in the conversation in all three states, the agent calls `inbox_read` unattended, it registered its own id, and the sidecar restarts with Antigravity.
Fail: sidecars do not run on Windows, or the call needs approval. Then Antigravity uses `manual`.
