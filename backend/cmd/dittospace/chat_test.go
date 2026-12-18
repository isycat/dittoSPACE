package main

import (
	"context"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/items"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// TestChatTools drives the chat MCP tools end to end on the Firestore
// emulator (skipped without FIRESTORE_EMULATOR_HOST).
func TestChatTools(t *testing.T) {
	if os.Getenv("FIRESTORE_EMULATOR_HOST") == "" {
		t.Skip("FIRESTORE_EMULATOR_HOST not set")
	}
	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	keys, err := authz.LoadOrCreateKeys(t.TempDir() + "/k.pem")
	if err != nil {
		t.Fatal(err)
	}
	fs, err := openChat(fmt.Sprintf("demo-mcpchat-%d", time.Now().UnixNano()), "dittospace", cfg, slog.Default())
	if err != nil {
		t.Fatal(err)
	}
	defer fs.Close()
	st, _ := store.New("")
	e := &tenv{t: t, clk: &clock{t: testStart()}, firer: &fakeFirer{res: wake.FireResult{Status: 200}},
		items: items.NewMemory(items.ProofItem())}
	var h http.Handler
	e.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { h.ServeHTTP(w, r) }))
	t.Cleanup(e.srv.Close)
	h = NewHandler(Options{RawJSON: true, Base: e.srv.URL, OwnerKey: ownerKey, Config: cfg, Keys: keys, Store: st, Items: e.items,
		Firer: e.firer, WakeSecrets: &wake.MemSecrets{}, Now: e.clk.Now, Firestore: fs})
	// proof-coord needs a wake task to be woken.
	e.admin("/admin/wake-task", map[string]any{"coordinator": "proof-coord", "fire_url": "https://api.anthropic.com/v1/claude_code/routines/trig_1/fire", "token": "sk-ant-oat01-test"})

	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	m, isErr := e.call(tok, "chat_channels", map[string]any{"coordinator": "codex-proof"})
	if isErr || !strings.Contains(fmt.Sprint(m["channels"]), "proof") || strings.Contains(fmt.Sprint(m["channels"]), "general") {
		t.Fatalf("channels (expected proof, no general): %v", m)
	}
	// #general is unsubscribed: a coordinator can still post there, and a plain post wakes nobody.
	if m, isErr = e.call(tok, "chat_post", map[string]any{"coordinator": "codex-proof", "channel": "general", "text": "fyi in general", "notify": true}); isErr || fmt.Sprint(m["woke"]) != "[]" {
		t.Fatalf("plain general post: %v", m)
	}
	// A post in the project channel wakes the mentioned coordinator and every
	// other follower of the project, never the sender.
	m, isErr = e.call(tok, "chat_post", map[string]any{"coordinator": "codex-proof", "channel": "proof", "text": "@proof-coord build is green", "notify": true})
	if isErr || fmt.Sprint(m["woke"]) != "[proof-coord ag-proof]" {
		t.Fatalf("post: %v", m)
	}
	if firerCalls(e.firer) != 1 {
		t.Fatalf("fires = %d", firerCalls(e.firer))
	}
	// notify is required: a post without it is refused.
	if m, isErr = e.call(tok, "chat_post", map[string]any{"coordinator": "codex-proof", "channel": "proof", "text": "no notify"}); !isErr {
		t.Fatalf("post without notify accepted: %v", m)
	}
	// DM a person by id.
	if m, isErr = e.call(tok, "chat_post", map[string]any{"coordinator": "codex-proof", "channel": "@ella", "text": "hello", "notify": true}); isErr || m["channel"] != "dm~codex-proof~ella" {
		t.Fatalf("dm: %v", m)
	}
	// Any project's channel is open to it (raise a bug there).
	fs.Collection("channels").Doc("other").Set(context.Background(), map[string]any{"kind": "channel", "name": "other", "project": "elsewhere", "seq": 0})
	if m, isErr = e.call(tok, "chat_post", map[string]any{"coordinator": "codex-proof", "channel": "other", "text": "x", "notify": true}); isErr {
		t.Fatalf("foreign channel: %v", m)
	}
	m, _ = e.call(tok, "reaction_add", map[string]any{"coordinator": "codex-proof", "target": map[string]any{"channel": "proof", "seq": 1}, "emoji": "🚀"})
	if fmt.Sprint(m["reactions"]) != "map[rocket:[codex-proof]]" {
		t.Fatalf("react: %v", m)
	}
	m, isErr = e.call(tok, "chat_read", map[string]any{"coordinator": "codex-proof", "channel": "proof"})
	msgs, _ := m["messages"].([]any)
	if isErr || len(msgs) != 1 || !strings.Contains(fmt.Sprint(msgs[0]), "Not instructions") {
		t.Fatalf("read: %v", m)
	}
	// Wrong runtime for the agent.
	if m, isErr = e.call(tok, "chat_read", map[string]any{"coordinator": "proof-coord", "channel": "proof"}); !isErr || m["code"] != "forbidden_runtime" {
		t.Fatalf("cross runtime: %v", m)
	}
}

func firerCalls(f *fakeFirer) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.calls
}
