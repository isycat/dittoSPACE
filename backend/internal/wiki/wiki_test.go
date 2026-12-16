package wiki

import (
	"context"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func newSvc(t *testing.T) *Service {
	t.Helper()
	r, err := gitstore.InitBareRepo(t.TempDir(), "main")
	if err != nil {
		t.Fatal(err)
	}
	return &Service{Remote: r, Now: func() time.Time { return time.Date(2026, 12, 16, 22, 0, 0, 0, time.UTC) },
		CheckEvery: time.Nanosecond,
		Spaces: func(ctx context.Context) ([]SpaceInfo, error) {
			return []SpaceInfo{{ID: "examplecad", Name: "exampleCAD"}}, nil
		},
		Item: func(id string) (string, bool) { return "examplecad", id == "CAD-142" },
	}
}

func str(s string) *string { return &s }

var erin = gitstore.Actor{ID: "erin"}

func TestPagesTreeMoveDelete(t *testing.T) {
	ctx := context.Background()
	s := newSvc(t)
	if _, err := s.Set(ctx, erin, SetIn{Space: "examplecad", Path: "design/sketcher/constraints", Title: str("Constraint solver"), Kind: str("design"),
		Body: str("# Solver\n\nSee [[design]] and [[shared:process/release|release]], CAD-142, @erin.\n\n## Goals\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n<script>alert(1)</script>\n")}); err != nil {
		t.Fatal(err)
	}
	p, err := s.Set(ctx, erin, SetIn{Space: "examplecad", Path: "Design", Body: str("Design docs.")})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.Set(ctx, erin, SetIn{Space: "examplecad", Path: "design", Body: str("x")}); Code(err) != CodeExists {
		t.Fatalf("create twice: %v", err)
	}
	if _, err := s.Set(ctx, erin, SetIn{Space: "examplecad", Path: "design", BaseSHA: "abc", Body: str("x")}); Code(err) != CodeStale {
		t.Fatalf("stale: %v", err)
	}
	if _, err := s.Set(ctx, erin, SetIn{Space: "examplecad", Path: "design", BaseSHA: p.SHA, Body: str("Design docs v2.")}); err != nil {
		t.Fatal(err)
	}
	tree, _, err := s.Tree(ctx, "examplecad", "")
	if err != nil {
		t.Fatal(err)
	}
	var paths []string
	for _, e := range tree {
		paths = append(paths, e.Path)
	}
	if strings.Join(paths, ",") != "design,design/sketcher,design/sketcher/constraints" {
		t.Fatalf("tree %v", paths)
	}
	if !tree[1].Folder || tree[0].Children != 1 {
		t.Fatalf("folder %+v", tree)
	}
	v, err := s.Get(ctx, "examplecad", "design/sketcher/constraints", true)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{`href="/wiki/examplecad/design"`, `class="wikilink"`, `href="/wiki/_shared/process/release"`, `wikilink missing`, `href="/p/examplecad/items/CAD-142"`, `class="mention"`, `<table>`, `id="goals"`} {
		if !strings.Contains(v.HTML, want) {
			t.Errorf("html lacks %s:\n%s", want, v.HTML)
		}
	}
	if strings.Contains(v.HTML, "<script") {
		t.Fatal("script passed through")
	}
	if len(v.TOC) != 2 || v.TOC[1].ID != "goals" || len(v.Breadcrumbs) != 2 {
		t.Fatalf("toc %+v crumbs %+v", v.TOC, v.Breadcrumbs)
	}
	d, _ := s.Get(ctx, "examplecad", "design", false)
	if len(d.Backlinks) != 1 || len(d.Children) != 1 || !d.Children[0].Folder {
		t.Fatalf("design view %+v %+v", d.Backlinks, d.Children)
	}
	hits, _ := s.Search(ctx, "solver goals", "", 10)
	if len(hits) != 1 || hits[0].Title != "Constraint solver" {
		t.Fatalf("search %+v", hits)
	}
	if err := s.Delete(ctx, erin, "examplecad", "design", d.SHA); Code(err) != CodeInvalid {
		t.Fatalf("delete with children: %v", err)
	}
	sha, err := s.Move(ctx, erin, "examplecad", "design", "docs/design", d.SHA)
	if err != nil || sha == "" {
		t.Fatalf("move %q %v", sha, err)
	}
	old, err := s.Get(ctx, "examplecad", "design", false)
	if err != nil || old.Front.MovedTo != "docs/design" {
		t.Fatalf("stub %+v %v", old, err)
	}
	if _, err := s.Get(ctx, "examplecad", "docs/design/sketcher/constraints", false); err != nil {
		t.Fatal(err)
	}
	tree, _, _ = s.Tree(ctx, "examplecad", "")
	if len(tree) != 4 || tree[0].Path != "docs" {
		t.Fatalf("tree after move %+v", tree)
	}
	c, _ := s.Get(ctx, "examplecad", "docs/design/sketcher/constraints", false)
	if err := s.Delete(ctx, erin, "examplecad", "docs/design/sketcher/constraints", c.SHA); err != nil {
		t.Fatal(err)
	}
	hist, err := s.History(ctx, "examplecad", "design", 10)
	if err != nil || len(hist) != 3 || hist[0].Author != "erin" {
		t.Fatalf("history %+v %v", hist, err)
	}
	diff, err := s.DiffAt(ctx, "examplecad", "design", hist[1].SHA)
	if err != nil {
		t.Fatal(err)
	}
	var plus, minus int
	for _, l := range diff {
		switch l.Op {
		case "+":
			plus++
		case "-":
			minus++
		}
	}
	if plus == 0 || minus == 0 {
		t.Fatalf("diff %+v", diff)
	}
	// Home page.
	if _, err := s.Set(ctx, erin, SetIn{Space: SharedSpace, Path: "", Body: str("Welcome")}); err != nil {
		t.Fatal(err)
	}
	h, err := s.Get(ctx, SharedSpace, "/", false)
	if err != nil || !h.Exists || h.Title != "Home" {
		t.Fatalf("home %+v %v", h, err)
	}
}

func TestCleanPath(t *testing.T) {
	for in, want := range map[string]string{"/A/B c/": "a/b-c", "x.md": "x", "": ""} {
		if got, err := CleanPath(in); err != nil || got != want {
			t.Errorf("%q: %q %v", in, got, err)
		}
	}
	for _, bad := range []string{"../x", "a//b", "-a", "a/" + strings.Repeat("x", 70), "_home/x"} {
		if _, err := CleanPath(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
}
