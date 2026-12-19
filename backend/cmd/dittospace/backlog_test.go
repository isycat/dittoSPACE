package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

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
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{Message: "seed", AuthorName: "erin", AuthorEmail: "e@x", Files: []gitstore.FileChange{
		{Path: "config/projects.yaml", Content: []byte("projects:\n  - key: PRF\n    id: proof\n    name: Proof\n    id_prefixes: [{prefix: PRF}, {prefix: KB}]\n")},
	}}); err != nil {
		t.Fatal(err)
	}
	w := &gitstore.Writer{Remote: repo}
	w.Start(ctx)
	e := &tenv{t: t, clk: &clock{t: testStart()}, firer: &fakeFirer{res: wake.FireResult{Status: 200, SessionID: "s"}},
		items: items.NewMemory(), keys: keys}
	var h http.Handler
	e.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { h.ServeHTTP(w, r) }))
	t.Cleanup(e.srv.Close)
	h = NewHandler(Options{RawJSON: true, Base: e.srv.URL, OwnerKey: ownerKey, Config: cfg, Keys: keys, Store: st, Items: e.items, Firer: e.firer,
		WakeSecrets: &wake.MemSecrets{}, Now: e.clk.Now, DataRepo: w})
	return e, repo
}

func TestBacklogTools(t *testing.T) {
	e, repo := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	call := func(tool string, args map[string]any) map[string]any {
		t.Helper()
		args["coordinator"] = "codex-proof"
		m, isErr := e.call(tok, tool, args)
		if isErr {
			t.Fatalf("%s: %v", tool, m)
		}
		return m
	}
	fail := func(tool string, args map[string]any) string {
		t.Helper()
		args["coordinator"] = "codex-proof"
		m, isErr := e.call(tok, tool, args)
		if !isErr {
			t.Fatalf("%s: want an error, got %v", tool, m)
		}
		return m["code"].(string)
	}

	c := call("task_create", map[string]any{"project": "proof", "kind": "bug", "title": "Fillet fails", "body_md": "Repro steps.",
		"priority": "P1", "enum_tags": map[string]any{"model": "opus", "risk": []string{"kernel"}}, "tags": []string{"fillet"},
		"assignees": []string{"erin", "codex-proof"}})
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
	call("task_assign", map[string]any{"id": "PRF-1", "add": []string{"proof-coord"}, "remove": []string{"erin"}})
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

func TestCoordinatorSelfRegisters(t *testing.T) {
	e, repo := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	reg := func(id, project string) (map[string]any, bool) {
		return e.call(tok, "register", map[string]any{"coordinator": id, "project": project,
			"address": map[string]any{"kind": "codex_thread", "id": "thread-" + id}})
	}
	m, isErr := reg("cad-codex", "proof")
	if isErr || m["created"] != true {
		t.Fatalf("self-register: %v", m)
	}
	if m, isErr = reg("cad-codex", "proof"); isErr || m["created"] != false {
		t.Fatalf("second register binds, not creates: %v", m)
	}
	if m, isErr = reg("Bad Id", "proof"); !isErr {
		t.Fatalf("bad id accepted: %v", m)
	}
	// An unknown project name creates the project (name as typed, slug id).
	if m, isErr = reg("library-codex", "Library Heap"); isErr || m["coordinator"].(map[string]any)["project"] != "library-heap" {
		t.Fatalf("auto-create project: %v", m)
	}
	if m, isErr = reg("library-two", "library heap"); isErr || m["coordinator"].(map[string]any)["project"] != "library-heap" {
		t.Fatalf("same name finds it again: %v", m)
	}
	if m, isErr = e.call(tok, "task_create", map[string]any{"coordinator": "library-codex", "project": "library-heap", "title": "First"}); isErr || m["id"] != "LIBRARYHEA-1" {
		t.Fatalf("items in the new project: %v", m)
	}
	if m, isErr = reg("erin", "proof"); !isErr {
		t.Fatalf("member id taken: %v", m)
	}
	// A typo of a known project asks instead of creating one.
	if m, isErr = reg("typo-codex", "prof"); !isErr || !strings.Contains(fmt.Sprint(m["message"]), "did you mean Proof") {
		t.Fatalf("typo should ask: %v", m)
	}
	// A refused coordinator never leaves a project behind.
	if m, isErr = reg("erin", "Leftover"); !isErr {
		t.Fatalf("member id taken: %v", m)
	}
	if m, isErr = reg("Bad Id", "Leftover Two"); !isErr {
		t.Fatalf("bad id accepted: %v", m)
	}
	pl, _ := e.call(tok, "project_list", map[string]any{"coordinator": "cad-codex"})
	for _, p := range pl["projects"].([]any) {
		if id := p.(map[string]any)["id"]; id == "leftover" || id == "leftover-two" || id == "prof" {
			t.Fatalf("project %v created by a refused register", id)
		}
	}
	// Another id for a thread that already coordinates rebinds it.
	if m, isErr = e.call(tok, "register", map[string]any{"coordinator": "cad-other-name", "project": "proof",
		"address": map[string]any{"kind": "codex_thread", "id": "thread-cad-codex"}}); isErr || m["created"] != false || m["coordinator"].(map[string]any)["id"] != "cad-codex" {
		t.Fatalf("same thread, other id should rebind: %v", m)
	}
	// new_project overrides the near-miss check.
	if m, isErr = e.call(tok, "register", map[string]any{"coordinator": "prof-codex", "project": "prof", "new_project": true,
		"address": map[string]any{"kind": "codex_thread", "id": "thread-prof"}}); isErr || m["coordinator"].(map[string]any)["project"] != "prof" {
		t.Fatalf("new_project: %v", m)
	}
	// One argument is enough: project in any case, no coordinator id. The
	// same thread gets its coordinator back; another Codex thread gets a new
	// one with the next free id (Codex may have many per project).
	ownIn := func(thread string) (map[string]any, bool) {
		return e.call(tok, "register", map[string]any{"project": "PROOF", "address": map[string]any{"kind": "codex_thread", "id": thread}})
	}
	if m, isErr = ownIn("thread-cad-codex"); isErr || m["created"] != false || m["coordinator"].(map[string]any)["id"] != "cad-codex" {
		t.Fatalf("same thread should rebind: %v", m)
	}
	if m, isErr = ownIn("thread-second"); isErr || m["created"] != true || m["coordinator"].(map[string]any)["id"] != "proof-codex" {
		t.Fatalf("second thread should get its own coordinator: %v", m)
	}
	if m, isErr = ownIn("thread-third"); isErr || m["coordinator"].(map[string]any)["id"] != "proof-codex-2" {
		t.Fatalf("third thread: %v", m)
	}
	if m, isErr = ownIn("thread-second"); isErr || m["created"] != false || m["coordinator"].(map[string]any)["id"] != "proof-codex" {
		t.Fatalf("second thread again should rebind: %v", m)
	}
	// It can work as that coordinator right away, and it was saved.
	if m, isErr = e.call(tok, "task_create", map[string]any{"coordinator": "cad-codex", "project": "proof", "title": "From a new thread"}); isErr {
		t.Fatalf("new coordinator works: %v", m)
	}
	head, _ := repo.Head(context.Background())
	b, _, err := repo.ReadFile(context.Background(), head, "config/coordinators.yaml")
	if err != nil || !strings.Contains(string(b), "id: cad-codex") || !strings.Contains(string(b), "route: codex-app-server") {
		t.Fatalf("saved: %v\n%s", err, b)
	}
	if _, err := config.LoadFrom(func(n string) ([]byte, error) {
		switch n {
		case "coordinators.yaml":
			return b, nil
		case "runtimes.yaml":
			return []byte("runtimes: [{id: codex-local, kind: codex-local, auth: both}]"), nil
		}
		return nil, config.ErrMissing
	}, false); err != nil {
		t.Fatalf("saved file must load: %v", err)
	}
}

// A coordinator's first call to any tool registers it when its id starts
// with a known project ("proof-auto" -> proof), with no register call.
func TestCoordinatorAutoRegistersOnFirstCall(t *testing.T) {
	e, _ := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	if m, isErr := e.call(tok, "project_list", map[string]any{"coordinator": "proof-auto"}); isErr {
		t.Fatalf("first call should auto-register: %v", m)
	}
	if m, isErr := e.call(tok, "task_create", map[string]any{"coordinator": "proof-auto", "project": "proof", "title": "Hi"}); isErr {
		t.Fatalf("works after: %v", m)
	}
	if m, isErr := e.call(tok, "project_list", map[string]any{"coordinator": "nowhere-codex"}); !isErr || !strings.Contains(fmt.Sprint(m["message"]), "call register") {
		t.Fatalf("unknown project prefix should say how to register: %v", m)
	}
}

func TestClaims(t *testing.T) {
	e, _ := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	for _, id := range []string{"claim-a", "claim-b"} {
		if m, isErr := e.call(tok, "register", map[string]any{"coordinator": id, "project": "proof",
			"address": map[string]any{"kind": "codex_thread", "id": "thread-" + id}}); isErr {
			t.Fatalf("register %s: %v", id, m)
		}
	}
	it, isErr := e.call(tok, "task_create", map[string]any{"coordinator": "claim-a", "project": "proof", "title": "Shared work"})
	if isErr {
		t.Fatalf("create: %v", it)
	}
	id := it["id"].(string)
	// Both may be assigned; a coordinator can assign itself.
	for _, c := range []string{"claim-a", "claim-b"} {
		if m, isErr := e.call(tok, "task_assign", map[string]any{"coordinator": c, "id": id, "add": []string{c}}); isErr {
			t.Fatalf("self-assign %s: %v", c, m)
		}
	}
	// Moving to in_progress takes the claim.
	if m, isErr := e.call(tok, "task_set_state", map[string]any{"coordinator": "claim-a", "id": id, "base_sha": "", "state": "in_progress"}); isErr {
		t.Fatalf("in_progress: %v", m)
	}
	if m, isErr := e.call(tok, "claim_acquire", map[string]any{"coordinator": "claim-b", "id": id}); !isErr || m["code"] != "claim_conflict" || m["held_by"] != "claim-a" {
		t.Fatalf("second claim: %v", m)
	}
	if m, isErr := e.call(tok, "task_set_state", map[string]any{"coordinator": "claim-b", "id": id, "base_sha": "", "state": "review"}); !isErr || m["code"] != "claim_conflict" {
		t.Fatalf("non-holder moved state: %v", m)
	}
	if g, _ := e.call(tok, "task_get", map[string]any{"coordinator": "claim-b", "id": id}); g["claim"].(map[string]any)["held_by"] != "claim-a" {
		t.Fatalf("task_get claim: %v", g["claim"])
	}
	if m, isErr := e.call(tok, "claim_acquire", map[string]any{"coordinator": "claim-a", "id": id, "minutes": 500}); !isErr {
		t.Fatalf("over 120 min: %v", m)
	}
	// Leaving in_progress releases it; then the other can claim.
	if m, isErr := e.call(tok, "task_set_state", map[string]any{"coordinator": "claim-a", "id": id, "base_sha": "", "state": "review"}); isErr {
		t.Fatalf("review: %v", m)
	}
	if m, isErr := e.call(tok, "claim_acquire", map[string]any{"coordinator": "claim-b", "id": id, "minutes": 30}); isErr || m["held_by"] != "claim-b" {
		t.Fatalf("claim after release: %v", m)
	}
	if m, isErr := e.call(tok, "claim_release", map[string]any{"coordinator": "claim-b", "id": id}); isErr || m["released"] != true {
		t.Fatalf("release: %v", m)
	}
}

// Self-assigning or commenting on a self-assigned item while it is still
// inbox/backlog/ready returns a server "next" nudge so coordinators do not
// queue work to themselves and stop idle.
func TestSelfAssignedUnstartedNudge(t *testing.T) {
	e, _ := newBacklogEnv(t)
	tok := e.admin("/admin/static-token", map[string]string{"runtime": "codex-local"})["token"].(string)
	if m, isErr := e.call(tok, "register", map[string]any{"coordinator": "worker-a", "project": "proof",
		"address": map[string]any{"kind": "codex_thread", "id": "thread-worker-a"}}); isErr {
		t.Fatalf("register: %v", m)
	}
	// Self-assigned task_create in ready state nudges to move to in_progress.
	it, isErr := e.call(tok, "task_create", map[string]any{"coordinator": "worker-a", "project": "proof", "title": "Streaming", "state": "ready", "assignees": []string{"worker-a"}})
	if isErr || !strings.Contains(fmt.Sprint(it["next"]), "in_progress") {
		t.Fatalf("self-assigned ready task_create should nudge: %v", it)
	}
	id := it["id"].(string)
	// Commenting while still ready and self-assigned nudges too.
	cm, isErr := e.call(tok, "task_comment", map[string]any{"coordinator": "worker-a", "id": id, "text_md": "Queued for implementation."})
	if isErr || !strings.Contains(fmt.Sprint(cm["next"]), "in_progress") {
		t.Fatalf("comment on unstarted self-assigned task should nudge: %v", cm)
	}
	// Moving to in_progress clears the nudge.
	st, isErr := e.call(tok, "task_set_state", map[string]any{"coordinator": "worker-a", "id": id, "base_sha": "", "state": "in_progress"})
	if isErr || st["next"] != nil {
		t.Fatalf("in_progress should not nudge: %v", st)
	}
	// Moving back to ready while still self-assigned nudges again.
	st2, isErr := e.call(tok, "task_set_state", map[string]any{"coordinator": "worker-a", "id": id, "base_sha": "", "state": "ready"})
	if isErr || !strings.Contains(fmt.Sprint(st2["next"]), "in_progress") {
		t.Fatalf("moving self-assigned task to ready should nudge: %v", st2)
	}
}
