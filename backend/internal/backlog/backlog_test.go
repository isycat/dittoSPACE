package backlog

import (
	"context"
	"errors"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

var (
	erin  = gitstore.Actor{ID: "erin"}
	coord = gitstore.Actor{ID: "cad-coord", Agent: true, Runtime: "claude-1", Wake: "w_1"}
	code  = gitstore.Actor{ID: "code-coord", Agent: true, Runtime: "claude-1"}
)

type dir struct{}

func (dir) Kind(id string) string {
	switch id {
	case "erin", "bob":
		return "member"
	case "cad-coord", "code-coord":
		return "coordinator"
	}
	return ""
}
func (dir) ProjectAgents(p string) []string {
	if p == "examplecad" {
		return []string{"cad-coord"}
	}
	return nil
}

type rec struct {
	mu  sync.Mutex
	evs []Event
}

func (r *rec) Emit(_ context.Context, ev Event) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.evs = append(r.evs, ev)
	return nil
}
func (r *rec) types() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []string
	for _, e := range r.evs {
		out = append(out, e.Type+":"+strings.Join(e.Targets, ","))
	}
	return out
}
func (r *rec) reset() { r.mu.Lock(); r.evs = nil; r.mu.Unlock() }

const projectsYAML = `projects:
  - key: CAD
    id: examplecad
    name: exampleCAD
    id_prefixes:
      - {prefix: CAD}
      - {prefix: KB, name: kernel blends}
  - key: IDE
    id: examplecode
    name: exampleCODE
`

const tagsYAML = DefaultTagsYAML + `projects:
  examplecad:
    priority: {values: [P0, P1, P2, P3], default: P2}
`

func newService(t *testing.T, extra ...gitstore.FileChange) (*Service, *gitstore.LocalRepo, *rec, context.Context) {
	t.Helper()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	files := append([]gitstore.FileChange{
		{Path: "config/projects.yaml", Content: []byte(projectsYAML)},
		{Path: "config/tags.yaml", Content: []byte(tagsYAML)},
	}, extra...)
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{Files: files, Message: "seed", AuthorName: "erin", AuthorEmail: "e@x"}); err != nil {
		t.Fatal(err)
	}
	clock := time.Date(2026, 12, 15, 13, 0, 0, 0, time.UTC)
	var mu sync.Mutex
	w := &gitstore.Writer{Remote: repo, Now: func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		clock = clock.Add(time.Second)
		return clock
	}}
	w.Start(ctx)
	ev := &rec{}
	return New(w, dir{}, ev), repo, ev, ctx
}

func ok(e *Entry, err error) *Entry {
	if err != nil {
		panic(err)
	}
	return e
}

func ids(es []*Entry) string {
	var out []string
	for _, e := range es {
		out = append(out, e.ID)
	}
	return strings.Join(out, " ")
}

func TestCreateIDsPrefixesAndFile(t *testing.T) {
	s, repo, ev, ctx := newService(t)
	a := ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Kind: "bug", Title: "Fillet fails", Body: "Repro: bracket-07.",
		EnumTags: map[string]any{"model": "opus", "risk": []any{"pc", "kernel"}}, Tags: []string{"fillet"}, Assignees: []string{"erin", "cad-coord"}}))
	if a.ID != "CAD-1" || a.Priority() != "P2" || a.Meta.Rank == "" {
		t.Fatalf("got %s prio %s rank %q", a.ID, a.Priority(), a.Meta.Rank)
	}
	b := ok(s.Create(ctx, coord, CreateIn{Project: "CAD", Title: "Blend kernel", Prefix: "KB", Priority: "P0"}))
	c := ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "Second"}))
	if b.ID != "KB-1" || c.ID != "CAD-2" || c.Meta.Rank <= a.Meta.Rank {
		t.Fatalf("ids %s %s ranks %s %s", b.ID, c.ID, a.Meta.Rank, c.Meta.Rank)
	}
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", Prefix: "IDE"}); Code(err) != CodeInvalid {
		t.Fatalf("foreign prefix: %v", err)
	}
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", Priority: "P4"}); Code(err) != CodeBadEnum {
		t.Fatalf("P4 is not in examplecad's override: %v", err)
	}
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", EnumTags: map[string]any{"colour": "red"}}); Code(err) != CodeBadEnum {
		t.Fatalf("unknown enum key: %v", err)
	}
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", Tags: []string{"Bad Tag"}}); Code(err) != CodeInvalid {
		t.Fatalf("bad tag: %v", err)
	}
	if _, err := s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "x", Assignees: []string{"nobody"}}); Code(err) != CodeInvalid {
		t.Fatalf("unknown assignee: %v", err)
	}

	head, _ := repo.Head(ctx)
	raw, _, err := repo.ReadFile(ctx, head, "items/examplecad/CAD-1.md")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"id: CAD-1\n", "enum_tags:\n", "priority: P2", "model: opus", "risk:\n", "- kernel\n", "tags:\n", "- fillet\n",
		"assignees:\n", "- cad-coord\n", "Repro: bracket-07.\n\n## Log\n- c0 · 2026-12-15T13:00:01Z · erin · created"} {
		if !strings.Contains(string(raw), want) {
			t.Errorf("file lacks %q:\n%s", want, raw)
		}
	}
	// risk kept in schema order (kernel before pc), the area-less keys left out.
	if strings.Index(string(raw), "- kernel") > strings.Index(string(raw), "- pc") || strings.Contains(string(raw), "area:") {
		t.Errorf("enum order or empty keys wrong:\n%s", raw)
	}
	got := ev.types()
	// CAD-1 by erin wakes the project agent and the assigned agent; KB-1 by
	// cad-coord wakes nobody (its own create); CAD-2 by erin wakes cad-coord.
	if g := strings.Join(got, " "); g != "item.created:cad-coord item.assigned:cad-coord item.created:cad-coord" {
		t.Fatalf("events %q", g)
	}
}

func seed(t *testing.T, s *Service, ctx context.Context) {
	t.Helper()
	for _, in := range []CreateIn{
		{Project: "examplecad", Title: "Fillet coplanar faces", Priority: "P1", Tags: []string{"fillet", "buggy"}, EnumTags: map[string]any{"model": "opus", "risk": "kernel"}, Assignees: []string{"cad-coord"}, Area: "kernel/fillet"},
		{Project: "examplecad", Title: "Shell thin walls", Priority: "P0", EnumTags: map[string]any{"model": "sonnet"}, Tags: []string{"shell"}, Assignees: []string{"erin"}},
		{Project: "examplecad", Title: "Docs for fillet", Priority: "P3", Tags: []string{"fillet", "docs"}, EnumTags: map[string]any{"model": "haiku"}},
		{Project: "examplecad", Title: "Kernel blend", Prefix: "KB", Priority: "P1", EnumTags: map[string]any{"model": "opus"}, Area: "kernel"},
		{Project: "examplecode", Title: "IDE row", Assignees: []string{"cad-coord"}},
	} {
		ok(s.Create(ctx, erin, in))
	}
}

func TestListFilters(t *testing.T) {
	s, _, _, ctx := newService(t)
	seed(t, s, ctx)
	list := func(in ListIn) string {
		t.Helper()
		in.Me = "erin"
		es, head, err := s.List(ctx, in)
		if err != nil {
			t.Fatal(err)
		}
		if head == "" {
			t.Fatal("no head")
		}
		return ids(es)
	}
	cases := []struct {
		in   ListIn
		want string
	}{
		{ListIn{Project: "examplecad"}, "CAD-2 CAD-1 KB-1 CAD-3"}, // priority, then rank (creation order)
		{ListIn{Project: "examplecad", Q: "priority:P0..P1"}, "CAD-2 CAD-1 KB-1"},
		{ListIn{Project: "examplecad", Q: "priority:P0..P1 model:opus"}, "CAD-1 KB-1"},
		{ListIn{Project: "examplecad", Q: "tag:fillet -tag:buggy"}, "CAD-3"},
		{ListIn{Project: "examplecad", Q: "risk:kernel"}, "CAD-1"},
		{ListIn{Project: "examplecad", Q: "area:kernel"}, "CAD-1 KB-1"},
		{ListIn{Project: "examplecad", Q: "prefix:KB"}, "KB-1"},
		{ListIn{Project: "examplecad", Q: "is:unassigned"}, "KB-1 CAD-3"},
		{ListIn{Project: "examplecad", Q: "assignee:me"}, "CAD-2"},
		{ListIn{Project: "examplecad", Q: "coplanar"}, "CAD-1"},
		{ListIn{Project: "examplecad", Q: `"thin walls"`}, "CAD-2"},
		{ListIn{Project: "examplecad", Priority: "P3"}, "CAD-3"},
		{ListIn{Project: "examplecad", Enum: map[string]any{"model": []any{"opus", "haiku"}}}, "CAD-1 KB-1 CAD-3"},
		{ListIn{Project: "examplecad", TagsAll: []string{"fillet", "docs"}}, "CAD-3"},
		{ListIn{Project: "examplecad", TagsAny: []string{"shell", "docs"}}, "CAD-2 CAD-3"},
		{ListIn{Project: "examplecad", Q: "sort:id"}, "CAD-1 CAD-2 CAD-3 KB-1"},
		{ListIn{Project: "examplecad", Limit: 2}, "CAD-2 CAD-1"},
		{ListIn{Assignee: "cad-coord"}, "CAD-1 IDE-1"}, // across projects
		{ListIn{}, "CAD-2"}, // no project: mine
	}
	for _, c := range cases {
		if got := list(c.in); got != c.want {
			t.Errorf("%+v: got %q want %q", c.in, got, c.want)
		}
	}
	for _, bad := range []string{"priority:P9", "colour:red", "is:weird", "sort:size", "-word"} {
		if _, _, err := s.List(ctx, ListIn{Project: "examplecad", Q: bad}); err == nil {
			t.Errorf("%s: want an error", bad)
		}
	}
	if _, _, err := s.List(ctx, ListIn{Project: "examplecad", Q: "model:gpt"}); Code(err) != CodeBadEnum {
		t.Errorf("bad enum value: %v", err)
	}
}

func TestUpdateFieldsRankDepsAndState(t *testing.T) {
	s, _, ev, ctx := newService(t)
	seed(t, s, ctx)
	ev.reset()
	c1 := ok(s.Get(ctx, "CAD-1"))
	state := "in_progress"
	thread := "Remove fillet refusals"
	up := ok(s.Update(ctx, erin, "examplecad/CAD-1", c1.SHA, UpdateIn{State: &state, StateNote: "go", Thread: &thread,
		EnumTags: map[string]any{"model": "fable", "risk": nil, "delivery": "pushed"}, TagsAdd: []string{"p1-push"}, TagsRemove: []string{"buggy"},
		AssignAdd: []string{"code-coord"}, DepsAdd: []string{"KB-1"}}))
	if up.Meta.State != "in_progress" || up.Meta.Thread != thread || slices.Contains(up.Meta.Tags, "buggy") ||
		!slices.Equal(up.EnumValues("model"), []string{"fable"}) || up.EnumValues("risk") != nil || up.EnumValues("delivery")[0] != "pushed" {
		t.Fatalf("update: %+v", up.Meta)
	}
	if w := s.WaitingOn(up); !slices.Equal(w, []string{"KB-1"}) {
		t.Fatalf("waiting on %v", w)
	}
	kb := ok(s.Get(ctx, "KB-1"))
	if b := s.Blocks(ctx, kb); !slices.Equal(b, []string{"CAD-1"}) {
		t.Fatalf("blocks %v", b)
	}
	got := strings.Join(ev.types(), " ")
	if got != "item.assigned:code-coord item.state_changed:cad-coord,code-coord" {
		t.Fatalf("events %q", got)
	}
	es, _, _ := s.List(ctx, ListIn{Project: "examplecad", Q: "is:waiting"})
	if ids(es) != "CAD-1" {
		t.Fatalf("is:waiting %q", ids(es))
	}
	done := "done"
	ok(s.Update(ctx, erin, "KB-1", "", UpdateIn{State: &done}))
	if w := s.WaitingOn(ok(s.Get(ctx, "CAD-1"))); len(w) != 0 {
		t.Fatalf("still waiting on %v", w)
	}
	// Done items drop out of the default list but show with state:done.
	es, _, _ = s.List(ctx, ListIn{Project: "examplecad", Q: "state:done"})
	if ids(es) != "KB-1" {
		t.Fatalf("state:done %q", ids(es))
	}

	// Rank: move CAD-3 (P3) before CAD-1 among ranks, then set it P1 so it sorts first in P1.
	ok(s.Update(ctx, erin, "CAD-3", "", UpdateIn{RankBefore: "CAD-1", Priority: "P1"}))
	es, _, _ = s.List(ctx, ListIn{Project: "examplecad"})
	if ids(es) != "CAD-2 CAD-3 CAD-1" {
		t.Fatalf("after rank: %q", ids(es))
	}
	ok(s.Update(ctx, erin, "CAD-3", "", UpdateIn{RankAfter: "CAD-1"}))
	es, _, _ = s.List(ctx, ListIn{Project: "examplecad"})
	if ids(es) != "CAD-2 CAD-1 CAD-3" {
		t.Fatalf("after rank_after: %q", ids(es))
	}

	// Stale: a priority write from an old sha after priority changed.
	old := ok(s.Get(ctx, "CAD-2")).SHA
	ok(s.Update(ctx, erin, "CAD-2", old, UpdateIn{Priority: "P1"}))
	if _, err := s.Update(ctx, coord, "CAD-2", old, UpdateIn{Priority: "P3"}); Code(err) != CodeStale {
		t.Fatalf("want stale_sha, got %v", err)
	}
	// ...but a different field from the same old sha merges.
	model := map[string]any{"model": "opus"}
	if _, err := s.Update(ctx, coord, "CAD-2", old, UpdateIn{EnumTags: model}); err != nil {
		t.Fatalf("merge: %v", err)
	}
	if _, err := s.Update(ctx, erin, "CAD-2", "", UpdateIn{DepsAdd: []string{"CAD-2"}}); Code(err) != CodeInvalid {
		t.Fatalf("self dep: %v", err)
	}
	if _, err := s.Update(ctx, erin, "CAD-2", "", UpdateIn{}); Code(err) != CodeInvalid {
		t.Fatalf("empty update: %v", err)
	}
}

func TestCommentReactAndApproval(t *testing.T) {
	s, repo, ev, ctx := newService(t)
	seed(t, s, ctx)
	ev.reset()
	_, cid, err := s.Comment(ctx, coord, "CAD-1", "Plan: merge coplanar pairs first.\nOK to go?")
	if err != nil {
		t.Fatal(err)
	}
	if got := ev.types(); len(got) != 0 {
		t.Fatalf("own comment on own item woke someone: %v", got) // cad-coord is the only agent assignee
	}
	// An agent reacting is social only: no approval, no event, no log line.
	_, r, err := s.React(ctx, code, "CAD-1", cid, "👀", true)
	if err != nil || !slices.Equal(r["eyes"], []string{"code-coord"}) {
		t.Fatal(err, r)
	}
	_, _, _ = s.React(ctx, code, "CAD-1", cid, "+1", true)
	if len(ev.types()) != 0 {
		t.Fatalf("agent 👍 emitted %v", ev.types())
	}
	// A member's 👍 is an approval.
	e, r, err := s.React(ctx, erin, "CAD-1", cid, "👍", true)
	if err != nil || !slices.Equal(r["+1"], []string{"code-coord", "erin"}) {
		t.Fatal(err, r)
	}
	if got := strings.Join(ev.types(), " "); got != "item.approved:cad-coord" {
		t.Fatalf("approval events %q", got)
	}
	ap := e.Approvals(func(id string) bool { return dir{}.Kind(id) == "member" })
	if len(ap) != 1 || ap[0].By != "erin" || ap[0].Target != cid || ap[0].Emoji != "+1" || ap[0].At == "" {
		t.Fatalf("approvals %+v", ap)
	}
	if l := e.Log()[0]; l.What != "approved (👍) comment "+cid || l.ActorID != "erin" {
		t.Fatalf("log %+v", l)
	}
	// Reacting again is a no-op; removing withdraws.
	ev.reset()
	_, _, _ = s.React(ctx, erin, "CAD-1", cid, "+1", true)
	if len(ev.types()) != 0 {
		t.Fatal("repeat 👍 emitted")
	}
	_, r, _ = s.React(ctx, erin, "CAD-1", cid, "+1", false)
	if got := strings.Join(ev.types(), " "); got != "item.approval_withdrawn:cad-coord" || slices.Contains(r["+1"], "erin") {
		t.Fatalf("withdraw %q %v", got, r)
	}
	// 👎 on the body is a decline.
	ev.reset()
	e, _, _ = s.React(ctx, erin, "CAD-1", "body", "-1", true)
	if got := strings.Join(ev.types(), " "); got != "item.declined:cad-coord" {
		t.Fatalf("decline %q", got)
	}
	if _, _, err := s.React(ctx, erin, "CAD-1", "c99", "+1", true); Code(err) != CodeInvalid {
		t.Fatalf("missing target: %v", err)
	}
	if _, _, err := s.React(ctx, erin, "CAD-1", "body", "nope", true); Code(err) != CodeInvalid {
		t.Fatalf("bad emoji: %v", err)
	}
	// Removing every reaction drops the reactions key; the file stays clean.
	_, _, _ = s.React(ctx, erin, "CAD-1", "body", "-1", false)
	_, _, _ = s.React(ctx, code, "CAD-1", cid, "eyes", false)
	_, _, _ = s.React(ctx, code, "CAD-1", cid, "+1", false)
	head, _ := repo.Head(ctx)
	raw, _, _ := repo.ReadFile(ctx, head, "items/examplecad/CAD-1.md")
	if strings.Contains(string(raw), "reactions") {
		t.Fatalf("empty reactions kept:\n%s", raw)
	}
	if !strings.Contains(string(raw), "comment\n  > Plan: merge coplanar pairs first.\n  > OK to go?") {
		t.Fatalf("comment block:\n%s", raw)
	}
	// A comment by a member wakes the agent assignee.
	ev.reset()
	_, _, _ = s.Comment(ctx, erin, "CAD-1", "Go ahead.")
	if got := strings.Join(ev.types(), " "); got != "item.commented:cad-coord" {
		t.Fatalf("comment events %q", got)
	}
}

func TestOutsideEditsAndInvalidItems(t *testing.T) {
	bad := gitstore.FileChange{Path: "items/examplecad/CAD-7.md", Content: []byte("---\nid: CAD-7\ntitle: [unclosed\n---\nbody\n")}
	legacy := gitstore.FileChange{Path: "items/examplecad/CAD-9.md", Content: []byte("---\nid: CAD-9\nkind: task\nproject: examplecad\ntitle: Legacy priority key\nstate: ready\npriority: P0\nmood: sunny\n---\nOld body.\n\n## Log\n- c0 · 2026-11-30T09:12:00Z · erin · created\n")}
	s, repo, _, ctx := newService(t, bad, legacy)
	es, _, err := s.List(ctx, ListIn{Project: "examplecad", Q: "is:invalid"})
	if err != nil || ids(es) != "CAD-7" || es[0].Invalid == "" {
		t.Fatalf("invalid row: %v %q", err, ids(es))
	}
	l := ok(s.Get(ctx, "CAD-9"))
	if l.Priority() != "P0" {
		t.Fatalf("legacy priority %q", l.Priority())
	}
	// Next id continues after the highest number in git, not from 1.
	n := ok(s.Create(ctx, erin, CreateIn{Project: "examplecad", Title: "New"}))
	if n.ID != "CAD-10" {
		t.Fatalf("next id %s", n.ID)
	}
	// An outside push: Reload picks it up.
	head, _ := repo.Head(ctx)
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: "outside", AuthorName: "x", AuthorEmail: "x@x",
		Files: []gitstore.FileChange{{Path: "items/examplecad/CAD-20.md", Content: []byte("---\nid: CAD-20\nkind: task\nproject: examplecad\ntitle: From github.com\nstate: ready\n---\n")}}}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Get(ctx, "CAD-20"); Code(err) != CodeNotFound {
		t.Fatalf("before reload: %v", err)
	}
	s.Reload()
	ok(s.Get(ctx, "CAD-20"))
	// Unknown keys from manual edits survive our writes.
	ok(s.Update(ctx, erin, "CAD-9", "", UpdateIn{Priority: "P1"}))
	head, _ = repo.Head(ctx)
	raw, _, _ := repo.ReadFile(ctx, head, "items/examplecad/CAD-9.md")
	if !strings.Contains(string(raw), "mood: sunny") || !strings.Contains(string(raw), "priority: P1") {
		t.Fatalf("raw:\n%s", raw)
	}
	if ok(s.Get(ctx, "CAD-9")).Priority() != "P1" {
		t.Fatal("enum priority should win over the legacy key")
	}
	if _, err := s.Get(ctx, "nope/CAD-1"); !errors.Is(err, err) || Code(err) != CodeNotFound {
		t.Fatal(err)
	}
}

func TestAmbiguousBareID(t *testing.T) {
	s, _, _, ctx := newService(t,
		gitstore.FileChange{Path: "items/examplecad/X-1.md", Content: []byte("---\nid: X-1\nproject: examplecad\ntitle: a\nstate: ready\n---\n")},
		gitstore.FileChange{Path: "items/examplecode/X-1.md", Content: []byte("---\nid: X-1\nproject: examplecode\ntitle: b\nstate: ready\n---\n")})
	if _, err := s.Get(ctx, "X-1"); Code(err) != CodeInvalid {
		t.Fatalf("want ambiguous, got %v", err)
	}
	if e := ok(s.Get(ctx, "IDE/X-1")); e.Project != "examplecode" {
		t.Fatal(e.Project)
	}
}

func TestRankBetween(t *testing.T) {
	cases := [][2]string{{"", ""}, {"", "1"}, {"0", "1"}, {"i", "j"}, {"i", "i1"}, {"az", "b"}, {"zz", ""}, {"", "001"}}
	for _, c := range cases {
		r := RankBetween(c[0], c[1])
		if r <= c[0] || (c[1] != "" && r >= c[1]) {
			t.Errorf("between %q and %q: %q", c[0], c[1], r)
		}
	}
	rs := InitialRanks(500)
	if !slices.IsSorted(rs) || len(slices.Compact(slices.Clone(rs))) != 500 {
		t.Fatal("initial ranks not strictly increasing")
	}
	// Repeated insertion at the same spot keeps working.
	lo, hi := "a", "b"
	for i := 0; i < 200; i++ {
		m := RankBetween(lo, hi)
		if m <= lo || m >= hi {
			t.Fatalf("step %d: %q not between %q and %q", i, m, lo, hi)
		}
		hi = m
	}
}

func TestInitialRanksAndAppend(t *testing.T) {
	for _, n := range []int{1, 7, 607, 1236, 40000} {
		rs := InitialRanks(n)
		if !slices.IsSorted(rs) || len(slices.Compact(slices.Clone(rs))) != n || len(rs[n-1]) > 4 || len(rs[0]) != len(rs[n-1]) {
			t.Fatalf("n=%d: first %q last %q", n, rs[0], rs[n-1])
		}
	}
	r := InitialRanks(1236)[1235]
	for i := 0; i < 5000; i++ {
		next := RankAfter(r)
		if next <= r {
			t.Fatalf("%q after %q", next, r)
		}
		r = next
	}
	if len(r) != 3 {
		t.Fatalf("appends grew the rank to %q", r)
	}
}
