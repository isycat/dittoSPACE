#!/bin/sh
# Builds the paste-ready prompts from docs/onboarding-prompt.md:
# each runtime block with [CORE] replaced by the core block.
set -eu
cd "$(dirname "$0")"
src=../onboarding-prompt.md
block() { # print the ```text block that follows the heading "### $1"
  awk -v h="### $1" 'index($0,h)==1{f=1;next} f&&/^```text$/{p=1;next} p&&/^```$/{exit} p{print}' "$src"
}
block Core > core.tmp
for rt in Claude Codex Antigravity; do
  out=$(echo "$rt" | tr 'A-Z' 'a-z').txt
  block "$rt" | awk 'FNR==NR{core=core $0 "\n"; next} $0=="[CORE]"{printf "%s", core; next} {print}' core.tmp - > "$out"
done
rm -f core.tmp
