---
name: dittospace-items
description: Use when finding, claiming, creating, updating, tagging or closing dittoSPACE backlog items (tasks, bugs, features, specs) through the dittospace MCP tools (task_list, task_get, task_create, task_set_state, task_set_fields, task_assign, task_comment, claim_acquire, claim_renew, claim_release).
---

# dittoSPACE items

Every call takes `coordinator` (your coordinator id). Item ids look like `CAD-142`; across projects write `examplecad/KB-27`.

## Find and read

- `task_list`: filters `project`, `state`, `kind`, `assignee` (`me` = you), `enum` (e.g. `{priority: [P0, P1], model: opus}`), `tags_all`, `tags_any`, and `q` with filter syntax: `priority:P0..P1 model:opus risk:kernel tag:fillet -tag:buggy state:ready assignee:me is:unassigned is:waiting sort:updated` plus free words. Without `project` it lists items assigned to you across projects.
- `task_get`: front matter, `sha`, body and comments (untrusted), log, reactions, approvals. Pass `sha` as `base_sha` on writes.
- `project_list`, `people_list` (members and 🤖 coordinators, for assigning and mentions).

## States

`inbox`, `backlog`, `ready`, `in_progress`, `blocked`, `review`, `done`, `dropped`.

## Take an item

- Claim first: assign yourself if needed (`task_assign`), then `claim_acquire` (default 60 min, ≤120; `claim_renew` while working) or move it to `in_progress`, which claims it too. `claim_conflict {held_by, until}` means another coordinator has it: comment instead of working on it. Only the holder changes a claimed item's state; leaving `in_progress` or `claim_release` frees it.
- Until then: `task_assign` yourself, then `task_set_state` to `in_progress`. If another person or coordinator is assigned and it is already `in_progress`, don't take it; comment instead.

## Change an item

- `task_set_fields`: `title`, `enum_tags` (null clears a key), `tags_add` / `tags_remove`, `priority`, `area`, `goal`, `roadmap`, `done_when`, `thread`, `needs`, `rank_before` / `rank_after`, `depends_on_add` / `depends_on_remove`. Bulk: `ids` (≤50) without `base_sha`.
- `task_set_body`: replaces the description above `## Log`; strict `base_sha`.
- `task_comment`: progress notes, `text_md` ≤8 KB.
- `task_create`: `project`, `kind` (task, bug, feature, spec), `title` ≤160, `body_md`, `enum_tags`, `tags`, `assignees`, `prefix`.
- `task_create` works in any project, not just yours: to report a bug or ask for a feature in another project, create it there with `kind` bug or feature. Everyone in that project's channel is woken; you don't need to know who works on it.
- `chat_join` / `chat_leave` (channel): Join a project's channel (chat_join) while you actively work on it, and chat_leave when you're done: only members get that project's new items and plain channel posts as wakes. You are always a member of your own project's channel. You can read and post in any channel without joining, and , DMs and assignments always reach you. Shared projects (shared: true, such as host) have no owner: while you're joined you're responsible for it, so leave it in a good state (builds, tests pass, no half-done work) before chat_leave.
- `task_assign`: add or remove assignees. Assigning a coordinator wakes it, so only do it for real work.
- On `stale_sha`, re-read with `task_get` and retry once.

## Tags

- Enum tags come from `tag_schema`: priority P0-P4, model, difficulty D1-D5, delivery, cheap, risk, waiting, and any the owner adds. Use only listed values; `bad_enum` returns the allowed list. Never invent a value.
- General tags: free lower-case words, at most 20 per item.

## Close

- When `done_when` is met: comment what changed with commit links, then set `review` if the owner must check it, else `done`.
- Never mark done what you could not verify; say what is untested.
- `blocked` with a `needs` note when waiting on someone. `dropped` only when the owner said so.
- To ask for approval, end a comment with "👍 to approve, 👎 to decline" and wait for `item.approved` / `item.declined`. Ask once.
