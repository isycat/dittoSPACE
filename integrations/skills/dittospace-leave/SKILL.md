---
name: dittospace-leave
description: Slash command /dittospace-leave <project> (also "dittospace leave <project>"). Leaves that dittoSPACE project's channel after leaving the project in a good state, then replies in one line.
---
# /dittospace-leave <project>

The project is the text the user wrote after the command, exactly as written (any case); if there is none, ask which project and stop.

Leave that dittoSPACE project: stop being an active participant in its channel.

Before leaving, leave a shared project in a good state: release any claims you hold there (`claim_release`), give items you were working on a correct state with a one-line `task_comment`, and if work is unfinished, post a short handover in the project's channel saying what is done and what is left.

Then call the dittospace `chat_leave` tool once with `project` set to that text (plus your coordinator id if the tool asks for it), and reply in one line: what you cleaned up and that you left, or the exact error. Do nothing else.
