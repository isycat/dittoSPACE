      "$claude" plugin install dittospace@dittospace >/dev/null 2>&1; "$claude" plugin update dittospace@dittospace >/dev/null 2>&1 || true
      # The plugin carries no MCP server (a bundled one breaks in cloud sessions,
      # which use the account's claude.ai connector). On a PC the server is a
      # user-scope entry with this account's own URL.
      "$claude" mcp remove --scope user dittospace >/dev/null 2>&1 || true
      "$claude" mcp add --scope user --transport http dittospace "$url/$rt" >/dev/null
      echo "  MCP: $url/$rt (sign in: claude mcp login dittospace, or /mcp)"#!/usr/bin/env bash
# Installs the dittoSPACE coordinator integrations on this machine.
#
#   integrations/install.sh [claude] [codex] [antigravity]     (default: all three)
#
# MCP base URL: $DITTOSPACE_MCP_URL, else `mcp_url:` in ~/.dittospace/deploy.yaml
# (see backend/deploy/deploy.example.yaml), ending in /mcp. Each install gets
# its own URL, <base>/<runtime id>, so the approve page has the runtime picked.
# Runtime ids come from the data repo's runtimes.yaml; set them here:
#   DITTOSPACE_CLAUDE_DIRS   "dir=runtime ..."; dir "default" = CLAUDE_CONFIG_DIR unset
#                            (default: "default=claude-1")
#   DITTOSPACE_CODEX_RUNTIME (default codex-local)
#   DITTOSPACE_AG_RUNTIME    (default antigravity)
#
# Writes no tokens anywhere. Everything signs in with OAuth; Codex is set to keep
# its MCP tokens in the OS keyring. Works in Git Bash on Windows, macOS, Linux. No Python.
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

# json_set FILE VALUE KEY...: sets FILE[KEY1][KEY2]... = VALUE (a string),
# creating objects on the way and keeping everything else. node, else PowerShell, else jq.
json_set() {
  local f=$1 v=$2; shift 2
  [ -s "$f" ] || echo '{}' > "$f"
  if command -v node >/dev/null 2>&1; then
    node -e 'const fs=require("fs");const [f,v,...ks]=process.argv.slice(1);let j;try{j=JSON.parse(fs.readFileSync(f,"utf8"))}catch(e){console.error("install: "+f+" is not valid JSON ("+e.message+"); fix it and run again");process.exit(1)};let o=j;for(const k of ks.slice(0,-1)){if(typeof o[k]!=="object"||o[k]===null)o[k]={};o=o[k]}o[ks[ks.length-1]]=v;fs.writeFileSync(f,JSON.stringify(j,null,2)+"\n")' "$f" "$v" "$@"
  elif command -v powershell.exe >/dev/null 2>&1; then
    local wf; wf=$(cygpath -w "$f" 2>/dev/null || echo "$f")
    DS_F="$wf" DS_V="$v" DS_K="$(IFS=$'\x1f'; echo "$*")" powershell.exe -NoProfile -Command '
      $f=$env:DS_F; try { $j = Get-Content -Raw $f | ConvertFrom-Json -ErrorAction Stop } catch { [Console]::Error.WriteLine("install: $f is not valid JSON; fix it and run again"); exit 1 }
      $ks = $env:DS_K -split [char]0x1f; $o = $j
      for ($i = 0; $i -lt $ks.Count - 1; $i++) { if (-not $o.($ks[$i])) { $o | Add-Member -Force $ks[$i] ([pscustomobject]@{}) }; $o = $o.($ks[$i]) }
      $o | Add-Member -Force $ks[-1] $env:DS_V
      $j | ConvertTo-Json -Depth 50 | Set-Content -Encoding utf8 $f'
  elif command -v jq >/dev/null 2>&1; then
    local t; t=$(mktemp)
    jq --arg v "$v" 'setpath($ARGS.positional; $v)' --args "$@" < "$f" > "$t" && mv "$t" "$f"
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
  for e in ${DITTOSPACE_CLAUDE_DIRS:-default=claude-1}; do
    local d=${e%%=*} rt=claude-1; [ "$e" != "$d" ] && rt=${e#*=}
    echo "Claude Code ($d, runtime $rt):"
    ( if [ "$d" = default ]; then unset CLAUDE_CONFIG_DIR; cfg="$HOME/.claude"; else d=${d/#\~/$HOME}; export CLAUDE_CONFIG_DIR="$d"; cfg="$d"; fi
      mkdir -p "$cfg"
      "$claude" plugin marketplace add "$ROOT" >/dev/null 2>&1 || "$claude" plugin marketplace update dittospace >/dev/null
      "$claude" plugin install dittospace@dittospace >/dev/null 2>&1; "$claude" plugin update dittospace@dittospace >/dev/null 2>&1 || true
      # The plugin carries no MCP server: a bundled one breaks in cloud sessions,
      # which use the account's claude.ai connector. On a PC the server is a
      # user-scope entry with this account's own URL.
      "$claude" mcp remove --scope user dittospace >/dev/null 2>&1 || true
      "$claude" mcp add --scope user --transport http dittospace "$url/$rt" >/dev/null
      echo "  MCP: $url/$rt (sign in: claude mcp login dittospace, or /mcp)"
    )
  done
}

install_codex() {
  local rt=${DITTOSPACE_CODEX_RUNTIME:-codex-local}
  echo "Codex (runtime $rt):"
  copy_skills "$HOME/.agents/skills"
  local f="$HOME/.codex/AGENTS.md" c="$HOME/.codex/config.toml" t; mkdir -p "$HOME/.codex"; touch "$f" "$c"; t=$(mktemp)
  sed '/<!-- dittospace:begin/,/<!-- dittospace:end -->/d' "$f" > "$t"
  { cat "$t"; [ -s "$t" ] && echo; cat "$INT/codex/AGENTS.snippet.md"; } > "$f"; rm -f "$t"
  echo "  AGENTS.md block -> $f"
  mkdir -p "$HOME/.codex/prompts"; cp "$INT/codex/prompts/dittospace-own.md" "$HOME/.codex/prompts/"; echo "  /prompts:dittospace-own -> $HOME/.codex/prompts/"
  # OAuth tokens go to the OS keyring, never a file (owner rule; spec §6.6).
  if ! grep -q '^mcp_oauth_credentials_store' "$c"; then
    t=$(mktemp); { echo 'mcp_oauth_credentials_store = "keyring"'; cat "$c"; } > "$t" && mv "$t" "$c"
  fi
  local codex=${DITTOSPACE_CODEX_BIN:-$(command -v codex || true)}
  if [ -n "$codex" ]; then
    "$codex" mcp remove dittospace >/dev/null 2>&1 || true
    "$codex" mcp add dittospace --url "$url/$rt"
    echo "  MCP: $url/$rt (sign in: codex mcp login dittospace)"
  else
    echo "  MCP: codex CLI not found (set DITTOSPACE_CODEX_BIN); then: codex mcp add dittospace --url $url/$rt"
  fi
}

install_antigravity() {
  local rt=${DITTOSPACE_AG_RUNTIME:-antigravity}
  echo "Antigravity (runtime $rt):"
  local g="$HOME/.gemini/config"; mkdir -p "$g/rules"
  copy_skills "$g/skills"
  cp "$INT/antigravity/rules/dittospace.md" "$g/rules/dittospace.md"; echo "  rule -> $g/rules/dittospace.md"
  json_set "$g/mcp_config.json" "$url/$rt" mcpServers dittospace serverUrl
  echo "  MCP: $url/$rt in $g/mcp_config.json (Antigravity asks to sign in after a restart)"
}

for t in "${targets[@]}"; do
  case "$t" in
    claude) install_claude;; codex) install_codex;; antigravity) install_antigravity;;
    *) echo "install: unknown target $t (claude, codex, antigravity)" >&2; exit 1;;
  esac
done
echo "Done. Restart open sessions so they load the skills."
