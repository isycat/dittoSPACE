package mcpserver

import (
	"context"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/modelcontextprotocol/go-sdk/auth"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestOwnPrompt(t *testing.T) {
	if got := DefaultCoordinatorID("exampleCAD", "codex-local"); got != "examplecad-codex" {
		t.Fatalf("codex: %s", got)
	}
	if got := DefaultCoordinatorID("exampleCAD", "claude-2"); got != "examplecad-claude-2" {
		t.Fatal(got)
	}
	tl := &tools{&Deps{Config: &config.Config{Runtimes: []config.Runtime{{ID: "claude-2", Kind: "claude"}}}}}
	req := &mcp.GetPromptRequest{
		Params: &mcp.GetPromptParams{Name: "own", Arguments: map[string]string{"project": "exampleCAD"}},
		Extra:  &mcp.RequestExtra{TokenInfo: &auth.TokenInfo{Extra: map[string]any{"identity": authz.Identity{Runtime: "claude-2"}}}},
	}
	res, err := tl.ownPrompt(context.Background(), req)
	if err != nil {
		t.Fatal(err)
	}
	txt := res.Messages[0].Content.(*mcp.TextContent).Text
	for _, want := range []string{`project "exampleCAD"`, "register", "claude_project", "no coordinator id"} {
		if !strings.Contains(txt, want) {
			t.Fatalf("missing %q in %s", want, txt)
		}
	}
	req.Params.Arguments = map[string]string{}
	if _, err := tl.ownPrompt(context.Background(), req); err == nil {
		t.Fatal("empty project accepted")
	}
}

// The prompt is listed, so clients show it as a slash command.
func TestOwnPromptListed(t *testing.T) {
	s := mcp.NewServer(&mcp.Implementation{Name: "t"}, nil)
	addOwnPrompt(s, &tools{&Deps{Config: &config.Config{}}})
	ct, st := mcp.NewInMemoryTransports()
	ctx := context.Background()
	if _, err := s.Connect(ctx, st, nil); err != nil {
		t.Fatal(err)
	}
	cs, err := mcp.NewClient(&mcp.Implementation{Name: "c"}, nil).Connect(ctx, ct, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cs.Close()
	lp, err := cs.ListPrompts(ctx, nil)
	if err != nil || len(lp.Prompts) != 1 || lp.Prompts[0].Name != "own" || !lp.Prompts[0].Arguments[0].Required {
		t.Fatalf("%v %+v", err, lp)
	}
}

func TestDefaultAgentClaudeOnePerProject(t *testing.T) {
	cfg := &config.Config{Runtimes: []config.Runtime{{ID: "claude-2", Kind: "claude"}},
		Agents: []config.Agent{{ID: "examplecad-claude-2", Project: "examplecad", Runtime: "claude-2", Address: "session-a", Enabled: true}}}
	tl := &tools{&Deps{Config: cfg}}
	req := &mcp.CallToolRequest{Extra: &mcp.RequestExtra{TokenInfo: &auth.TokenInfo{Extra: map[string]any{"identity": authz.Identity{Runtime: "claude-2"}}}}}
	in := registerIn{Project: "examplecad"}
	in.Address.ID = "session-a"
	if e := tl.defaultAgent(req, &in); e != nil || in.Agent != "examplecad-claude-2" {
		t.Fatalf("same session rebinds: %v %s", e, in.Agent)
	}
	in = registerIn{Project: "examplecad"}
	in.Address.ID = "session-b"
	e := tl.defaultAgent(req, &in)
	if e == nil || !strings.Contains(e.Content[0].(*mcp.TextContent).Text, "examplecad-claude-2") {
		t.Fatalf("second session should be refused naming the coordinator: %v", e)
	}
	in.Move = true
	if e := tl.defaultAgent(req, &in); e != nil || in.Agent != "examplecad-claude-2" {
		t.Fatalf("move: %v %s", e, in.Agent)
	}
}

func TestJoinLeavePrompts(t *testing.T) {
	s := mcp.NewServer(&mcp.Implementation{Name: "t"}, nil)
	addJoinLeavePrompts(s)
	ct, st := mcp.NewInMemoryTransports()
	ctx := context.Background()
	if _, err := s.Connect(ctx, st, nil); err != nil {
		t.Fatal(err)
	}
	cs, err := mcp.NewClient(&mcp.Implementation{Name: "c"}, nil).Connect(ctx, ct, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cs.Close()
	for verb, want := range map[string]string{"join": "chat_join", "leave": "claim_release"} {
		r, err := cs.GetPrompt(ctx, &mcp.GetPromptParams{Name: verb, Arguments: map[string]string{"project": "exampleCAD"}})
		if err != nil {
			t.Fatal(err)
		}
		txt := r.Messages[0].Content.(*mcp.TextContent).Text
		if !strings.Contains(txt, want) || !strings.Contains(txt, `"exampleCAD"`) {
			t.Fatalf("%s: %s", verb, txt)
		}
	}
}
