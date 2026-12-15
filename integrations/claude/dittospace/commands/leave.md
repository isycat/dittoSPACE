---
description: Stop taking part in a dittoSPACE project's channel, leaving it in a good state
argument-hint: <project>
---
Leave dittoSPACE project "$ARGUMENTS": stop being an active participant in its channel. If that is empty, ask me which project and stop.

Before leaving, leave a shared project in a good state: release any claims you hold there (`claim_release`), give items you were working on a correct state with a one-line `task_comment`, and if work is unfinished, post a short handover in the project's channel saying what is done and what is left.

Then call the dittospace `chat_leave` tool once with `project: "$ARGUMENTS"` as written (plus your coordinator id if the tool asks for it), and reply in one line: what you cleaned up and that you left, or the exact error. Do nothing else.
