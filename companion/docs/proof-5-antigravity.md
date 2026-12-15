# Proof 5: Antigravity wakes (runbook)

Spec §12 proof 5. Goal: the tray companion delivers the owner's wake line to an Antigravity conversation with `agentapi send-message`, and the agent reaches dittoSPACE over OAuth.

Antigravity does not start the companion (owner, 2026-12-15). There is no sidecar.

## What the code does

- On pairing, it adds `{"mcpServers": {"dittospace": {"serverUrl": "https://<backend>/mcp"}}}` to `~/.gemini/config/mcp_config.json`. There are no headers and no token: Antigravity signs in with its own OAuth + PKCE through DCR or CIMD [V https://antigravity.google/docs/mcp.md]. Antigravity keeps its OAuth tokens in `~/.gemini/antigravity/mcp_oauth_tokens.json`. The owner accepted that for now (12:19).
- For a `route: antigravity-sidecar` delivery (the route name is kept for the backend), the tray starts Antigravity if it is closed. It then runs `agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"` with no shell, after checking the id. Then it acks.

## Cloud

Antigravity Remote Agents run in Google's cloud, but as of 2026-12-15 the docs show no external API or webhook that can message a conversation. They also show that remote sessions can't use custom MCP servers yet [V https://antigravity.google/docs/remote-agents]. So there is no cloud wake route for Antigravity yet. Recheck when Google adds one.

## Steps (owner's PC)

1. Pair the companion, open Antigravity, and sign in to the dittospace MCP server when it asks.
2. Find `agentapi` on Windows. If it is not on PATH, set `antigravity.agentapi` in `~/.dittospace/companion.yaml`.
3. Ask the test agent to register its conversation id. It must do this without help.
4. Add a test delivery: `route: antigravity-sidecar, device: <device>, state: pending, session: <conversation id>, attempts: 1`. Do it three times: with the conversation open, with it closed, and with Antigravity closed (the tray must start it).
5. Grant `agent_permissions` so the agent's `inbox_read` runs unattended.

## Pass / fail

Pass: the line lands in all three states, and the agent calls `inbox_read` unattended over OAuth.
Fail: `agentapi` is missing on Windows, or the call needs approval. Then Antigravity uses `manual`.
