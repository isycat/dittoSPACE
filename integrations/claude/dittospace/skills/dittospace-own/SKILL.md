---
name: dittospace-own
description: Slash command /dittospace-own <project> (also "dittospace own <project>"). Makes this thread the dittoSPACE coordinator for that project. Only registers, then replies in one line.
---
# /dittospace-own <project>

The project is the text the user wrote after the command, exactly as written (any case, e.g. `exampleCAD`). If there is none, ask which project and stop.

Call the dittospace `register` tool once:

- `project`: that text, unchanged
- no `coordinator` id: the server picks it (this runtime's coordinator of that project, or a new `<project>-<runtime>`)
- `where` and `address` for this app:

| App | where | address |
|---|---|---|
| Claude cloud session or claude.ai | `cloud` | `{kind: "claude_session", id: <your own session id>}` |
| Claude Code on a PC | `local` | `{kind: "claude_session", id: <your own session id>}` |
| Codex | `local` | `{kind: "codex_thread", id: <this thread's id>}` |
| Antigravity | `local` | `{kind: "antigravity_conversation", id: <value of ANTIGRAVITY_CONVERSATION_ID>}` |

Then reply in one line: the coordinator id and project that `register` returned, or its exact error. If register says this project already has a Claude coordinator in another session, tell me its name and ask whether to move it to this session; only if I say yes, call register again with `move: true`.

Only register. Do not call `inbox_read` or any other tool, start work, read items or chat, or wait and poll. Later, act only when a dittoSPACE wake message arrives (see the `dittospace-coordinator` skill). For later: to report a bug or ask for a feature in any other project, task_create there with kind bug or feature, or just post in its channel; whoever follows that project is woken.
