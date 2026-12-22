# Activity data

Time entries that an AI derives from ActivityWatch and sends to the companion. They stay on the user's PC.

## The call

The plugin is optional and off by default. Turn it on in the companion: Preferences → General → ActivityWatch local plugin.

`POST http://127.0.0.1:18475/mcp` is an MCP endpoint with one tool, `activity_push`. It is the only call the endpoint offers.

- No sign-in. It listens on `127.0.0.1` only and can only add or replace activity entries. It never returns stored entries.
- `Content-Type` must be `application/json`. Requests with an `Origin` header are refused, so web pages cannot use it.
- Pushing an existing `id` replaces that entry. If any entry is invalid, nothing is saved.
- One call takes 1 to 1000 entries and at most 4 MiB.

## Schema of an entry

| Field | Required | Type | Rule |
| --- | --- | --- | --- |
| `id` | yes | string | 1 to 120 characters, chosen by the sender and stable across pushes |
| `date` | yes | string | the user's local calendar date, `YYYY-MM-DD`; split entries at midnight |
| `duration_seconds` | yes | integer | 1 to 86400 |
| `project` | no | string | up to 96 characters: a dittoSPACE project ID or a custom name |
| `task_id` | no | string | up to 48 characters, such as `CAD-42` |
| `task_name` | no | string | up to 120 characters, used when there is no `task_id` |
| `start`, `end` | no | string | ISO-8601 times; `end` is after `start` |
| `source` | no | string | up to 48 characters; default `activitywatch` |
| `notes` | no | string | up to 240 characters |

Unknown fields are refused.

## The file

`~/.dittospace/activity/activity.md`, one table row per entry, sorted by date:

```markdown
---
schema: dittospace-activity/1
---

# Activity

| date | project | task_id | task_name | duration_seconds | start | end | source | notes | id |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 2026-01-05 | example | EX-1 |  | 3600 |  |  | activitywatch |  | example-1 |
```

`|` and `\` in a cell are escaped with `\`. The file can be edited by hand. If a row cannot be read, pushes fail with its line number and the file is left as it is.

## Local only

The data is private (owner, 2026-12-22). The Activity page shows the graph only when the companion's local server serves it. The hosted site shows no ActivityWatch data and makes no request to the user's PC.

If it is wanted online later, the companion gets its own integration that uploads it, and it is stored online as private data. That is not built.
