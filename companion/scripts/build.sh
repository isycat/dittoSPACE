#!/usr/bin/env bash
# Builds the Windows and Linux binaries into dist/. The Windows exe gets the
# [ ] icon, version info and a manifest (per-monitor-v2 DPI awareness,
# Common Controls v6) through go-winres. Pure Go, no Python.
#   VERSION=0.1.0 ./scripts/build.sh
set -euo pipefail
cd "$(dirname "$0")/.."
VERSION="${VERSION:-0.1.0}"
SHA="$(git rev-parse --short HEAD 2>/dev/null || echo dev)"
NUM="${VERSION%%-*}"        # 0.1.0
OUT="${OUT:-dist}"
# Self-update settings (empty = this build never updates itself):
#   DSP_UPDATE_FEED    URL of the signed latest.json
#   DSP_UPDATE_PUBKEY  base64 ed25519 key that signs it (dsp-release pubkey)
#   BUILD              build number, unix seconds (default: now)
BUILD="${BUILD:-$(date +%s)}"
U=github.com/isycat/dittoSPACE/companion/internal/update
UPD="-X $U.Build=$BUILD -X $U.Feed=${DSP_UPDATE_FEED:-} -X $U.PublicKey=${DSP_UPDATE_PUBKEY:-}"
mkdir -p "$OUT"
# The integration files (plugin, skills, rules) ship inside the exe, so
# "Connect apps" works without a checkout.
A=internal/connect/assets
find "$A" -mindepth 1 ! -name README.md -exec rm -rf {} + 2>/dev/null || true
cp -r ../integrations "$A/integrations"
cp -r ../.claude-plugin "$A/.claude-plugin"
rm -f "$A/integrations/install.sh"
go run ./cmd/genicon winres
go run github.com/tc-hib/go-winres@v0.3.3 make --in winres/winres.json \
  --out cmd/dittospace-companion/rsrc \
  --product-version "$NUM.0" --file-version "$NUM.0"
CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath \
  -ldflags "-s -w -H windowsgui -X main.version=$VERSION-$SHA $UPD" \
  -o "$OUT/dittospace-companion.exe" ./cmd/dittospace-companion
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath \
  -ldflags "-s -w -X main.version=$VERSION-$SHA $UPD" \
  -o "$OUT/dittospace-companion" ./cmd/dittospace-companion
echo "built $VERSION-$SHA into $OUT"
