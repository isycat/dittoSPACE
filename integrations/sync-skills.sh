#!/bin/sh
# Copies the canonical skills (integrations/skills) into each runtime package
# that must carry its own copy. Edit integrations/skills, then run this.
set -eu
cd "$(dirname "$0")"
for dst in claude/dittospace/skills; do
  rm -rf "$dst"; mkdir -p "$dst"
  cp -R skills/. "$dst/"
done
