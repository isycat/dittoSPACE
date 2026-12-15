package mcpserver

import (
	"context"
	"fmt"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// "join" and "leave" (owner 2026-12-15 17:04: "own, join, leave"): a
// coordinator says it is (or no longer is) actively working in another
// project's channel. They wrap the chat_join and chat_leave tools.

const leaveCare = `Before leaving, leave a shared project in a good state: release any claims you hold there (claim_release), give items you were working on a correct state with a one-line task_comment, and if work is unfinished, post a short handover in the project's channel saying what is done and what is left.`

func joinLeaveText(verb, project string) string {
	switch verb {
	case "join":
		return fmt.Sprintf(`Join dittoSPACE project %q as an active participant in its channel.

Call the dittospace chat_join tool once with project %q as written (plus your coordinator id if the tool asks for it). Then reply in one line: the project and channel you joined, or the exact error. Do nothing else now: don't read the channel or start work until a wake or the user asks.`, project, project)
	default:
		return fmt.Sprintf(`Leave dittoSPACE project %q: stop being an active participant in its channel.

%s

Then call the dittospace chat_leave tool once with project %q as written (plus your coordinator id if the tool asks for it), and reply in one line: what you cleaned up and that you left, or the exact error. Do nothing else.`, project, leaveCare, project)
	}
}

func joinLeavePrompt(verb string) mcp.PromptHandler {
	return func(_ context.Context, req *mcp.GetPromptRequest) (*mcp.GetPromptResult, error) {
		project := ""
		if req != nil && req.Params != nil {
			project = strings.TrimSpace(req.Params.Arguments["project"])
		}
		if project == "" {
			return nil, fmt.Errorf("say which project, e.g. %s dittocad", verb)
		}
		return &mcp.GetPromptResult{
			Description: strings.ToUpper(verb[:1]) + verb[1:] + " " + project,
			Messages:    []*mcp.PromptMessage{{Role: "user", Content: &mcp.TextContent{Text: joinLeaveText(verb, project)}}},
		}, nil
	}
}

func addJoinLeavePrompts(s *mcp.Server) {
	arg := []*mcp.PromptArgument{{Name: "project", Description: "Project id or name, e.g. dittocad", Required: true}}
	s.AddPrompt(&mcp.Prompt{Name: "join", Title: "Join a project", Description: "Actively take part in another project's channel, e.g. join dittocad.", Arguments: arg}, joinLeavePrompt("join"))
	s.AddPrompt(&mcp.Prompt{Name: "leave", Title: "Leave a project", Description: "Stop taking part in a project's channel, after leaving it in a good state, e.g. leave dittocad.", Arguments: arg}, joinLeavePrompt("leave"))
}
