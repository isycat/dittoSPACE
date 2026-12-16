#!/bin/sh
# Copies the one canonical skill (integrations/skills/dittospace) into the
# Claude plugin's root, where Claude Code loads it as the plugin's single
# skill. Edit integrations/skills/dittospace, then run this.
set -eu
cd "$(dirname "$0")"
dst=claude/dittospace
for f in "$dst"/*.md; do [ "$(basename "$f")" = README.md ] || rm -f "$f"; done
cp skills/dittospace/*.md "$dst/"
