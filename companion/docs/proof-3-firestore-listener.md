# Proof 3: companion Firestore listener (runbook)

Spec §12 proof 3. Goal: the companion listens to its own pending deliveries with a scoped Firebase user credential under rules, and survives sleep.

## Done already (emulator, 2026-12-15)

`scripts/emulator-test.sh` passes: custom token sign-in, delivery seen in 29 ms, other reads and writes denied by rules, re-sent attempt delivered, reconnect works. That covers the rules side. It does not cover production auth (Google may treat a server SDK with a user token differently), sleep, or billing.

## Needs, before running on the owner's PC

These create cloud resources, so they wait for the owner's go-ahead:
1. A Firebase project (Spark or Blaze with the budget from §10), Firestore in `us-central1` (Q13), Auth enabled.
2. The rules from spec §3.5 deployed.
3. A way to mint the custom token. Until the backend's `/pair/token` exists, a one-off script with the Admin SDK on a trusted machine (never on the PC under test) mints a token for uid `companion-pc-main` with claims `{companion: true, device: "pc-main", runtimes: ["codex-local","antigravity"]}`.

## Steps

1. Build `dist/dittospace-companion.exe` (README) and put `companion.yaml` with `firebase.project_id` and `firebase.api_key`.
2. Pair with the minted token (a stub `/pair/token` that returns it, or a debug flag to be added for this run).
3. Check Windows Credential Manager (Generic Credentials) holds the `dittoSPACE companion` entries, and that no credential file exists in `%USERPROFILE%\.dittospace\`. Search the disk for `"private_key"` to be sure there is no service account key.
4. In the console, add `deliveries/w_t1` with `device: pc-main, state: pending, route: control, cmd: quiet_on, attempts: 1`. The tray should turn quiet in under 2 s. Note the time from the companion log.
5. Try the denied reads from the PC with the companion's token (a debug command, or the emulator test pointed at production): `items/<any>`, another device's delivery. Both must fail with PERMISSION_DENIED.
6. Sleep the PC 45 min. Wake it. Without touching the companion, add `deliveries/w_t2` (`cmd: quiet_off`). It must apply in under 30 s.
7. Check Firestore usage in the console for the day against the docs: a listener costs one read per document in the initial result and one per change, and a reconnect after more than 30 minutes offline is billed as a new query. [V] https://firebase.google.com/docs/firestore/pricing#listens

## Pass / fail

Pass: steps 4 to 7 as written, ±10% on reads.
Fail: the Go client cannot authenticate as a user under rules. Fallbacks from the spec: Firestore REST `listen`, or a hidden WebView2 with the JS SDK.
