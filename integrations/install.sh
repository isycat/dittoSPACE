#!/usr/bin/env bash
# Installs the dittoSPACE coordinator integrations on this machine.
#
#   integrations/install.sh [claude] [codex] [antigravity]     (default: all three)
#
# The MCP URL comes from $DITTOSPACE_MCP_URL, else `mcp_url:` in
# ~/.dittospace/deploy.yaml (see backend/deploy/deploy.example.yaml).
# Claude config dirs: $DITTOSPACE_CLAUDE_DIRS, space separated; "default" means
# CLAUDE_CONFIG_DIR unset (the normal ~/.claude + ~/.claude.json). Default: "default".
#
# Writes no tokens anywhere: Claude and Antigravity sign in with OAuth, Codex
# gets its token from the companion (OS credential store, child env only).
# Works in Git Bash on Windows, and on macOS and Linux. No Python.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
INT="$ROOT/integrations"
targets=("$@"); [ ${#targets[@]} -eq 0 ] && targets=(claude codex antigravity)

url=${DITTOSPACE_MCP_URL:-}
if [ -z "$url" ] && [ -f "$HOME/.dittospace/deploy.yaml" ]; then
  url=$(sed -n 's/^mcp_url:[[:space:]]*\([^#[:space:]]*\).*/\1/p' "$HOME/.dittospace/deploy.yaml" | tr -d '\r"' | head -1)
fi
case "$url" in https://*/mcp) ;; *)
  echo "install: set DITTOSPACE_MCP_URL or mcp_url in ~/.dittospace/deploy.yaml (https://.../mcp); got '$url'" >&2; exit 1;;
esac

# json_set FILE PLUGIN_ID KEY VALUE: sets pluginConfigs[PLUGIN_ID].options[KEY] = VALUE,
# keeping everything else. Uses node, else PowerShell, else jq.
json_set() {
  local f=$1 id=$2 k=$3 v=$4
  [ -s "$f" ] || echo '{}' > "$f"
  if command -v node >/dev/null 2>&1; then
    node -e 'const fs=require("fs");const [f,id,k,v]=process.argv.slice(1);let j;try{j=JSON.parse(fs.readFileSync(f,"utf8"))}catch(e){console.error("install: "+f+" is not valid JSON ("+e.message+"); fix it and run again");process.exit(1)};j.pluginConfigs??={};j.pluginConfigs[id]??={};j.pluginConfigs[id].options??={};j.pluginConfigs[id].options[k]=v;fs.writeFileSync(f,JSON.stringify(j,null,2)+"\n")' "$f" "$id" "$k" "$v"
  elif command -v powershell.exe >/dev/null 2>&1; then
    local wf; wf=$(cygpath -w "$f" 2>/dev/null || echo "$f")
    DS_F="$wf" DS_ID="$id" DS_K="$k" DS_V="$v" powershell.exe -NoProfile -Command '
      $f=$env:DS_F; try { $j = Get-Content -Raw $f | ConvertFrom-Json -ErrorAction Stop } catch { [Console]::Error.WriteLine("install: $f is not valid JSON; fix it and run again"); exit 1 }
      if (-not $j.pluginConfigs) { $j | Add-Member pluginConfigs ([pscustomobject]@{}) }
      if (-not $j.pluginConfigs.($env:DS_ID)) { $j.pluginConfigs | Add-Member $env:DS_ID ([pscustomobject]@{ options = [pscustomobject]@{} }) }
      $j.pluginConfigs.($env:DS_ID).options | Add-Member -Force $env:DS_K $env:DS_V
      $j | ConvertTo-Json -Depth 50 | Set-Content -Encoding utf8 $f'
  elif command -v jq >/dev/null 2>&1; then
    local t; t=$(mktemp)
    jq --arg id "$id" --arg k "$k" --arg v "$v" '.pluginConfigs[$id].options[$k]=$v' "$f" > "$t" && mv "$t" "$f"
  else
    echo "install: need node, PowerShell or jq to edit $f" >&2; return 1
  fi
}

copy_skills() { # copy_skills DEST_DIR
  mkdir -p "$1"
  for s in "$INT"/skills/*/; do
    n=$(basename "$s"); rm -rf "${1:?}/$n"; cp -R "$s" "$1/$n"
  done
  echo "  skills -> $1"
}

install_claude() {
  local claude; claude=$(command -v claude || true)
  [ -z "$claude" ] && [ -x "$HOME/.local/bin/claude.exe" ] && claude="$HOME/.local/bin/claude.exe"
  [ -z "$claude" ] && [ -x "$HOME/.local/bin/claude" ] && claude="$HOME/.local/bin/claude"
  [ -n "$claude" ] || { echo "install: claude CLI not found" >&2; return 1; }
  for d in ${DITTOSPACE_CLAUDE_DIRS:-default}; do
    echo "Claude Code ($d):"
    ( if [ "$d" = default ]; then unset CLAUDE_CONFIG_DIR; cfg="$HOME/.claude"; else d=${d/#\~/$HOME}; export CLAUDE_CONFIG_DIR="$d"; cfg="$d"; fi
      mkdir -p "$cfg"
      "$claude" plugin marketplace add "$ROOT" >/dev/null 2>&1 || "$claude" plugin marketplace update dittospace >/dev/null
      json_set "$cfg/settings.json" "dittospace@dittospace" server_url "$url"
      "$claude" plugin install dittospace@dittospace
      # The plugin now provides the dittospace server; drop a plain user-scope entry of the same name.
      "$claude" mcp remove --scope user dittospace >/dev/null 2>&1 && echo "  removed the old plain user-scope dittospace MCP entry" || true
    )
  done
}

install_codex() {
  echo "Codex:"
  copy_skills "$HOME/.agents/skills"
  local f="$HOME/.codex/AGENTS.md" t; mkdir -p "$HOME/.codex"; touch "$f"; t=$(mktemp)
  sed '/<!-- dittospace:begin/,/<!-- dittospace:end -->/d' "$f" > "$t"
  { cat "$t"; [ -s "$t" ] && echo; cat "$INT/codex/AGENTS.snippet.md"; } > "$f"; rm -f "$t"
  echo "  AGENTS.md block -> $f"
  if grep -q '^\[mcp_servers\.dittospace\]' "$HOME/.codex/config.toml" 2>/dev/null; then
    echo "  MCP: [mcp_servers.dittospace] present in ~/.codex/config.toml"
  else
    echo "  MCP: not set yet; pair 'Connect this PC' in the companion (it writes config.toml and holds the token)"
  fi
}

install_antigravity() {
  echo "Antigravity:"
  local g="$HOME/.gemini/config"; mkdir -p "$g/rules"
  copy_skills "$g/skills"
  cp "$INT/antigravity/rules/dittospace.md" "$g/rules/dittospace.md"; echo "  rule -> $g/rules/dittospace.md"
  local m="$g/mcp_config.json"
  if grep -q '"dittospace"' "$m" 2>/dev/null; then
    echo "  MCP: dittospace present in $m"
  else
    echo "  MCP: dittospace missing from $m; the companion adds it (serverUrl only, OAuth)"
  fi
}

for t in "${targets[@]}"; do
  case "$t" in
    claude) install_claude;; codex) install_codex;; antigravity) install_antigravity;;
    *) echo "install: unknown target $t (claude, codex, antigravity)" >&2; exit 1;;
  esac
done
echo "Done. Restart open sessions so they load the skills."
