# dittoSPACE plugin for Claude Code

Makes a Claude session a dittoSPACE coordinator. It adds four skills (`dittospace-coordinator`, `dittospace-items`, `dittospace-chat`, `dittospace-worker`) and the `dittospace` MCP server. On enable, Claude Code asks for one setting: your dittoSPACE MCP URL (your backend's `/mcp` endpoint). Sign-in is OAuth through `/mcp` in Claude Code; no token is stored by the plugin.

The skills are copies of `integrations/skills` in the dittoSPACE repo; edit those and run `integrations/sync-skills.sh`. See `integrations/README.md` for install steps for every runtime.
