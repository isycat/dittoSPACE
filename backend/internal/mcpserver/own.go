package mcpserver

import (
	"context"
	"fmt"
	"regexp"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// The "own" prompt makes the calling thread the coordinator of a project in
// one command (owner 2026-12-15: "/dittospace own dittocad"). Clients that
// show MCP prompts list it as a slash command; it returns the instructions
// the model then follows with whoami, project_list and register.

var idUnsafe = regexp.MustCompile(`[^a-z0-9-]+`)

// DefaultCoordinatorID is <project>-<runtime>, lower case, safe characters.
// A "-local" runtime suffix is dropped (codex-local gives dittocad-codex).
func DefaultCoordinatorID(project, runtime string) string {
	runtime = strings.TrimSuffix(runtime, "-local")
	id := strings.Trim(idUnsafe.ReplaceAllString(strings.ToLower(project+"-"+runtime), "-"), "-")
	return id
}

// addressHint tells the model what to pass as where and address.
func addressHint(kind string) string {
	switch kind {
	case "codex-local":
		return `where "local", address {kind: "codex_thread", id: <this thread's id>}`
	case "antigravity":
		return `where "local", address {kind: "antigravity_conversation", id: <value of ANTIGRAVITY_CONVERSATION_ID>}`
	case "claude":
		return `address {kind: "claude_session", id: <your own session id>}; where "cloud" in a claude.ai or cloud session, "local" in Claude Code on a PC`
	}
	return `where and address as the dittospace-coordinator skill says for your app`
}

func (t *tools) ownPrompt(_ context.Context, req *mcp.GetPromptRequest) (*mcp.GetPromptResult, error) {
	project := ""
	if req != nil && req.Params != nil {
		project = strings.TrimSpace(req.Params.Arguments["project"])
	}
	if project == "" {
		return nil, fmt.Errorf("say which project, e.g. own dittocad")
	}
	var id authz.Identity
	if req != nil && req.Extra != nil {
		id, _ = authz.IdentityFrom(req.Extra.TokenInfo)
	}
	var rt config.Runtime
	if t.d != nil && t.d.Config != nil && id.Runtime != "" {
		rt, _ = t.d.Config.Runtime(id.Runtime)
	}
	text := fmt.Sprintf(`Make this thread the dittoSPACE coordinator for project %q.

Call the dittospace register tool once with project %q, no coordinator id (the server picks it), and %s.

Then reply in one line: the coordinator id and project that register returned, or its exact error. Only register. Do not call inbox_read or any other tool, start work, read items or chat, or wait and poll. Later, act only when a dittoSPACE wake message arrives.`, project, project, addressHint(rt.Kind))
	return &mcp.GetPromptResult{
		Description: "Make this thread the coordinator for " + project,
		Messages:    []*mcp.PromptMessage{{Role: "user", Content: &mcp.TextContent{Text: text}}},
	}, nil
}

func addOwnPrompt(s *mcp.Server, t *tools) {
	s.AddPrompt(&mcp.Prompt{
		Name:        "own",
		Title:       "Own a project",
		Description: "Make this thread the dittoSPACE coordinator for a project, e.g. own dittocad.",
		Arguments:   []*mcp.PromptArgument{{Name: "project", Description: "Project id or name, e.g. dittocad", Required: true}},
	}, t.ownPrompt)
}

// defaultAgent fills in.Agent when register is called without one: this
// runtime's coordinator of the project if it has one, else a free id
// <project>-<runtime>[-n] that selfRegister then creates.
func (t *tools) defaultAgent(req *mcp.CallToolRequest, in *registerIn) *mcp.CallToolResult {
	id, ok := identity(req)
	if !ok {
		return toolErr("forbidden", "no identity")
	}
	if in.Project == "" {
		return toolErr("invalid", "give project (or your coordinator id)")
	}
	for _, a := range t.d.Config.AgentsOn(id.Runtime) {
		if a.Project == in.Project {
			in.Agent = a.ID
			return nil
		}
	}
	base := DefaultCoordinatorID(in.Project, id.Runtime)
	if len(base) > 37 {
		base = strings.Trim(base[:37], "-")
	}
	in.Agent = base
	for n := 2; ; n++ {
		if _, taken := t.d.Config.Agent(in.Agent); !taken && !t.memberID(in.Agent) {
			return nil
		}
		in.Agent = fmt.Sprintf("%s-%d", base, n)
	}
}

func (t *tools) memberID(id string) bool {
	for _, m := range t.d.Config.Members {
		if m.ID == id {
			return true
		}
	}
	return false
}
