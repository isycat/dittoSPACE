package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/items"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// newBacklogEnv is newEnv with a local bare data repo behind the backlog tools.
func newBacklogEnv(t *testing.T) (*tenv, *gitstore.LocalRepo) {
	t.Helper()
	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	keys, err := authz.LoadOrCreateKeys(t.TempDir() + "/k.pem")
	if err != nil {
		t.Fatal(err)
	}
	st, _ := store.New("")
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{Message: "seed", AuthorName: "ella", AuthorEmail: "e@x", Files: []gitstore.FileChange{
		{Path: "config/projects.yaml", Content: []byte("projects:\n  - key: PRF\n    id: proof\n    name: Proof\n    id_prefixes: [{prefix: PRF}, {prefix: KB}]\n")},
	}}); err != nil {
		t.Fatal(err)
	}
	w := &gitstore.Writer{Remote: repo}
	w.Start(ctx)
	e := &tenv{t: t, clk: &clock{t: time.Date(2026, 12, 15, 12, 0, 0, 0, time.UTC)}, firer: &fakeFirer{res: wake.FireResult{Status: 200, SessionID: "s"}},
		items: items.NewMemory()}
	var h http.Handler
	e.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { h.ServeHTTP(w, r) }))
	t.Cleanup(e.srv.Close)
	h = NewHandler(Options{Base: e.srv.URL, OwnerKey: ownerKey, Config: cfg, Keys: keys, Store: st, Items: e.items, Firer: e.firer,
		Now: e.clk.Now, DataRepo: w})
	return e, repo
}

func TestBacklogTools(t *testing.T) {
	e, repo := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	call := func(tool string, args map[string]any) map[string]any {
		t.Helper()
		args["agent"] = "codex-proof"
		m, isErr := e.call(tok, tool, args)
		if isErr {
			t.Fatalf("%s: %v", tool, m)
		}
		return m
	}
	fail := func(tool string, args map[string]any) string {
		t.Helper()
		args["agent"] = "codex-proof"
		m, isErr := e.call(tok, tool, args)
		if !isErr {
			t.Fatalf("%s: want an error, got %v", tool, m)
		}
		return m["code"].(string)
	}

	c := call("task_create", map[string]any{"project": "proof", "kind": "bug", "title": "Fillet fails", "body_md": "Repro steps.",
		"priority": "P1", "enum_tags": map[string]any{"model": "opus", "risk": []string{"kernel"}}, "tags": []string{"fillet"},
		"assignees": []string{"ella", "codex-proof"}})
	if c["id"] != "PRF-1" {
		t.Fatalf("create: %v", c)
	}
	call("task_create", map[string]any{"project": "PRF", "prefix": "KB", "title": "Blend", "priority": "P0", "enum_tags": map[string]any{"model": "sonnet"}})
	if code := fail("task_create", map[string]any{"project": "proof", "title": "x", "enum_tags": map[string]any{"model": "gpt"}}); code != "bad_enum" {
		t.Fatalf("bad enum: %s", code)
	}

	l := call("task_list", map[string]any{"project": "proof", "q": "priority:P0..P1 model:opus"})
	rows := l["rows"].([]any)
	if len(rows) != 1 || rows[0].(map[string]any)["id"] != "PRF-1" || l["head_sha"] == "" {
		t.Fatalf("list: %v", l)
	}
	l = call("task_list", map[string]any{"project": "proof"})
	if r := l["rows"].([]any); len(r) != 2 || r[0].(map[string]any)["id"] != "KB-1" {
		t.Fatalf("priority order: %v", l)
	}
	if mine := call("task_list", map[string]any{})["rows"].([]any); len(mine) != 1 {
		t.Fatalf("mine across projects: %v", mine)
	}

	g := call("task_get", map[string]any{"id": "PRF-1"})
	sha := g["sha"].(string)
	front := g["front"].(map[string]any)
	if front["priority"] != "P1" || g["body_md"].(map[string]any)["untrusted"].(map[string]any)["text"] != "Repro steps." {
		t.Fatalf("get: %v", g)
	}

	s := call("task_set_state", map[string]any{"id": "PRF-1", "base_sha": sha, "state": "in_progress", "note": "starting"})
	call("task_set_fields", map[string]any{"id": "PRF-1", "base_sha": sha, "thread": "Fillet thread", "tags_add": []string{"p1"},
		"enum_tags": map[string]any{"risk": nil, "difficulty": "D4"}, "depends_on_add": []string{"KB-1"}})
	if code := fail("task_set_state", map[string]any{"id": "PRF-1", "base_sha": sha, "state": "review"}); code != "stale_sha" {
		t.Fatalf("stale: %s", code)
	}
	call("task_assign", map[string]any{"id": "PRF-1", "add": []string{"proof-coord"}, "remove": []string{"ella"}})
	cm := call("task_comment", map[string]any{"id": "PRF-1", "text_md": "Plan: merge faces."})
	eid := cm["entry_id"].(string)
	r := call("reaction_add", map[string]any{"target": map[string]any{"item": "PRF-1", "part": eid}, "emoji": "👀"})
	if r["reactions"].(map[string]any)["eyes"] == nil {
		t.Fatalf("react: %v", r)
	}
	call("reaction_add", map[string]any{"target": map[string]any{"item": "PRF-1"}, "emoji": "+1"})
	b := call("task_set_fields", map[string]any{"ids": []string{"PRF-1", "KB-1"}, "tags_add": []string{"sprint-1"}})
	if len(b["rows"].([]any)) != 2 || len(b["errors"].([]any)) != 0 {
		t.Fatalf("bulk: %v", b)
	}

	g = call("task_get", map[string]any{"id": "PRF-1"})
	front = g["front"].(map[string]any)
	if front["state"] != "in_progress" || front["thread"] != "Fillet thread" || len(front["waiting_on"].([]any)) != 1 ||
		front["assignees"].([]any)[0] != "codex-proof" {
		t.Fatalf("after writes: %v", front)
	}
	if ap := g["approvals"].([]any); len(ap) != 0 {
		t.Fatalf("an agent's 👍 is never an approval: %v", ap)
	}
	if s["sha"] == sha {
		t.Fatal("sha did not move")
	}
	ts := call("tag_schema", map[string]any{"project": "proof"})
	if len(ts["enums"].([]any)) != 7 || len(ts["tags"].([]any)) == 0 {
		t.Fatalf("tag schema: %v", ts)
	}
	if p := call("project_list", map[string]any{})["projects"].([]any); len(p) != 1 {
		t.Fatalf("projects: %v", p)
	}

	head, _ := repo.Head(context.Background())
	raw, _, _ := repo.ReadFile(context.Background(), head, "items/proof/PRF-1.md")
	for _, want := range []string{"thread: Fillet thread", "difficulty: D4", "- type: depends_on\n    id: KB-1", "codex-proof (agent via codex-local) · comment\n  > Plan: merge faces."} {
		if !strings.Contains(string(raw), want) {
			t.Errorf("file lacks %q:\n%s", want, raw)
		}
	}
}
