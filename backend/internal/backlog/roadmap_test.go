package backlog

import (
	"strings"
	"testing"
)

func TestRoadmapEntriesLinksAndProgress(t *testing.T) {
	s, repo, _, ctx := newService(t)
	title, sec, target := "Fillets and shells", "G3 Robust modelling", "0.9"
	row, err := s.RoadmapSet(ctx, erin, "examplecad", "", RoadmapSetIn{Create: true, Title: &title, Section: &sec, Target: &target})
	if err != nil {
		t.Fatal(err)
	}
	if row.Front.Slug != "fillets-and-shells" || row.Front.State != "planned" || row.Front.Rank == "" {
		t.Fatalf("front %+v", row.Front)
	}
	t2 := "Sketch solver"
	if _, err := s.RoadmapSet(ctx, erin, "examplecad", "solver", RoadmapSetIn{Create: true, Title: &t2}); err != nil {
		t.Fatal(err)
	}
	// File is in the data repo.
	head, _ := repo.Head(ctx)
	b, _, err := repo.ReadFile(ctx, head, "roadmap/examplecad/fillets-and-shells.md")
	if err != nil || !strings.Contains(string(b), "section: G3 Robust modelling") || !strings.Contains(string(b), "## Log") {
		t.Fatalf("file: %v\n%s", err, b)
	}
	// Bad slug on an item is refused; a good one links.
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", Roadmap: "nope"}); Code(err) != CodeBadRoadmap {
		t.Fatalf("want bad_roadmap, got %v", err)
	}
	a := ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Fillet A", Roadmap: "fillets-and-shells"}))
	ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Fillet B", Roadmap: "fillets-and-shells"}))
	ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Loose"}))
	done := "done"
	ok(s.Update(ctx, erin, "examplecad/"+a.ID, "", UpdateIn{State: &done}))
	v, err := s.Roadmap(ctx, "examplecad", "")
	if err != nil {
		t.Fatal(err)
	}
	if len(v.Entries) != 2 || v.Entries[0].Front.Slug != "fillets-and-shells" || v.NoEntry != 1 {
		t.Fatalf("view %+v", v)
	}
	p := v.Entries[0].Progress
	if p.Done != 1 || p.Total != 2 || p.Open != 1 {
		t.Fatalf("progress %+v", p)
	}
	if v.Sections[0] != "G3 Robust modelling" {
		t.Fatalf("sections %v", v.Sections)
	}
	// Query term.
	es, _, err := s.ListAll(ctx, ListIn{Project: "examplecad", Q: "roadmap:fillets-and-shells", All: true})
	if err != nil || len(es) != 2 {
		t.Fatalf("roadmap: query got %d, %v", len(es), err)
	}
	// Reorder, then finish: leaves the open list, shows in done.
	if _, err := s.RoadmapSet(ctx, erin, "examplecad", "solver", RoadmapSetIn{RankBefore: "fillets-and-shells"}); err != nil {
		t.Fatal(err)
	}
	r2, err := s.RoadmapGet(ctx, "examplecad", "fillets-and-shells")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.RoadmapSetState(ctx, erin, "examplecad", "fillets-and-shells", "stale", "done", ""); Code(err) != CodeStale {
		t.Fatalf("want stale, got %v", err)
	}
	if _, err := s.RoadmapSetState(ctx, erin, "examplecad", "fillets-and-shells", r2.SHA, "done", "shipped"); err != nil {
		t.Fatal(err)
	}
	v, _ = s.Roadmap(ctx, "examplecad", "")
	if len(v.Entries) != 1 || v.Entries[0].Front.Slug != "solver" {
		t.Fatalf("open after done: %+v", v.Entries)
	}
	v, _ = s.Roadmap(ctx, "examplecad", "done")
	if len(v.Entries) != 1 || v.Entries[0].Front.DoneAt == "" || len(v.Entries[0].Log) != 2 {
		t.Fatalf("done list: %+v", v.Entries)
	}
	// A cold reload reads the same entries back from git.
	s.Reload()
	v, _ = s.Roadmap(ctx, "examplecad", "all")
	if len(v.Entries) != 2 || v.Entries[0].Front.Slug != "solver" {
		t.Fatalf("after reload: %+v", v.Entries)
	}
}

func TestWholeDittoRoadmap(t *testing.T) {
	s, repo, _, ctx := newService(t)
	gt := "One app shell"
	if _, err := s.RoadmapSet(ctx, erin, GlobalRoadmap, "shell", RoadmapSetIn{Create: true, Title: &gt}); err != nil {
		t.Fatal(err)
	}
	head, _ := repo.Head(ctx)
	if _, _, err := repo.ReadFile(ctx, head, "roadmap/_ditto/shell.md"); err != nil {
		t.Fatal(err)
	}
	pt, parent, bad := "CAD shell", "shell", "nope"
	if _, err := s.RoadmapSet(ctx, erin, "examplecad", "cad-shell", RoadmapSetIn{Create: true, Title: &pt, Parent: &bad}); Code(err) != CodeBadRoadmap {
		t.Fatalf("want bad_roadmap, got %v", err)
	}
	if _, err := s.RoadmapSet(ctx, erin, "examplecad", "cad-shell", RoadmapSetIn{Create: true, Title: &pt, Parent: &parent}); err != nil {
		t.Fatal(err)
	}
	a := ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "via entry", Roadmap: "cad-shell"}))
	ok(s.Create(ctx, erin, CreateIn{Project: "examplecode", Title: "direct", Roadmap: "ditto/shell"}))
	done := "done"
	ok(s.Update(ctx, erin, "examplecad/"+a.ID, "", UpdateIn{State: &done}))
	row, err := s.RoadmapGet(ctx, GlobalRoadmap, "shell")
	if err != nil {
		t.Fatal(err)
	}
	if row.Progress.Total != 2 || row.Progress.Done != 1 || len(row.Children) != 1 {
		t.Fatalf("global progress %+v children %d", row.Progress, len(row.Children))
	}
	s.Reload()
	if row, _ = s.RoadmapGet(ctx, GlobalRoadmap, "shell"); row == nil || row.Progress.Total != 2 {
		t.Fatalf("after reload %+v", row)
	}
}
