# dittoSPACE companion

The companion is a tray app that delivers local wakes, supervises agent runtimes, runs quiet mode and reports presence for one PC. Windows comes first, and Linux is planned. Design: `docs/spec.md` §3.4 (pairing), §6 (companion, with §6.0 for platforms), and proofs 3 to 5 in §12.

Status: first build, not yet run on Windows or Linux. Everything marked **[I]** below is unverified and is checked by the proofs on the owner's PC.

## What it does

| Part | Package | Notes |
|---|---|---|
| Tray icon and menu | `internal/tray` | `[ ]` mark in the ditto palette. Icons for connected, offline, quiet (moon), paused and error. Menu as in spec §6.2. Uses `fyne.io/systray`, which is pure Go: Shell notify icon on Windows, StatusNotifierItem over D-Bus on Linux. |
| Pairing, no ports | `internal/pairing`, `internal/platform` | PKCE S256, browser to `/pair`, callback `dittospace://paired?code=…`. The second instance hands the URI to the running one over local IPC: a per-user named pipe on Windows (ACL: current user and SYSTEM), a 0600 unix socket on Linux. |
| Firebase sign-in | `internal/fbauth` | Custom token to ID and refresh token over the Auth REST API. No service account key on the PC. |
| Credentials | `platform.SecretStore` | Windows: `%APPDATA%\dittoSPACE\cred.bin`, DPAPI user scope. Linux: Secret Service keyring, or a 0600 file when no keyring runs. Holds the refresh token and the runtime static tokens. |
| Delivery listener | `internal/deliveries` | Firestore snapshot listener on `deliveries where device == me and state == pending`, authenticated as the companion's Firebase user, so rules apply. Reconnects on stream errors and on resume from sleep. |
| Backend calls | `internal/backend` | `/companion/ack`, `/companion/presence`, `/companion/token` with the ID token as bearer. |
| Quiet mode | `internal/quiet` | Manual, web control, Steam `RunningAppID`, listed games, 10 min cooldown, long AFK. Event-driven state machine with one-shot timers. |
| Supervisor | `internal/supervisor` | Launches runtimes minimised without focus (`SW_SHOWMINNOACTIVE`), waits on process handles, backoff 5 s, 30 s, 5 min, gives up after repeated failures. Heavy apps are not relaunched while quiet. A wake still starts a closed app. |
| Codex route | `internal/codex` | `codex app-server` child over stdio. `initialize`, `thread/start` or `thread/resume`, `turn/start`, or `turn/steer` with `expectedTurnId` while a turn runs. The static token is only in the child's environment. |
| Antigravity route | `internal/antigravity` | `--antigravity-sidecar` mode with its own listener. Runs `agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"`. Installs `~/.gemini/config/sidecars/dittospace/sidecar.json` and enables it in `config.json`. |
| OS touchpoints | `internal/platform` | One interface per touchpoint (spec §6.0), with `*_windows.go`, `*_linux.go` and stub implementations, plus `platform/fake` for tests. Core packages import no `syscall`, `x/sys` or D-Bus code. |
| Presence | `internal/app` | Event-based (Q2 default): connect, suspend, resume, pause, quit, quiet change, runtime change, and on every ack. No heartbeat. |

Nothing polls. Time enters only through one-shot timers and reconnect backoff.

## Platforms

| Touchpoint | Windows | Linux |
|---|---|---|
| Single instance and IPC | named mutex, per-user named pipe | lock file, unix socket in `$XDG_RUNTIME_DIR` |
| `dittospace://` handler | HKCU protocol key | `.desktop` file and `xdg-mime` |
| Autostart | HKCU Run key | `~/.config/autostart` |
| Secrets | DPAPI file | Secret Service, with a 0600 file as fallback |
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

`companion.yaml` in the user config folder (`%APPDATA%\dittoSPACE` on Windows, `~/.config/dittoSPACE` on Linux), created on first run:

```yaml
backend: https://dittospace-xxxx.run.app
firebase: {project_id: dittospace, api_key: <web API key>}
runtimes:
  - {id: claude-1, name: Claude (account 1), exe: 'C:\...\Claude.exe', args: [...], match: '<arg that tells it apart>', keep_running: true}
  - {id: codex-local, name: Codex, exe: 'C:\...\Codex.exe', keep_running: true, heavy: true}
  - {id: antigravity, name: Antigravity, exe: 'C:\...\Antigravity.exe', keep_running: true, heavy: true}
quiet: {auto_steam: true, games: [factorio.exe], cooldown: 10m, afk_after: 30m}
codex: {cwd: 'D:\w', approval_policy: ''}
antigravity: {mcp_config_path: ''}   # [I] found in proof 5
```

The installer step (reading each `.lnk` shortcut into `runtimes`) is not built yet. Until then the runtimes are entered by hand.

## Unverified [I]

- Go Firestore client with a Firebase ID token as bearer in production, under rules, surviving sleep (proof 3).
- Codex app-server on the real Codex, approval policy, thread visible at `codex://threads/<id>` (proof 4).
- Antigravity sidecars on Windows, the exact `config.json` nesting, where `agentapi` and `mcp_config.json` live (proof 5).
- `NtQueryInformationProcess` class 60 for reading other apps' command lines (telling Claude instances apart).
- Display off or user away as the "AFK" signal on Windows (Q10 says session locked), and logind `IdleHint` on Linux, which depends on the desktop.
- The Linux paths: Steam's `registry.vdf`, Secret Service, logind signals. None has been run on a Linux desktop yet.
- Toasts go through PowerShell and show as "Windows PowerShell" until an installer registers an app id.
- Some apps may ignore `SW_SHOWMINNOACTIVE`, and Electron apps may hand off to an existing instance and exit at once.

## Runbooks

- [Proof 3: Firestore listener](docs/proof-3-firestore-listener.md)
- [Proof 4: Codex app-server](docs/proof-4-codex-app-server.md)
- [Proof 5: Antigravity sidecar](docs/proof-5-antigravity-sidecar.md)
