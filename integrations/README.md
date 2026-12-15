# dittoSPACE integrations

Installable packages that make Claude, Codex and Antigravity threads into dittoSPACE coordinators. They replace the long paste of `docs/onboarding-prompt.md`: after installing, the only thing to tell a new coordinator is

> You are dittoSPACE coordinator `<coordinator id>` for project `<project id>`. Register now.

Nothing deployment-specific is in this folder (spec §0). The MCP base URL comes from `mcp_url` in `~/.dittospace/deploy.yaml` or `$DITTOSPACE_MCP_URL`; each install uses `<base>/<runtime id>` (e.g. `/mcp/claude-1`), so the approve page opens with the runtime already chosen and needs one click. No tokens are written by anything here.

## What's in it

| Path | What |
|---|---|
| `skills/` | The canonical skills, in the Agent Skills format (`<name>/SKILL.md` with `name` and `description` front matter), shared by all three runtimes: `dittospace-coordinator` (register, wakes, inbox loop, trust, loop and cost limits), `dittospace-items`, `dittospace-chat` (chat, reactions, 👍 approvals, announcements), `dittospace-worker`, and `dittospace-own` (the `/dittospace-own <project>` command). |
| `claude/dittospace/` | Claude Code plugin: the skills (copies), `.mcp.json` with the `dittospace` HTTP server whose URL is the plugin's `server_url` user setting. Listed by the marketplace at the repo root, `.claude-plugin/marketplace.json`. |
| `codex/AGENTS.snippet.md` | Block added to `~/.codex/AGENTS.md` that points Codex at the skills on a wake. |
| `antigravity/rules/dittospace.md` | Always-on global rule that points Antigravity at the skills on the wake line. |
| `install.sh` | Installs any of `claude`, `codex`, `antigravity` (default all). Bash; works in Git Bash on Windows. |
| `sync-skills.sh` | Copies `skills/` into the Claude plugin. Run after editing a skill. |

## What installs where

| Runtime | Skills | Instructions | MCP server |
|---|---|---|---|
| Claude Code (local) | plugin `dittospace@dittospace` (marketplace = this checkout) | in the skills | from the plugin; URL saved as `pluginConfigs["dittospace@dittospace"].options.server_url` in `~/.claude/settings.json` (or `$CLAUDE_CONFIG_DIR/settings.json`). Any plain user-scope `dittospace` entry is removed so tools aren't listed twice. Sign in once with `/mcp`. |
| Claude cloud sessions and claude.ai | the same plugin when a repo's `.claude/settings.json` enables it (below) [I] | in the skills | the claude.ai custom connector (Settings → Connectors), one per Claude account. A repo can't set the plugin's URL (Claude Code ignores project `pluginConfigs`), so in the cloud the plugin's own server stays unconfigured. |
| Codex | `~/.agents/skills/<name>/` | `~/.codex/AGENTS.md` block | `codex mcp add dittospace --url <base>/codex-local`, signed in with `codex mcp login dittospace` (OAuth); `mcp_oauth_credentials_store = "keyring"` keeps the tokens in the OS keyring [I: keyring behaviour per Codex config docs, not re-read] |
| Antigravity | `~/.gemini/config/skills/<name>/` [I] | `~/.gemini/config/rules/dittospace.md`, `trigger: always_on` [I] | `mcpServers.dittospace.serverUrl` in `~/.gemini/config/mcp_config.json`; Antigravity signs in with OAuth |

### Cloud sessions (Claude)

To have the skills in cloud sessions on a repo, add to that repo's `.claude/settings.json`:

```json
{
  "extraKnownMarketplaces": { "dittospace": { "source": { "source": "github", "repo": "<owner>/dittoSPACE" } } },
  "enabledPlugins": { "dittospace@dittospace": true }
}
```

Unverified [I]: that a cloud session can fetch a private marketplace repo, and that a plugin whose required `server_url` is unset still loads its skills.

## Install

```sh
integrations/install.sh                       # all three
DITTOSPACE_CLAUDE_DIRS="default=claude-1 ~/.claude-alt=claude-2" integrations/install.sh claude
```

Then restart open sessions and sign in to each app: the steps, checks and re-sign-in for every app are in the main README, under "Connect your apps".

## Sources

- Claude Code plugins: manifest, `userConfig`, `${user_config.KEY}` in MCP config, standard layout: https://code.claude.com/docs/en/plugins-reference [V 2026-12-15]. Marketplaces (`.claude-plugin/marketplace.json`, relative `source`, `claude plugin marketplace add`): https://code.claude.com/docs/en/plugin-marketplaces [V]. `pluginConfigs` is user or managed scope only: https://code.claude.com/docs/en/settings-reference#pluginconfigs [V]. Both the plugin and the marketplace pass `claude plugin validate`.
- Codex skills: `SKILL.md` with `name` and `description`; user skills in `$HOME/.agents/skills`, repo skills in `.agents/skills`: https://developers.openai.com/codex/skills and https://developers.openai.com/codex/concepts/customization [from search results; the pages weren't reachable from the build container]. Codex also has plugins (`.codex-plugin/plugin.json`), whose layout third-party guides describe as still changing, so plain skills are used [I]. Global `~/.codex/AGENTS.md` [I].
- Antigravity: rules in `~/.gemini/config/rules/*.md` with a `trigger` (`always_on`, `model_decision`, `glob`, `manual`), global skills in `~/.gemini/config/skills/` (older docs: `~/.gemini/antigravity/skills/`); workflows are being retired in favour of skills: https://antigravity.google/docs/rules-workflows [from search results, not fetched; paths differ between doc versions, I]. MCP in `mcp_config.json` with `serverUrl` and built-in OAuth: https://antigravity.google/docs/mcp.md [V by the companion thread].
