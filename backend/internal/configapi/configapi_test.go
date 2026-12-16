package configapi

import (
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"gopkg.in/yaml.v3"
)

const members = `# Members (spec §2.8).
members:
  - id: erin
    name: Erin
    role: owner
    google: erin@example.com
`

const runtimes = `# Runtimes: one per app or account.
runtimes:
  - id: claude-1
    kind: claude
    label: Claude 1
    auth: oauth
  - id: codex-local
    kind: codex-local
    label: Codex
    auth: oauth
    device: OLD-PC # the PC that runs it
`

func rig(t *testing.T, who string) (*http.ServeMux, *gitstore.LocalRepo, *int) {
	t.Helper()
	ctx := context.Background()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	head, _ := repo.Head(ctx)
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: "seed", AuthorName: "t", AuthorEmail: "t@t",
		Files: []gitstore.FileChange{{Path: "config/members.yaml", Content: []byte(members)}, {Path: "config/runtimes.yaml", Content: []byte(runtimes)}}}); err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Members:  []config.Member{{ID: "erin", Name: "Erin", Role: "owner", Google: "erin@example.com"}, {ID: "sam", Name: "Sam", Role: "member"}},
		Runtimes: []config.Runtime{{ID: "claude-1", Kind: "claude"}, {ID: "codex-local", Kind: "codex-local"}},
		Agents:   []config.Agent{{ID: "cad-coord", Project: "examplecad", Runtime: "claude-1", Enabled: true}},
	}
	restarts := 0
	mux := http.NewServeMux()
	(&API{Remote: repo, Config: cfg, Restart: func() { restarts++ }, Owner: func(*http.Request) (config.Member, bool) {
		m, ok := cfg.Member(who)
		return m, ok
	}}).Register(mux, func(h http.Handler) http.Handler { return h })
	return mux, repo, &restarts
}

func call(mux *http.ServeMux, method, path, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, req)
	return rec
}

func file(t *testing.T, repo *gitstore.LocalRepo, path string) string {
	t.Helper()
	head, _ := repo.Head(context.Background())
	b, _, err := repo.ReadFile(context.Background(), head, path)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func TestAddMember(t *testing.T) {
	mux, repo, restarts := rig(t, "erin")
	if rec := call(mux, "POST", "/api/members", `{"id":"Corin","name":"Corin","google":"corin@example.com"}`); rec.Code != 201 {
		t.Fatalf("add: %d %s", rec.Code, rec.Body)
	}
	got := file(t, repo, "config/members.yaml")
	if !strings.Contains(got, "# Members (spec §2.8).") || !strings.Contains(got, "  - id: corin\n    name: Corin\n    role: member\n    google: corin@example.com") || !strings.Contains(got, "id: erin") {
		t.Fatalf("members.yaml:\n%s", got)
	}
	if *restarts != 1 {
		t.Fatalf("restarts %d", *restarts)
	}
	for _, c := range []struct{ body, want string }{
		{`{"id":"erin","name":"x","google":"x@y"}`, "already a member"},
		{`{"id":"cad-coord","name":"x","google":"x@y"}`, "coordinator"},
		{`{"id":"new","name":"x","google":"erin@example.com"}`, "already signs in"},
		{`{"id":"new","name":"x"}`, "Google email or the GitHub"},
		{`{"id":"no spaces","name":"x","google":"a@b"}`, "handle"},
		{`{"id":"new","name":"x","github_id":"abc"}`, "number"},
	} {
		if rec := call(mux, "POST", "/api/members", c.body); rec.Code < 400 || !strings.Contains(rec.Body.String(), c.want) {
			t.Fatalf("%s: %d %s", c.body, rec.Code, rec.Body)
		}
	}
	if *restarts != 1 {
		t.Fatal("refused change restarted the server")
	}
}

func TestOwnerOnly(t *testing.T) {
	mux, _, restarts := rig(t, "sam")
	for _, c := range [][2]string{{"POST", "/api/members"}, {"PATCH", "/api/runtimes/claude-1"}, {"DELETE", "/api/runtimes/codex-local"}} {
		if rec := call(mux, c[0], c[1], `{"id":"x","name":"x","google":"x@y","label":"x"}`); rec.Code != 403 {
			t.Fatalf("%v as a member: %d", c, rec.Code)
		}
	}
	if *restarts != 0 {
		t.Fatal("restarted")
	}
}

func TestEditAndRemoveRuntime(t *testing.T) {
	mux, repo, restarts := rig(t, "erin")
	if rec := call(mux, "PATCH", "/api/runtimes/codex-local", `{"label":"Codex (desk)","device":"DESK-PC"}`); rec.Code != 200 {
		t.Fatalf("edit: %d %s", rec.Code, rec.Body)
	}
	got := file(t, repo, "config/runtimes.yaml")
	if !strings.Contains(got, "label: Codex (desk)") || !strings.Contains(got, "device: DESK-PC") || !strings.Contains(got, "# Runtimes: one per app or account.") || !strings.Contains(got, "label: Claude 1") {
		t.Fatalf("runtimes.yaml after edit:\n%s", got)
	}
	if rec := call(mux, "PATCH", "/api/runtimes/codex-local", `{"device":""}`); rec.Code != 200 || strings.Contains(file(t, repo, "config/runtimes.yaml"), "DESK-PC") {
		t.Fatalf("clear device: %d %s", rec.Code, file(t, repo, "config/runtimes.yaml"))
	}
	if rec := call(mux, "PATCH", "/api/runtimes/codex-local", `{"label":"  "}`); rec.Code != 400 {
		t.Fatalf("empty label: %d", rec.Code)
	}
	// claude-1 has a coordinator: refused, nothing committed.
	before := file(t, repo, "config/runtimes.yaml")
	if rec := call(mux, "DELETE", "/api/runtimes/claude-1", ""); rec.Code != 409 || !strings.Contains(rec.Body.String(), "cad-coord") {
		t.Fatalf("remove in use: %d %s", rec.Code, rec.Body)
	}
	if file(t, repo, "config/runtimes.yaml") != before {
		t.Fatal("refused removal changed the file")
	}
	if rec := call(mux, "DELETE", "/api/runtimes/codex-local", ""); rec.Code != 200 {
		t.Fatalf("remove: %d %s", rec.Code, rec.Body)
	}
	got = file(t, repo, "config/runtimes.yaml")
	if strings.Contains(got, "codex-local") || !strings.Contains(got, "claude-1") {
		t.Fatalf("runtimes.yaml after remove:\n%s", got)
	}
	if rec := call(mux, "DELETE", "/api/runtimes/nope", ""); rec.Code != 404 {
		t.Fatalf("unknown: %d", rec.Code)
	}
	if *restarts != 3 {
		t.Fatalf("restarts %d, want 3", *restarts)
	}
}

func TestEditEmptyList(t *testing.T) {
	out, err := Edit([]byte("# none yet\nmembers: []\n"), "members", func(l *yaml.Node) error {
		var n yaml.Node
		if err := n.Encode(config.Member{ID: "erin", Name: "Erin", Role: "owner"}); err != nil {
			return err
		}
		l.Content = append(l.Content, &n)
		return nil
	})
	if err != nil || string(out) != "# none yet\nmembers:\n  - id: erin\n    name: Erin\n    role: owner\n" {
		t.Fatalf("%v\n%s", err, out)
	}
}
