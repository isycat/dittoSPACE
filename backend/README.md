# dittoSPACE backend (proof stub)

Go module `github.com/isycat/dittoSPACE/backend`. This build is the stub for
spec §12 proofs 1 (Claude API fire → `wake_relay` → coordinator) and 2 (MCP
auth from every runtime). Spec: `docs/spec.md` §3–5, §12.

| Package | What |
|---|---|
| `cmd/dittospace` | server main, route wiring, end-to-end tests |
| `internal/authz` | OAuth 2.1 server (RFC 9728/8414 metadata, stateless DCR, CIMD, PKCE S256, refresh rotation with reuse revocation, RFC 7009 revoke), ES256 access JWTs, static `dsp_` tokens |
| `internal/mcpserver` | `/mcp`, streamable HTTP, stateless, JSON responses. Tools: `whoami`, `register`, `wake_relay`, `inbox_read`, `task_get`, `task_comment` |
| `internal/wake` | events → inbox → one wake per agent; coalescing, re-send rules, depth limit, no self-wake, pair cap, wake budget; Claude routine fire |
| `internal/admin` | owner-only stand-ins for screens that don't exist yet, plus per-IP limiter |
| `internal/store` | in-memory stand-in for the Firestore collections, with a YAML snapshot |
| `internal/items` | the item interface the tools use; in-memory fake until `internal/gitstore` lands |
| `internal/gitstore` | git writer, owned by the git writer work stream (not here) |
| `internal/importer`, `cmd/import-backlog` | legacy backlog import, dry run only (spec §9): exampleCAD markdown and exampleCODE/examplemesh YAML backlogs to item files plus a report with a round-trip check. Golden tests in `internal/importer/testdata` (`go test ./internal/importer -update` rewrites them) |

Stub-only shortcuts (each replaced later, none in production):
- Owner sign-in on the consent page and `/admin/*` is `DS_OWNER_KEY`, not Firebase.
- State is memory + `.dsstate/state.yaml`, not Firestore. One process only.
- One fake item, `PROOF-1`.

## Run

```
go test ./...
DS_PUBLIC_URL=https://<public host> DS_OWNER_KEY=<16+ chars> go run ./cmd/dittospace
```

Config comes from the data repo's `config/` folder when `DS_DATA_REPO` is set. For a local run, point `DS_CONFIG_DIR` at a folder such as `testdata/config` (proof coordinators and runtimes); with neither, the config is empty. 
`DS_STATE_DIR` to `.dsstate` (signing key and state; git-ignored), `PORT` to 8080.

How to run the proofs: [PROOFS.md](PROOFS.md).
