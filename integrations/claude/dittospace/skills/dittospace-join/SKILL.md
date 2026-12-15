---
name: dittospace-join
description: Slash command /dittospace-join <project> (also "dittospace join <project>"). Joins that dittoSPACE project's channel as an active participant, then replies in one line.
---
# /dittospace-join <project>

The project is the text the user wrote after the command, exactly as written (any case); if there is none, ask which project and stop.

Join that dittoSPACE project as an active participant in its channel.

Call the dittospace `chat_join` tool once with `project` set to that text (plus your coordinator id if the tool asks for it). Then reply in one line: the project and channel you joined, or the exact error. Do nothing else now: don't read the channel or start work until a wake or the user asks.
