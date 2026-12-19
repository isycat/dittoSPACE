package ghevent

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

type testDir struct{}

func (testDir) Kind(id string) string {
	if id == "alice" {
		return "member"
	}
	return "coordinator"
}
func (testDir) ProjectAgents(p string) []string {
	if p == "examplecad" {
		return []string{"cad-coord"}
	}
	return nil
}

func sign(secret, body []byte) string {
	m := hmac.New(sha256.New, secret)
	m.Write(body)
	return "sha256=" + hex.EncodeToString(m.Sum(nil))
}

func newTestEnv(t *testing.T) (*Service, *backlog.Service, *store.Store, context.Context) {
	t.Helper()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)

	projectsYAML := `projects:
  - key: CAD
    id: examplecad
    name: exampleCAD
    repos:
      - example/examplecad
`
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{
		Files: []gitstore.FileChange{
			{Path: "config/projects.yaml", Content: []byte(projectsYAML)},
			{Path: "config/tags.yaml", Content: []byte(backlog.DefaultTagsYAML)},
		},
		Message: "seed", AuthorName: "alice", AuthorEmail: "a@x",
	}); err != nil {
		t.Fatal(err)
	}
	clock := time.Date(2026, 12, 17, 12, 0, 0, 0, time.UTC)
	var mu sync.Mutex
	w := &gitstore.Writer{Remote: repo, Now: func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		clock = clock.Add(time.Second)
		return clock
	}}
	w.Start(ctx)
	bl := backlog.New(w, testDir{}, nil)

	cfg := &config.Config{
		Members: []config.Member{
			{ID: "alice", Name: "Alice", Role: "owner", GitHubID: 101, GitHub: "alice-dev"},
		},
		Runtimes: []config.Runtime{
			{ID: "rt-1", Kind: "manual", Label: "Manual"},
		},
		Agents: []config.Agent{
			{ID: "cad-coord", Project: "examplecad", Runtime: "rt-1", Route: wake.RouteManual, PREvents: "dittospace", Enabled: true},
			{ID: "cad-quiet", Project: "examplecad", Runtime: "rt-1", Route: wake.RouteManual, PREvents: "", Enabled: true},
			{ID: "sub-coord", Project: "other", Runtime: "rt-1", Route: wake.RouteManual, Subscriptions: []string{"examplecad"}, Enabled: true},
		},
		Limits: config.DefaultLimits(),
	}
	st, err := store.Open(store.FilePersister(filepath.Join(t.TempDir(), "state.yaml")))
	if err != nil {
		t.Fatal(err)
	}
	wd := &wake.Dispatcher{Store: st, Config: cfg}

	svc := &Service{
		Backlog:          bl,
		Config:           cfg,
		Wake:             wd,
		PublicURL:        "https://dittospace.example",
		DataRepo:         "example/data",
		DataBranch:       "main",
		DataAppID:        1001,
		DataHookSecret:   []byte("data-secret"),
		EventsAppID:      2002,
		EventsHookSecret: []byte("events-secret"),
		SyncForTest:      true,
		Now:              func() time.Time { return time.Date(2026, 12, 17, 12, 30, 0, 0, time.UTC) },
	}
	return svc, bl, st, ctx
}

func postHook(h http.HandlerFunc, event string, secret []byte, targetID string, payload any) *httptest.ResponseRecorder {
	b, _ := json.Marshal(payload)
	req := httptest.NewRequest(http.MethodPost, "/github/webhook", bytes.NewReader(b))
	req.Header.Set("X-GitHub-Event", event)
	if len(secret) > 0 {
		req.Header.Set("X-Hub-Signature-256", sign(secret, b))
	}
	if targetID != "" {
		req.Header.Set("X-GitHub-Hook-Installation-Target-ID", targetID)
	}
	rr := httptest.NewRecorder()
	h(rr, req)
	return rr
}

func TestWebhookDispatchAndSignature(t *testing.T) {
	svc, _, _, _ := newTestEnv(t)
	var dataCalled bool
	svc.DataPushHook = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		dataCalled = true
		w.WriteHeader(http.StatusAccepted)
	})

	// Missing / wrong signature rejected.
	if rr := postHook(svc.Webhook, "ping", nil, "2002", map[string]any{}); rr.Code != http.StatusUnauthorized {
		t.Fatalf("missing sig: want 401, got %d", rr.Code)
	}
	if rr := postHook(svc.Webhook, "ping", []byte("wrong"), "2002", map[string]any{}); rr.Code != http.StatusUnauthorized {
		t.Fatalf("wrong sig: want 401, got %d", rr.Code)
	}
	// Data target ID with events secret must fail (strict app secret binding).
	if rr := postHook(svc.Webhook, "push", svc.EventsHookSecret, "1001", map[string]any{}); rr.Code != http.StatusUnauthorized {
		t.Fatalf("cross-app secret: want 401, got %d", rr.Code)
	}
	// Data target ID with data secret forwards to DataPushHook.
	if rr := postHook(svc.Webhook, "push", svc.DataHookSecret, "1001", map[string]any{"ref": "refs/heads/main"}); rr.Code != http.StatusAccepted || !dataCalled {
		t.Fatalf("data hook: code=%d called=%v", rr.Code, dataCalled)
	}
	// Ping on events app -> 204.
	if rr := postHook(svc.Webhook, "ping", svc.EventsHookSecret, "2002", map[string]any{}); rr.Code != http.StatusNoContent {
		t.Fatalf("events ping: want 204, got %d", rr.Code)
	}
}

func TestPushLinksCommitsWithoutWake(t *testing.T) {
	svc, bl, st, ctx := newTestEnv(t)
	it, err := bl.Create(ctx, gitstore.Actor{ID: "alice"}, backlog.CreateIn{Project: "examplecad", Title: "Fix fillet crash"})
	if err != nil {
		t.Fatal(err)
	}

	// Non-default branch push ignored.
	rr := postHook(svc.Webhook, "push", svc.EventsHookSecret, "2002", map[string]any{
		"ref":        "refs/heads/feature",
		"repository": map[string]any{"full_name": "example/examplecad", "default_branch": "main"},
		"sender":     map[string]any{"id": 101, "login": "alice-dev"},
		"commits": []map[string]any{{
			"id":      "1111111111111111111111111111111111111111",
			"message": "wip " + it.ID,
			"url":     "https://github.com/example/examplecad/commit/1111111111111111111111111111111111111111",
		}},
	})
	if rr.Code != http.StatusAccepted {
		t.Fatalf("feature push: got %d", rr.Code)
	}
	got, _ := bl.Get(ctx, it.ID)
	if len(got.Meta.Links) != 0 {
		t.Fatalf("feature branch should not add links, got %+v", got.Meta.Links)
	}

	// Default branch push adds commit link and wakes nobody.
	sha := "abcdef1234567890abcdef1234567890abcdef12"
	commitURL := "https://github.com/example/examplecad/commit/" + sha
	rr = postHook(svc.Webhook, "push", svc.EventsHookSecret, "2002", map[string]any{
		"ref":        "refs/heads/main",
		"repository": map[string]any{"full_name": "example/examplecad", "default_branch": "main"},
		"sender":     map[string]any{"id": 101, "login": "alice-dev"},
		"commits": []map[string]any{{
			"id":      sha,
			"message": "fix " + it.ID + " fillet radius edge case\n\nmore details",
			"url":     commitURL,
			"author":  map[string]any{"username": "alice-dev"},
		}},
	})
	if rr.Code != http.StatusAccepted {
		t.Fatalf("main push: got %d", rr.Code)
	}
	got, err = bl.Get(ctx, it.ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(got.Meta.Links) != 1 || got.Meta.Links[0].Type != "commit" || got.Meta.Links[0].URL != commitURL {
		t.Fatalf("expected commit link on %s, got %+v", it.ID, got.Meta.Links)
	}
	if !strings.HasPrefix(got.Meta.Links[0].Label, "abcdef1 fix CAD-1") {
		t.Fatalf("unexpected commit label %q", got.Meta.Links[0].Label)
	}
	var delivCount int
	st.View(func(s *store.State) { delivCount = len(s.Deliveries) })
	if delivCount != 0 {
		t.Fatalf("plain push must not wake coordinators, got %d deliveries", delivCount)
	}
}

func TestPullRequestTrustAndPREventsFilter(t *testing.T) {
	svc, bl, st, ctx := newTestEnv(t)
	it, err := bl.Create(ctx, gitstore.Actor{ID: "alice"}, backlog.CreateIn{Project: "examplecad", Title: "PR linking"})
	if err != nil {
		t.Fatal(err)
	}

	// Stranger PR adds nothing and wakes nobody (R20).
	postHook(svc.Webhook, "pull_request", svc.EventsHookSecret, "2002", map[string]any{
		"action":     "opened",
		"repository": map[string]any{"full_name": "example/examplecad", "default_branch": "main"},
		"sender":     map[string]any{"id": 999, "login": "stranger"},
		"pull_request": map[string]any{
			"number":             7,
			"title":              "Fixes " + it.ID,
			"body":               "drive-by PR",
			"html_url":           "https://github.com/example/examplecad/pull/7",
			"author_association": "NONE",
			"user":               map[string]any{"id": 999, "login": "stranger"},
		},
	})
	got, _ := bl.Get(ctx, it.ID)
	if len(got.Meta.Links) != 0 {
		t.Fatalf("stranger PR must not add links, got %+v", got.Meta.Links)
	}
	var delivCount int
	st.View(func(s *store.State) { delivCount = len(s.Deliveries) })
	if delivCount != 0 {
		t.Fatalf("stranger PR must not wake coordinators, got %d", delivCount)
	}

	// Trusted PR links item and wakes ONLY cad-coord (pr_events: dittospace).
	postHook(svc.Webhook, "pull_request", svc.EventsHookSecret, "2002", map[string]any{
		"action":     "opened",
		"repository": map[string]any{"full_name": "example/examplecad", "default_branch": "main"},
		"sender":     map[string]any{"id": 101, "login": "alice-dev"},
		"pull_request": map[string]any{
			"number":             8,
			"title":              "Implement " + it.ID,
			"body":               "ready for review",
			"html_url":           "https://github.com/example/examplecad/pull/8",
			"author_association": "OWNER",
			"user":               map[string]any{"id": 101, "login": "alice-dev"},
		},
	})
	got, _ = bl.Get(ctx, it.ID)
	if len(got.Meta.Links) != 1 || got.Meta.Links[0].Type != "pr" || got.Meta.Links[0].URL != "https://github.com/example/examplecad/pull/8" {
		t.Fatalf("trusted PR link missing: %+v", got.Meta.Links)
	}
	var agents []string
	st.View(func(s *store.State) {
		for _, d := range s.Deliveries {
			agents = append(agents, d.Agent)
		}
	})
	if !slices.Equal(agents, []string{"cad-coord"}) {
		t.Fatalf("PR wake targets: want [cad-coord], got %v", agents)
	}
}

func TestIssuesOpenedIncludesSubscribersAndResyncIdempotent(t *testing.T) {
	svc, bl, st, ctx := newTestEnv(t)
	it, err := bl.Create(ctx, gitstore.Actor{ID: "alice"}, backlog.CreateIn{Project: "examplecad", Title: "Resync item"})
	if err != nil {
		t.Fatal(err)
	}

	// Trusted issue opened wakes project coordinators + subscribers.
	postHook(svc.Webhook, "issues", svc.EventsHookSecret, "2002", map[string]any{
		"action":     "opened",
		"repository": map[string]any{"full_name": "example/examplecad", "default_branch": "main"},
		"sender":     map[string]any{"id": 101, "login": "alice-dev"},
		"issue": map[string]any{
			"number":             15,
			"title":              "Crash related to " + it.ID,
			"body":               "steps",
			"html_url":           "https://github.com/example/examplecad/issues/15",
			"author_association": "OWNER",
			"user":               map[string]any{"id": 101, "login": "alice-dev"},
		},
	})
	var agents []string
	st.View(func(s *store.State) {
		for _, d := range s.Deliveries {
			agents = append(agents, d.Agent)
		}
	})
	slices.Sort(agents)
	if !slices.Equal(agents, []string{"cad-coord", "cad-quiet", "sub-coord"}) {
		t.Fatalf("issue.opened targets: want [cad-coord cad-quiet sub-coord], got %v", agents)
	}

	// Fake GitHub API for Resync.
	gh := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/repos/example/examplecad":
			_ = json.NewEncoder(w).Encode(map[string]any{"default_branch": "main"})
		case "/repos/example/examplecad/commits":
			_ = json.NewEncoder(w).Encode([]map[string]any{{
				"sha":      "2222222222222222222222222222222222222222",
				"html_url": "https://github.com/example/examplecad/commit/2222222222222222222222222222222222222222",
				"commit":   map[string]any{"message": "fix " + it.ID + " from resync"},
				"author":   map[string]any{"id": 101, "login": "alice-dev"},
			}})
		case "/repos/example/examplecad/pulls":
			_ = json.NewEncoder(w).Encode([]map[string]any{
				{
					"number":             21,
					"title":              "Trusted PR for " + it.ID,
					"html_url":           "https://github.com/example/examplecad/pull/21",
					"author_association": "COLLABORATOR",
					"user":               map[string]any{"id": 202, "login": "collab"},
				},
				{
					"number":             22,
					"title":              "Stranger PR for " + it.ID,
					"html_url":           "https://github.com/example/examplecad/pull/22",
					"author_association": "NONE",
					"user":               map[string]any{"id": 999, "login": "stranger"},
				},
			})
		case "/repos/example/examplecad/issues":
			_ = json.NewEncoder(w).Encode([]map[string]any{})
		default:
			http.NotFound(w, r)
		}
	}))
	defer gh.Close()
	svc.BaseURL = gh.URL
	svc.TokenForRepo = func(context.Context, string, string) (string, error) { return "tok", nil }

	res1, err := svc.Resync(ctx, "")
	if err != nil {
		t.Fatal(err)
	}
	if !res1.DataReloaded || !res1.EventsAppConfigured || res1.ReposChecked != 1 || res1.CommitsLinked != 1 || res1.PRsLinked != 1 {
		t.Fatalf("unexpected first resync result: %+v", res1)
	}
	// Second resync is idempotent: 0 new links.
	res2, err := svc.Resync(ctx, "")
	if err != nil {
		t.Fatal(err)
	}
	if res2.CommitsLinked != 0 || res2.PRsLinked != 0 {
		t.Fatalf("expected 0 new links on second resync, got %+v", res2)
	}

	// Web endpoints: status & owner-only resync.
	mux := http.NewServeMux()
	ownerFlag := false
	svc.RegisterWeb(mux, func(h http.Handler) http.Handler { return h }, func(*http.Request) bool { return ownerFlag })
	rr := httptest.NewRecorder()
	mux.ServeHTTP(rr, httptest.NewRequest(http.MethodGet, "/api/github/status", nil))
	if rr.Code != http.StatusOK {
		t.Fatalf("status: want 200, got %d", rr.Code)
	}
	var stOut Status
	if err := json.Unmarshal(rr.Body.Bytes(), &stOut); err != nil || !stOut.DataAppConfigured || !stOut.EventsAppConfigured || len(stOut.Repos) != 1 {
		t.Fatalf("unexpected status JSON: %+v err=%v", stOut, err)
	}
	rr = httptest.NewRecorder()
	mux.ServeHTTP(rr, httptest.NewRequest(http.MethodPost, "/api/github/resync", nil))
	if rr.Code != http.StatusForbidden {
		t.Fatalf("non-owner resync: want 403, got %d", rr.Code)
	}
	ownerFlag = true
	rr = httptest.NewRecorder()
	mux.ServeHTTP(rr, httptest.NewRequest(http.MethodPost, "/api/github/resync", nil))
	if rr.Code != http.StatusOK {
		t.Fatalf("owner resync: want 200, got %d", rr.Code)
	}
}
