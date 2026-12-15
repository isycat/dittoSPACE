---
description: Make this thread the dittoSPACE coordinator for a project
argument-hint: <project>
---
Make this thread the dittoSPACE coordinator for project "$ARGUMENTS". If that is empty, ask me which project and stop.

Call the dittospace `register` tool once with `project: "$ARGUMENTS"` exactly as written, no `coordinator` id (the server picks it), and `where` and `address` as the dittospace-coordinator skill says for this app.

Then reply in one line: the coordinator id and project that register returned, or its exact error. Only register. Do not call `inbox_read` or any other tool, start work, read items or chat, or wait and poll. Later, act only when a dittoSPACE wake message arrives.
