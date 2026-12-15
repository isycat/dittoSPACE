# Proof 6: git writer under concurrent writes, index reconciliation

Spec §12 proof 6. Code: `backend/internal/gitstore` (writer) and `backend/internal/indexsync` (Firestore index).

Status 2026-12-15: **passes against a local bare repo, with the in-memory store and with the Firestore emulator.** Not yet run against GitHub: that needs a real test repo and the `dittospace-data` App, which need the owner's go ahead.

## How to run

```sh
cd backend
go test -race ./internal/gitstore/ ./internal/indexsync/
# with the Firestore emulator (firebase-tools downloads the jar):
npx firebase setup:emulators:firestore
java -jar ~/.cache/firebase/emulators/cloud-firestore-emulator-v*.jar --host=127.0.0.1 --port=8086 &
FIRESTORE_EMULATOR_HOST=127.0.0.1:8086 go test -race ./internal/...
```

## Pass criteria and results

| Spec pass criterion | Test | Result |
|---|---|---|
| 20 concurrent `task_set_state` on different items, no lost update | `TestConcurrentWritesDifferentItems`, proof subtest 1 | Pass. 20 writes landed in 2 batched commits; every item and board row has its new state. |
| 5 on the same item with stale `base_sha`: merges apply | `TestStaleBaseMergesAndConflicts`, proof subtest 2 | Pass. State, title, priority, assignee, comment and a reaction from one stale base all merged with an earlier area change. |
| 2 conflicting on the same field: `stale_sha` | same | Pass. One wins; the other gets `stale_sha` with the field, its current value and the item's current blob sha. |
| No unhandled 409 | `TestRefMovedIsRetried` | Pass. An outside commit landing just before ours twice in a row is retried; after 3 retries the write returns `unavailable`. |
| p95 < 3 s per write at queue depth 1 | `TestLatencyDepthOne` | Local only: p95 about 20 ms. GitHub latency still to measure. |
| Kill the process once mid-write | proof subtest "kill mid-write" | Pass. The commit landed, the index was not written, the caller got an error (not success). After restart the cold start indexed it. |
| A manual edit reaches board and item docs | proof subtest "outside edit" (plain `git clone`/`push`) | Pass. Title edit, a deleted item and a broken file (shown as an invalid row) all reach the index; `config/` changes are held in `sys/git.pending_config` for the owner; `wiki/` is ignored. |
| A dropped webhook is caught at cold start | proof subtest "dropped webhook" | Pass. |
| The backend's own pushes cause 0 Firestore writes | proof subtest "own pushes" | Pass: 0 writes and 0 reads for the push webhook of our own commit. An idle cold start also writes nothing. |

Extra case covered: an outside push that lands between our last index update and our next commit (its webhook not yet handled) is indexed together with our commit, so `sys/git.head_sha` always means "everything up to here is indexed".

## Design choices made here (not in the spec before)

- **Merge rule detail.** Ops that set a value (state, title, priority, area, goal, roadmap, done_when, body) are strict per field. Ops that add or remove one element (assign add/remove, link add/remove, a reaction, a comment) always merge, since they commute. Body stays strict, as the spec says.
- **Batches.** A batch is whatever is queued when the writer becomes free (max 50). Commit author is the actor when the batch has one actor, else `dittoSPACE <bot@dittospace>`; every actor gets a `DittoSpace-Actor:` trailer.
- **Index lock.** The writer holds the index lock from commit to index write, so the push webhook for our own commit waits and then sees `after == head_sha` (0 cost).
- **Index writes.** One Firestore transaction per touched project: read the board, rewrite rows (keeping each row's `claim`), set item docs. `sys/git.head_sha` is written last, so a crash part way is redone by the next catch-up (all writes idempotent).
- **Board.** Open items only. Done and dropped rows are dropped from the board; the `~done-{n}` chunks are not built yet.

## Unverified [I] (GitHub remote, `gitstore/github.go`)

Written to the spec and tested only against a fake server:
- Exact status codes: 409 for a Contents PUT with a stale file sha, 422 for a non-fast-forward ref update (the retry rule itself is [V review E10]).
- An explicit `"sha": null` tree entry deletes a path.
- Compare lists at most 300 files (we rebuild from the tree when a compare hits it).
- An empty repo answers the ref lookup with 404 or 409.
- Tree listing truncation limit.

Not built here: `body_html` rendering, the item counter, the `~done` chunks, HMAC checking (webhook router), events for approvals.
