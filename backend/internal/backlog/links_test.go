package backlog

import (
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func TestLinksAndRoadmapDoneLinks(t *testing.T) {
	projectsWithRepos := `projects:
  - key: CAD
    id: examplecad
    name: exampleCAD
    repos:
      - example/examplecad
`
	s, _, _, ctx := newService(t, gitstore.FileChange{Path: "config/projects.yaml", Content: []byte(projectsWithRepos)})
	it, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Add blend fix"})
	if err != nil {
		t.Fatal(err)
	}
	dep, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Prerequisite"})
	if err != nil {
		t.Fatal(err)
	}

	// Code permalink: branch name rejected, wrong repo rejected, 40-hex SHA accepted.
	if _, err := s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "code", URL: "https://github.com/example/examplecad/blob/main/src/blend.rs#L10-L20"}); err == nil || Code(err) != CodeInvalid {
		t.Fatalf("expected branch permalink rejected, got %v", err)
	}
	sha := strings.Repeat("a1b2c3d4", 5)
	if _, err := s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "code", URL: "https://github.com/other/repo/blob/" + sha + "/a.go"}); err == nil || Code(err) != CodeInvalid {
		t.Fatalf("expected foreign repo rejected, got %v", err)
	}
	codeURL := "https://github.com/example/examplecad/blob/" + sha + "/src/blend.rs#L10-L20"
	it, err = s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "code", URL: codeURL, Label: "blend core"})
	if err != nil {
		t.Fatalf("valid code link: %v", err)
	}

	// Commit, PR, wiki, depends_on.
	commitURL := "https://github.com/example/examplecad/commit/" + sha
	prURL := "https://github.com/example/examplecad/pull/42"
	if it, err = s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "commit", URL: commitURL, Label: sha[:7]}); err != nil {
		t.Fatalf("commit link: %v", err)
	}
	if it, err = s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "pr", URL: prURL, Label: "#42"}); err != nil {
		t.Fatalf("pr link: %v", err)
	}
	if _, err := s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "wiki", ID: "../secret"}); err == nil {
		t.Fatal("expected traversal wiki link rejected")
	}
	if it, err = s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "wiki", URL: "/wiki/examplecad/design/blend", Label: "Blend design"}); err != nil {
		t.Fatalf("wiki link: %v", err)
	}
	if bls := s.ItemsLinkingWiki(ctx, "examplecad", "design/blend"); len(bls) != 1 || bls[0].ID != it.ID {
		t.Fatalf("expected item backlink for wiki page, got %+v", bls)
	}
	if _, err := s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "depends_on", ID: it.ID}); err == nil {
		t.Fatal("expected self depends_on rejected")
	}
	if it, err = s.AddLink(ctx, coord, it.ID, gitstore.Link{Type: "depends_on", ID: dep.ID}); err != nil {
		t.Fatalf("depends_on link: %v", err)
	}
	if len(it.Meta.Links) != 5 {
		t.Fatalf("expected 5 links, got %+v", it.Meta.Links)
	}

	// Roadmap done_links surfaces commit and PR links from linked items.
	title := "Blend engine"
	rm, err := s.RoadmapSet(ctx, erin, "examplecad", "blend", RoadmapSetIn{Create: true, Title: &title})
	if err != nil {
		t.Fatal(err)
	}
	slug := rm.Front.Slug
	if _, err := s.Update(ctx, erin, it.ID, "", UpdateIn{Roadmap: &slug}); err != nil {
		t.Fatal(err)
	}
	view, err := s.Roadmap(ctx, "examplecad", "")
	if err != nil {
		t.Fatal(err)
	}
	j := s.RoadmapViewJSON(view, true)
	entries := j["entries"].([]map[string]any)
	dls, ok := entries[0]["done_links"].([]map[string]any)
	if !ok || len(dls) != 2 {
		t.Fatalf("expected 2 done_links (commit+pr), got %#v", entries[0]["done_links"])
	}

	// RemoveLink works by URL and by wiki id.
	if it, err = s.RemoveLink(ctx, coord, it.ID, codeURL); err != nil {
		t.Fatal(err)
	}
	if it, err = s.RemoveLink(ctx, coord, it.ID, "examplecad/design/blend"); err != nil {
		t.Fatal(err)
	}
	if len(it.Meta.Links) != 3 {
		t.Fatalf("expected 3 links after removals, got %+v", it.Meta.Links)
	}
}
