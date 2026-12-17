package main

import (
	"context"
	"path/filepath"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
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
