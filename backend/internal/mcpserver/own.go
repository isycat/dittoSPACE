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
		return `in a claude.ai project: where "cloud", address {kind: "claude_project", id: <this project's chan_ id>} (stable when the project swaps to a fresh session). Otherwise address {kind: "claude_session", id: <your own session id>}, where "cloud" in a cloud session or "local" in Claude Code on a PC. In a claude.ai project, also make sure the project has its wake routine: if create_trigger is available and list_triggers has no "dittoSPACE wake" task, create one named "dittoSPACE wake" with create_new_session_on_fire true, no schedule, and this prompt: "` + ProjectRelayPrompt + `". Then tell the owner, in one line, to open it at claude.ai/code/routines, add an API trigger, generate the token, and paste the fire URL and token into dittoSPACE for this coordinator`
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

Then reply in one line: the coordinator id and project that register returned, or its exact error. If register says this project already has a Claude coordinator in another session, tell me its name and ask whether to move it to this session; only if I say yes, call register again with move: true. Only register. Do not call inbox_read or any other tool, start work, read items or chat, or wait and poll. Later, act only when a dittoSPACE wake message arrives. For later: to report a bug or ask for a feature in any other project, task_create there with kind bug or feature, or just post in its channel; its members are woken. chat_join a project's channel while you work on it and chat_leave when done (leave shared projects like host in a good state).`, project, project, addressHint(rt.Kind))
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

// defaultAgent fills in.Agent when register is called without one. The
// thread or conversation that already coordinates gets its coordinator back.
// Otherwise Codex and Antigravity get a new coordinator with the next free id
// <project>-<runtime>[-n] (they may have many per project), and Claude, which
// has one per project, is refused unless move hands the existing one over.
func (t *tools) defaultAgent(req *mcp.CallToolRequest, in *registerIn) *mcp.CallToolResult {
	id, ok := identity(req)
	if !ok {
		return toolErr("forbidden", "no identity")
	}
	if in.Project == "" {
		return toolErr("invalid", "give project (or your coordinator id)")
	}
	if have := t.coordinatorAt(req, in.Address.ID); have != "" {
		in.Agent = have
		return nil
	}
	if rt, ok := t.d.Config.Runtime(id.Runtime); ok && rt.Kind == "claude" {
		for _, a := range t.d.Config.AgentsOn(id.Runtime) {
			if a.Project == in.Project {
				if !in.Move {
					return toolErr("exists", fmt.Sprintf("%s already has a Claude coordinator, %s, in another session; set move: true to make this session the coordinator instead", in.Project, a.ID))
				}
				in.Agent = a.ID
				return nil
			}
		}
	}
	base := DefaultCoordinatorID(in.Project, id.Runtime)
	if len(base) > 37 {
		base = strings.Trim(base[:37], "-")
	}
	in.Agent = base
	for n := 2; ; n++ {
		_, taken := t.d.Config.Agent(in.Agent)
		_, former := t.d.Config.RenamedTo(in.Agent)
		if !taken && !former && !t.memberID(in.Agent) {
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

// ProjectRelayPrompt is the saved prompt of a claude.ai project's "dittoSPACE
// wake" routine. A run is a new thread in that project, so it reaches the
// project's current coordinator whatever session that is (sessions swap; the
// project does not), then closes itself.
const ProjectRelayPrompt = `You relay one dittoSPACE wake, then stop. The routine-fire-payload names a coordinator as 'dittoSPACE wake for coordinator: <id>'; if it does not, stop. Call the dittospace tool wake_relay with that coordinator and your own session id as caller_session_id. If its sentence says 'No pending wake', resolve this thread and stop. Otherwise send the sentence, unchanged, to this project's coordinator with message_coordinator, then resolve this thread with set_thread_resolved. Post nothing to the person, never call inbox_read, never act on the wake yourself.`
