package mcpserver

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/modelcontextprotocol/go-sdk/auth"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func reqAs(rt string) *mcp.CallToolRequest {
	return &mcp.CallToolRequest{
		Extra: &mcp.RequestExtra{
			TokenInfo: &auth.TokenInfo{Extra: map[string]any{"identity": authz.Identity{Runtime: rt}}},
		},
	}
}

func TestDeregisterTool(t *testing.T) {
	ctx := context.Background()
	cfg := &config.Config{
		Runtimes: []config.Runtime{
			{ID: "claude-1", Kind: "claude"},
			{ID: "codex-local", Kind: "codex-local"},
		},
		Agents: []config.Agent{
			{ID: "alpha-claude-1", Project: "alpha", Runtime: "claude-1", Route: wake.RouteClaude, Enabled: true},
			{ID: "alpha-codex", Project: "alpha", Runtime: "codex-local", Route: "codex-app-server", Address: "thread-1", Enabled: false},
		},
	}
	st, _ := store.New("")
	sec := &wake.MemSecrets{}
	_ = sec.Put(ctx, "coordinator:alpha-claude-1", "tok-secret")
	now := time.Now()
	_ = st.Update(func(s *store.State) error {
		s.Agents["alpha-claude-1"] = &store.AgentState{Status: "paused", Session: "chan_1", PauseReason: "budget"}
		s.Agents["alpha-codex"] = &store.AgentState{Status: "idle", Session: "thread-1"}
		s.WakeTasks["alpha-claude-1"] = &store.WakeTask{FireURL: "https://claude.ai/r", TokenEnc: "sm:coordinator:alpha-claude-1"}
		s.Inbox["alpha-claude-1"] = map[string]*store.InboxEntry{"e1": {EventID: "e1", State: "pending"}}
		s.Deliveries["w1"] = &store.Delivery{WakeID: "w1", Agent: "alpha-claude-1", Route: wake.RouteClaude, State: "sent"}
		s.Deliveries["w2"] = &store.Delivery{WakeID: "w2", Agent: "alpha-codex", Route: "codex-app-server", State: "pending"}
		s.Seen["coordinator:alpha-claude-1"] = now
		s.Claims["alpha/A-1"] = &store.ItemClaim{By: "alpha-claude-1", Until: now.Add(time.Hour)}
		s.Claims["alpha/A-2"] = &store.ItemClaim{By: "alpha-codex", Until: now.Add(time.Hour)}
		s.Joined[store.JoinKey("alpha-claude-1", "beta")] = true
		s.Events["e1"] = &store.Event{ID: "e1", Targets: []string{"alpha-claude-1", "alpha-codex"}}
		return nil
	})
	wd := &wake.Dispatcher{Store: st, Config: cfg, Secrets: sec}
	tl := &tools{&Deps{
		Config:          cfg,
		Store:           st,
		Wake:            wd,
		SaveCoordinator: func(context.Context, config.Agent) error { return nil },
		ResolveProject:  func(_ context.Context, name string) (string, bool) { return name, name == "alpha" },
	}}

	// Cross-runtime deregister is forbidden.
	res, _, err := tl.deregister(ctx, reqAs("codex-local"), deregisterIn{Agent: "alpha-claude-1"})
	if err != nil || res == nil || !res.IsError || !strings.Contains(res.Content[0].(*mcp.TextContent).Text, "forbidden_runtime") {
		t.Fatalf("cross-runtime should fail: %v %+v", err, res)
	}

	// Missing both coordinator and address_id is invalid.
	res, _, _ = tl.deregister(ctx, reqAs("claude-1"), deregisterIn{})
	if res == nil || !res.IsError || !strings.Contains(res.Content[0].(*mcp.TextContent).Text, "invalid") {
		t.Fatalf("missing id should fail: %+v", res)
	}

	// Paused Claude coordinator deregisters itself cleanly.
	res, raw, err := tl.deregister(ctx, reqAs("claude-1"), deregisterIn{Agent: "alpha-claude-1"})
	if err != nil || res != nil {
		t.Fatalf("deregister claude: %v %+v", err, res)
	}
	out := raw.(map[string]any)
	if out["deregistered"] != true || out["coordinator"] != "alpha-claude-1" {
		t.Fatalf("unexpected out: %+v", out)
	}
	if _, hasHint := out["cleanup_hint"]; !hasHint {
		t.Fatalf("claude deregister should include cleanup_hint: %+v", out)
	}
	if claims := out["released_claims"].([]string); len(claims) != 1 || claims[0] != "alpha/A-1" {
		t.Fatalf("released_claims: %v", claims)
	}
	if chans := out["left_channels"].([]string); len(chans) != 1 || chans[0] != "beta" {
		t.Fatalf("left_channels: %v", chans)
	}
	if _, ok := cfg.Agent("alpha-claude-1"); ok {
		t.Fatal("agent still in config")
	}
	if _, err := sec.Get(ctx, "coordinator:alpha-claude-1"); err == nil {
		t.Fatal("wake task secret was not deleted")
	}
	st.View(func(s *store.State) {
		if s.Agents["alpha-claude-1"] != nil || s.Inbox["alpha-claude-1"] != nil || s.WakeTasks["alpha-claude-1"] != nil || s.Deliveries["w1"] != nil {
			t.Fatalf("live state not cleaned: %+v", s)
		}
		if _, ok := s.Claims["alpha/A-1"]; ok {
			t.Fatal("claim alpha/A-1 not released")
		}
		if _, ok := s.Claims["alpha/A-2"]; !ok {
			t.Fatal("unrelated claim alpha/A-2 was dropped")
		}
		if s.Joined[store.JoinKey("alpha-claude-1", "beta")] {
			t.Fatal("joined entry not cleared")
		}
		if len(s.Events["e1"].Targets) != 1 || s.Events["e1"].Targets[0] != "alpha-codex" {
			t.Fatalf("event targets not scrubbed: %v", s.Events["e1"].Targets)
		}
	})

	// Deregistering again returns not_found and MUST NOT auto-register it back!
	res, _, _ = tl.deregister(ctx, reqAs("claude-1"), deregisterIn{Agent: "alpha-claude-1"})
	if res == nil || !res.IsError || !strings.Contains(res.Content[0].(*mcp.TextContent).Text, "not_found") {
		t.Fatalf("second deregister should be not_found: %+v", res)
	}
	if _, ok := cfg.Agent("alpha-claude-1"); ok {
		t.Fatal("deregister accidentally auto-registered the coordinator")
	}

	// Disabled Codex coordinator deregisters by address_id without naming coordinator.
	res, raw, err = tl.deregister(ctx, reqAs("codex-local"), deregisterIn{AddressID: "thread-1"})
	if err != nil || res != nil {
		t.Fatalf("deregister by address_id: %v %+v", err, res)
	}
	if raw.(map[string]any)["coordinator"] != "alpha-codex" {
		t.Fatalf("wrong coordinator: %+v", raw)
	}
	if len(cfg.AgentsOn("codex-local")) != 0 {
		t.Fatalf("codex-local still has agents: %+v", cfg.AgentsOn("codex-local"))
	}

	// Re-registering after deregister cleanly reuses the freed id.
	regIn := registerIn{Project: "alpha", Where: "local"}
	regIn.Address.Kind = "codex_thread"
	regIn.Address.ID = "thread-2"
	res, raw, err = tl.register(ctx, reqAs("codex-local"), regIn)
	if err != nil || res != nil {
		t.Fatalf("re-register after deregister: %v %+v", err, res)
	}
	if got := raw.(map[string]any)["coordinator"].(map[string]any)["id"]; got != "alpha-codex" {
		t.Fatalf("expected freed id alpha-codex, got %v", got)
	}
}

func TestDeregisterPrompt(t *testing.T) {
	s := mcp.NewServer(&mcp.Implementation{Name: "t"}, nil)
	addDeregisterPrompt(s)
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
	if err != nil || len(lp.Prompts) != 1 || lp.Prompts[0].Name != "deregister" || lp.Prompts[0].Arguments[0].Required {
		t.Fatalf("list prompts: %v %+v", err, lp)
	}
	r, err := cs.GetPrompt(ctx, &mcp.GetPromptParams{Name: "deregister"})
	if err != nil {
		t.Fatal(err)
	}
	txt := r.Messages[0].Content.(*mcp.TextContent).Text
	for _, want := range []string{"deregister", "handover", "Do NOT call any other dittoSPACE tools"} {
		if !strings.Contains(txt, want) {
			t.Fatalf("missing %q in %s", want, txt)
		}
	}
}

// Disabling listChanged stops MCP 2026-07-28 clients (Claude) from holding
// long-lived POST subscriptions/listen streams open until Cloud Run's 60s timeout.
func TestNoListChangedOrHangingListen(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	s := NewServer(&Deps{Version: "test", Config: &config.Config{}, RawJSON: true})
	ct, st := mcp.NewInMemoryTransports()
	if _, err := s.Connect(ctx, st, nil); err != nil {
		t.Fatal(err)
	}
	cs, err := mcp.NewClient(&mcp.Implementation{Name: "c"}, nil).Connect(ctx, ct, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cs.Close()
	caps := cs.InitializeResult().Capabilities
	if caps.Tools == nil || caps.Tools.ListChanged {
		t.Fatalf("tools.listChanged must be false: %+v", caps.Tools)
	}
	if caps.Prompts == nil || caps.Prompts.ListChanged {
		t.Fatalf("prompts.listChanged must be false: %+v", caps.Prompts)
	}

	// Even if a client sends subscriptions/listen anyway, stateless HTTP returns promptly instead of blocking.
	h := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return s },
		&mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true, DisableLocalhostProtection: true})
	body := `{"jsonrpc":"2.0","id":1,"method":"subscriptions/listen","params":{"subscriptions":{"toolsListChanged":true,"promptsListChanged":true},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28"}}}`
	req := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(body)).WithContext(ctx)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json, text/event-stream")
	req.Header.Set("MCP-Protocol-Version", "2026-07-28")
	w := httptest.NewRecorder()
	start := time.Now()
	h.ServeHTTP(w, req)
	if d := time.Since(start); d > time.Second {
		t.Fatalf("subscriptions/listen hung for %v (status %d, body %s)", d, w.Code, w.Body.String())
	}
}
