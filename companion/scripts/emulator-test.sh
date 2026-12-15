#!/usr/bin/env bash
# Runs the proof-3 emulator test: Auth + Firestore emulators with the rules in
# testdata/firestore.rules. Needs firebase-tools and Java 11+.
set -euo pipefail
cd "$(dirname "$0")/../testdata"
exec firebase emulators:exec --only auth,firestore --project demo-dittospace \
  "cd .. && DITTO_AUTH_EMULATOR=127.0.0.1:9099 DITTO_FS_EMULATOR=127.0.0.1:8080 go test -tags emulator -count=1 -v ./internal/deliveries/"
