#!/usr/bin/env bash
# Publishes a companion release that installed companions pick up by
# themselves (internal/update). Uses no CI minutes.
#
#   DSP_RELEASE_REPO=owner/repo DSP_UPDATE_PUBKEY=… scripts/release.sh build
#       builds into dist/release/ and writes dist/release/latest.json
#   dsp-release sign dist/release/latest.json
#       on the machine whose OS credential store holds the signing key
#   DSP_RELEASE_REPO=owner/repo scripts/release.sh publish
#       uploads the binaries to release companion-<build>, and latest.json
#       + latest.json.sig to release companion-latest (needs gh)
#
# The repo must be public: companions download without a GitHub login.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${DSP_RELEASE_REPO:?set DSP_RELEASE_REPO=owner/repo}"
R=dist/release
FEED="https://github.com/$DSP_RELEASE_REPO/releases/download/companion-latest/latest.json"
case "${1:-}" in
build)
  : "${DSP_UPDATE_PUBKEY:?set DSP_UPDATE_PUBKEY (dsp-release pubkey)}"
  BUILD="${BUILD:-$(date +%s)}"
  rm -rf "$R"; mkdir -p "$R"
  BUILD=$BUILD OUT=$R DSP_UPDATE_FEED=$FEED ./scripts/build.sh
  CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -o "$R/dsp-release.exe" ./cmd/dsp-release
  ASSETS=$(go run ./cmd/dsp-release assets)
  V="$(cat VERSION 2>/dev/null || echo 0.1.0)-$(git rev-parse --short HEAD)"
  go run ./cmd/dsp-release manifest -version "$V" -build "$BUILD" -assets "$ASSETS" \
    -base "https://github.com/$DSP_RELEASE_REPO/releases/download/companion-$BUILD" \
    "$R/dittospace-companion.exe=windows-amd64" "$R/dittospace-companion=linux-amd64" > "$R/latest.json"
  echo "$BUILD" > "$R/BUILD"
  echo "built $V (build $BUILD); now sign $R/latest.json"
  ;;
publish)
  [ -s "$R/latest.json.sig" ] || { echo "sign $R/latest.json first" >&2; exit 1; }
  BUILD=$(cat "$R/BUILD")
  rel() { # tag -> release id, creating it if needed
    gh api "repos/$DSP_RELEASE_REPO/releases/tags/$1" --jq .id 2>/dev/null ||
      gh api "repos/$DSP_RELEASE_REPO/releases" -f tag_name="$1" -f name="$1" -F prerelease=$2 --jq .id
  }
  up() { # release id, file
    local name; name=$(basename "$2")
    for a in $(gh api "repos/$DSP_RELEASE_REPO/releases/$1/assets" --jq ".[] | select(.name==\"$name\") | .id"); do
      gh api -X DELETE "repos/$DSP_RELEASE_REPO/releases/assets/$a"
    done
    gh api -X POST -H "Content-Type: application/octet-stream" --input "$2" \
      "https://uploads.github.com/repos/$DSP_RELEASE_REPO/releases/$1/assets?name=$name" --jq .browser_download_url
  }
  id=$(rel "companion-$BUILD" false)
  up "$id" "$R/dittospace-companion.exe"; up "$id" "$R/dittospace-companion"
  lid=$(rel companion-latest true)
  up "$lid" "$R/latest.json"; up "$lid" "$R/latest.json.sig"
  echo "published build $BUILD; feed $FEED"
  ;;
*) sed -n 2,14p "$0"; exit 2 ;;
esac
