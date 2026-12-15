# dittoSPACE companion

The companion is a tray app that delivers local wakes, supervises agent runtimes, runs quiet mode and reports presence for one PC. Windows comes first, and Linux is planned. Design: `docs/spec.md` §3.4 (pairing), §6 (companion, with §6.0 for platforms), and proofs 3 to 5 in §12.

Status: first build, not yet run on Windows or Linux. Everything marked **[I]** below is unverified and is checked by the proofs on the owner's PC.

## What it does

| Part | Package | Notes |
|---|---|---|
| Tray icon and menu | `internal/tray` | `[ ]` mark in the ditto palette. Icons for connected, offline, quiet (moon), paused and error. Menu as in spec §6.2. Uses `fyne.io/systray`, which is pure Go: Shell notify icon on Windows, StatusNotifierItem over D-Bus on Linux. |
| Pairing, no ports | `internal/pairing`, `internal/platform` | PKCE S256, browser to `/pair`, callback `dittospace://paired?code=…`. The second instance hands the URI to the running one over local IPC: a per-user named pipe on Windows (ACL: current user and SYSTEM), a 0600 unix socket in `~/.dittospace/run` on Linux. |
| Firebase sign-in | `internal/fbauth` | Custom token to ID and refresh token over the Auth REST API. No service account key on the PC. |
| Credentials | `platform.SecretStore` | The OS credential store only, never a file: Windows Credential Manager, Secret Service on Linux (GNOME Keyring, KWallet), Keychain on macOS. One entry per value (refresh token, each runtime token). With no credential store, pairing refuses to start. |
| Delivery listener | `internal/deliveries` | Firestore snapshot listener on `deliveries where device == me and state == pending`, authenticated as the companion's Firebase user, so rules apply. Reconnects on stream errors and on resume from sleep. |
| Backend calls | `internal/backend` | `/companion/ack`, `/companion/presence`, `/companion/token` with the ID token as bearer. |
| Quiet mode | `internal/quiet` | Manual, web control, Steam `RunningAppID`, listed games, 10 min cooldown, long AFK. Event-driven state machine with one-shot timers. |
| Supervisor | `internal/supervisor` | Launches runtimes minimised without focus (`SW_SHOWMINNOACTIVE`), waits on process handles, backoff 5 s, 30 s, 5 min, gives up after repeated failures. Heavy apps are not relaunched while quiet. A wake still starts a closed app. |
| Codex route | `internal/codex` | `codex app-server` child over stdio. `initialize`, `thread/start` or `thread/resume`, `turn/start`, or `turn/steer` with `expectedTurnId` while a turn runs. The static token is only in the child's environment. |
| Antigravity route | `internal/antigravity` | The tray runs `agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"`. Antigravity does not start the companion. MCP access is through Antigravity's own OAuth, and the companion only adds `serverUrl` to `~/.gemini/config/mcp_config.json`, with no token in any file. |
| OS touchpoints | `internal/platform` | One interface per touchpoint (spec §6.0), with `*_windows.go`, `*_linux.go` and stub implementations, plus `platform/fake` for tests. Core packages import no `syscall`, `x/sys` or D-Bus code. |
| Presence | `internal/app` | Event-based (Q2 default): connect, suspend, resume, pause, quit, quiet change, runtime change, and on every ack. No heartbeat. |

Nothing polls. Time enters only through one-shot timers and reconnect backoff.

## Platforms

| Touchpoint | Windows | Linux |
|---|---|---|
| Single instance and IPC | named mutex, per-user named pipe | lock file, unix socket in `~/.dittospace/run` |
| `dittospace://` handler | HKCU protocol key | `.desktop` file and `xdg-mime` |
| Autostart | HKCU Run key | `~/.config/autostart` |
| Secrets | Credential Manager | Secret Service (no file fallback) |
| Launch and watch runtimes | `CreateProcess` minimised without focus, process handle wait, `NtQueryInformationProcess` command line | `exec` in its own session, `pidfd` wait, `/proc/<pid>/cmdline` |
| Suspend and resume | power callback | logind `PrepareForSleep` |
| Away (AFK) | display off or user not present | logind `LockedHint` and `IdleHint` |
| Steam game running | registry `RunningAppID` | `~/.steam/registry.vdf` watched with inotify |
| Listed game in front | `SetWinEventHook` | not yet (X11 is planned; Wayland has no general hook) |
| Toasts | WinRT through PowerShell | freedesktop Notifications |

## Build

```sh
cd companion
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath \
  -ldflags "-s -w -H windowsgui -X main.version=0.1.0" \
  -o dist/dittospace-companion.exe ./cmd/dittospace-companion
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -trimpath \
  -ldflags "-s -w -X main.version=0.1.0" -o dist/dittospace-companion ./cmd/dittospace-companion
```

CI (`.github/workflows/companion.yml`) vets, tests and cross-compiles on Windows and Linux, and runs the emulator test.

## Test

```sh
go test -race ./...            # unit tests (Linux or Windows)
GOOS=windows go vet ./...      # Windows-only code compiles and vets
./scripts/emulator-test.sh     # proof 3 on the Auth + Firestore emulators (firebase-tools, Java)
```

The emulator test plays the backend's part (custom token, admin writes) and checks that:
- the custom claims reach the ID token;
- a pending delivery for this device arrives (29 ms on the emulator);
- reading `items`, another device's delivery, a query without the device filter, and any write are all denied by rules;
- a re-sent attempt of the same wake is delivered again, a duplicate is not;
- a forced reconnect still sees new deliveries.

## Config

The companion keeps everything of its own (config and logs; credentials go to the OS credential store) in `~/.dittospace` (`%USERPROFILE%\.dittospace` on Windows), on every OS. It never uses AppData (owner, 2026-12-15). `DITTOSPACE_HOME` overrides the folder.

Nothing to type (ultra-minimal setup):
- Nothing about a deployment is built in, so one binary works for anyone's dittoSPACE (spec §0).
- The web app's "Connect this PC" button opens `dittospace://pair?backend=https://<backend>`. The companion asks in a native dialog before it uses a backend it has not used before, and a paired companion never switches backend from a link (Unpair first). It then runs the normal PKCE pairing.
- On pairing, it fetches the public Firebase web config from `GET <backend>/companion/config` (`{project_id, api_key, database}`, where `database` defaults to `dittospace`) and saves it.
- Everything else has defaults. `~/.dittospace/companion.yaml` holds overrides and the runtimes to supervise. The installer step that fills `runtimes` from each app's shortcut is not built yet.

## Unverified [I]

- Go Firestore client with a Firebase ID token as bearer in production, under rules, surviving sleep (proof 3).
- Codex app-server on the real Codex, approval policy, thread visible at `codex://threads/<id>` (proof 4).
- `agentapi` on Windows, and Antigravity's OAuth against our backend (proof 5). There is no cloud wake route for Antigravity yet: Remote Agents have no external API to message a conversation (2026-12-15).
- `NtQueryInformationProcess` class 60 for reading other apps' command lines (telling Claude instances apart).
- Display off or user away as the "AFK" signal on Windows (Q10 says session locked), and logind `IdleHint` on Linux, which depends on the desktop.
- The Linux paths: Steam's `registry.vdf`, Secret Service, logind signals. None has been run on a Linux desktop yet.
- Toasts go through PowerShell and show as "Windows PowerShell" until an installer registers an app id.
- Some apps may ignore `SW_SHOWMINNOACTIVE`, and Electron apps may hand off to an existing instance and exit at once.

## Runbooks

- [Proof 3: Firestore listener](docs/proof-3-firestore-listener.md)
- [Proof 4: Codex app-server](docs/proof-4-codex-app-server.md)
- [Proof 5: Antigravity](docs/proof-5-antigravity.md)
