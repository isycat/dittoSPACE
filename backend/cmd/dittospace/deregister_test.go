package main

import (
	"context"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/mcpserver"
)

func TestRemoveCoordinatorYAML(t *testing.T) {
	ctx := context.Background()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	head, err := repo.Head(ctx)
	if err != nil {
		t.Fatal(err)
	}
	const initial = `# Coordinators register themselves when they first connect.
coordinators:
  - id: alpha-codex
    project: alpha
    runtime: codex-local
    route: codex-app-server
    enabled: true
  - id: beta-codex
    project: beta
    runtime: codex-local
    route: codex-app-server
    enabled: true
`
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{
		Parent: head, Message: "seed", AuthorName: "t", AuthorEmail: "t@t",
		Files: []gitstore.FileChange{{Path: "config/coordinators.yaml", Content: []byte(initial)}},
	}); err != nil {
		t.Fatal(err)
	}

	if err := removeCoordinator(ctx, repo, "alpha-codex", "deregistered"); err != nil {
		t.Fatal(err)
	}
	head, _ = repo.Head(ctx)
	got, _, err := repo.ReadFile(ctx, head, "config/coordinators.yaml")
	if err != nil {
		t.Fatal(err)
	}
	s := string(got)
	if strings.Contains(s, "alpha-codex") || !strings.Contains(s, "beta-codex") || !strings.Contains(s, "# Coordinators register themselves") {
		t.Fatalf("unexpected yaml after first remove:\n%s", s)
	}

	// Idempotent when already gone.
	if err := removeCoordinator(ctx, repo, "alpha-codex", "deregistered"); err != nil {
		t.Fatalf("second remove should succeed: %v", err)
	}

	// Removing the last coordinator produces valid empty YAML that config.LoadFrom accepts.
	if err := removeCoordinator(ctx, repo, "beta-codex", "deregistered"); err != nil {
		t.Fatal(err)
	}
	head, _ = repo.Head(ctx)
	got, _, err = repo.ReadFile(ctx, head, "config/coordinators.yaml")
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := config.LoadFrom(func(name string) ([]byte, error) {
		switch name {
		case "coordinators.yaml":
			return got, nil
		case "members.yaml":
			return []byte("members: []\n"), nil
		case "runtimes.yaml":
			return []byte("runtimes: []\n"), nil
		default:
			return nil, config.ErrMissing
		}
	}, false)
	if err != nil {
		t.Fatalf("reload empty coordinators.yaml failed: %v\n%s", err, string(got))
	}
	if len(cfg.AgentList()) != 0 {
		t.Fatalf("expected 0 coordinators, got %+v", cfg.AgentList())
	}
}

func TestSubscriptionsReceiveAndPersist(t *testing.T) {
	ctx := context.Background()
	cfg := &config.Config{
		Agents: []config.Agent{
			{ID: "cad-codex", Project: "examplecad", Runtime: "codex-local", Enabled: true, Subscriptions: []string{"host"}},
			{ID: "other-codex", Project: "other", Runtime: "codex-local", Enabled: true},
		},
	}
	// Even with a non-nil joined predicate returning false, config subscriptions
	// MUST receive broadcast wakes for the subscribed project (host bug fix).
	neverJoined := func(string, string) bool { return false }
	cad, _ := cfg.Agent("cad-codex")
	other, _ := cfg.Agent("other-codex")
	if !mcpserver.Receives(cfg, neverJoined, cad, "host") {
		t.Fatal("cad-codex with subscriptions:[host] must receive host wakes")
	}
	if mcpserver.Receives(cfg, neverJoined, other, "host") {
		t.Fatal("other-codex without host subscription should not receive host wakes")
	}
	if !cfg.SetSubscription("cad-codex", "host", false) {
		t.Fatal("expected SetSubscription remove to report changed")
	}
	cad, _ = cfg.Agent("cad-codex")
	if mcpserver.Receives(cfg, neverJoined, cad, "host") {
		t.Fatal("cad-codex should stop receiving host wakes after leaving")
	}

	// setCoordinatorSubscription updates coordinators.yaml cleanly.
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	head, _ := repo.Head(ctx)
	const initial = `coordinators:
  - id: cad-codex
    project: examplecad
    runtime: codex-local
    route: codex-app-server
    enabled: true
    subscriptions: [host]
`
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{
		Parent: head, Message: "seed", AuthorName: "t", AuthorEmail: "t@t",
		Files: []gitstore.FileChange{{Path: "config/coordinators.yaml", Content: []byte(initial)}},
	}); err != nil {
		t.Fatal(err)
	}
	if err := setCoordinatorSubscription(ctx, repo, "cad-codex", "dittospace", true); err != nil {
		t.Fatal(err)
	}
	if err := setCoordinatorSubscription(ctx, repo, "cad-codex", "host", false); err != nil {
		t.Fatal(err)
	}
	head, _ = repo.Head(ctx)
	got, _, err := repo.ReadFile(ctx, head, "config/coordinators.yaml")
	if err != nil {
		t.Fatal(err)
	}
	loaded, err := config.LoadFrom(func(name string) ([]byte, error) {
		switch name {
		case "coordinators.yaml":
			return got, nil
		case "members.yaml":
			return []byte("members: []\n"), nil
		case "runtimes.yaml":
			return []byte("runtimes:\n  - id: codex-local\n    kind: codex-local\n"), nil
		default:
			return nil, config.ErrMissing
		}
	}, false)
	if err != nil {
		t.Fatalf("reload failed: %v\n%s", err, string(got))
	}
	a, _ := loaded.Agent("cad-codex")
	if !slices.Equal(a.Subscriptions, []string{"dittospace"}) {
		t.Fatalf("subscriptions = %v, want [dittospace]", a.Subscriptions)
	}
}
