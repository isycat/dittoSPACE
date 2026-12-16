#!/usr/bin/env bash
# Makes a companion release that installed companions pick up by
# themselves (internal/update). Builds locally; uses no CI minutes.
#
#   scripts/release.sh build
#       builds into dist/release/<build>/ and writes dist/release/latest.json
#   DSP_UPDATE_GCS=bucket/prefix/ scripts/release.sh publish
#       uploads the binaries, then latest.json (last, so a companion never
#       sees a manifest whose files aren't there yet). Needs gcloud signed in.
#
# The dittoSPACE server serves the release at /companion/update and signs
# the manifest with update_key from its secrets (Secret Manager); nothing is
# signed here and no key is on this machine.
set -euo pipefail
cd "$(dirname "$0")/.."
R=dist/release
case "${1:-}" in
build)
  BUILD="${BUILD:-$(date +%s)}"
  rm -rf "$R"; mkdir -p "$R/$BUILD"
  BUILD=$BUILD OUT="$R/$BUILD" ./scripts/build.sh
  ASSETS=$(go run ./cmd/assetshash)
  V="$(cat VERSION 2>/dev/null || echo 0.1.0)-$(git rev-parse --short HEAD)"
  f() { # file platform
    printf '"%s":{"object":"%s","sha256":"%s","size":%s}' "$2" "PREFIX$BUILD/$(basename "$1")" \
      "$(sha256sum "$1" | cut -d' ' -f1)" "$(stat -c %s "$1")"
  }
  printf '{"version":"%s","build":%s,"assets":"%s","files":{%s,%s}}\n' "$V" "$BUILD" "$ASSETS" \
    "$(f "$R/$BUILD/dittospace-companion.exe" windows-amd64)" "$(f "$R/$BUILD/dittospace-companion" linux-amd64)" > "$R/latest.json"
  echo "$BUILD" > "$R/BUILD"
  echo "built $V (build $BUILD) in $R"
  ;;
publish)
  : "${DSP_UPDATE_GCS:?set DSP_UPDATE_GCS=bucket/prefix/}"
  P="${DSP_UPDATE_GCS#*/}"; B="${DSP_UPDATE_GCS%%/*}"
  BUILD=$(cat "$R/BUILD")
  gcloud storage cp "$R/$BUILD/dittospace-companion.exe" "$R/$BUILD/dittospace-companion" "gs://$B/$P$BUILD/"
  sed "s#PREFIX#$P#g" "$R/latest.json" > "$R/latest.publish.json"
  gcloud storage cp "$R/latest.publish.json" "gs://$B/${P}latest.json"
  echo "published build $BUILD to gs://$B/$P"
  # Push "update now" to every paired PC (the companion never polls). The
  # owner key goes from Secret Manager to curl over a pipe, never a file or argv.
  if [ -n "${DSP_URL:-}" ]; then
    gcloud secrets versions access latest --secret "${DSP_SECRET:-dittospace-secrets}" \
      | tr -d '\r' | sed -n -E "s/^owner_key:[[:space:]]*[\"']?([^\"']*)[\"']?[[:space:]]*$/X-DS-Owner-Key: \1/p" \
      | curl -fsS -X POST -d "" -H @- "$DSP_URL/admin/companion-release"  # prints {"devices":N}: how many PCs were told
  else
    echo "set DSP_URL=<backend url> to tell paired PCs to update now"
  fi
  ;;
*) sed -n 2,14p "$0"; exit 2 ;;
esac
