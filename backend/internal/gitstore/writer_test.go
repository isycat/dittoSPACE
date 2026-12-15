package gitstore

import (
	"context"
	"errors"
	"fmt"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
)

var erin = Actor{ID: "erin"}
var coord = Actor{ID: "cad-coord", Agent: true, Runtime: "claude-1", Wake: "w_1"}

func newTestWriter(t *testing.T) (*Writer, *LocalRepo, context.Context) {
	t.Helper()
	repo, err := InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	w := &Writer{Remote: repo}
	w.Start(ctx)
	return w, repo, ctx
}

func create(t *testing.T, ctx context.Context, w *Writer, id string) Result {
	t.Helper()
	res, err := w.Submit(ctx, Request{Project: "examplecad", ID: id, By: erin,
		Op: Create{Meta: Meta{Kind: "bug", Title: "Item " + id, State: "backlog", Priority: "P2"}, Body: "Body of " + id}})
	if err != nil {
		t.Fatal(err)
	}
	return res
}

func ptr(s string) *string { return &s }

func TestCreateAndCommitMetadata(t *testing.T) {
	w, repo, ctx := newTestWriter(t)
	res := create(t, ctx, w, "CAD-1")
	it, sha, err := w.Get(ctx, "examplecad", "CAD-1")
	if err != nil || sha != res.BlobSHA {
		t.Fatal(err, sha, res)
	}
	if m := it.Meta(); m.Reporter != "erin" || m.Created == "" || it.Log[0].ID != "c0" {
		t.Fatalf("%+v %+v", m, it.Log)
	}
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", Op: Create{}, By: erin}); err == nil {
		t.Fatal("second create must fail")
	}
	res2, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: res.BlobSHA, Op: SetState{State: "ready"}, By: coord})
	if err != nil {
		t.Fatal(err)
	}
	msg, _ := repo.git(ctx, nil, nil, "log", "-1", "--format=%an <%ae>%n%B", res2.Commit)
	for _, want := range []string{"cad-coord <cad-coord@agents.dittospace>", "CAD-1: state → ready", "DittoSpace-Actor: agent:cad-coord runtime:claude-1 wake:w_1"} {
		if !strings.Contains(msg, want) {
			t.Errorf("commit message missing %q:\n%s", want, msg)
		}
	}
	it, _, _ = w.Get(ctx, "examplecad", "CAD-1")
	if !strings.Contains(it.Log[0].Text, "cad-coord (agent via claude-1, wake w_1) · state backlog → ready") {
		t.Fatal(it.Log[0].Text)
	}
}

func TestNotFoundAndInvalid(t *testing.T) {
	w, _, ctx := newTestWriter(t)
	res := create(t, ctx, w, "CAD-1")
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-9", Op: SetState{State: "ready"}, By: erin}); !errors.Is(err, ErrNotFound) {
		t.Fatal(err)
	}
	var inv *ErrInvalid
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: res.BlobSHA, Op: SetState{State: "nope"}, By: erin}); !errors.As(err, &inv) {
		t.Fatal(err)
	}
}

// Proof 6, writer half: 20 concurrent writes on different items.
func TestConcurrentWritesDifferentItems(t *testing.T) {
	w, repo, ctx := newTestWriter(t)
	shas := map[string]string{}
	for i := 0; i < 20; i++ {
		id := fmt.Sprintf("CAD-%d", i)
		shas[id] = create(t, ctx, w, id).BlobSHA
	}
	before, _ := repo.Head(ctx)
	var wg sync.WaitGroup
	errs := make(chan error, 20)
	for id, sha := range shas {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := w.Submit(ctx, Request{Project: "examplecad", ID: id, BaseSHA: sha, Op: SetState{State: "in_progress"}, By: coord})
			errs <- err
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	for id := range shas {
		it, _, _ := w.Get(ctx, "examplecad", id)
		if it.Meta().State != "in_progress" {
			t.Fatalf("%s lost its update", id)
		}
	}
	n, _ := repo.git(ctx, nil, nil, "rev-list", "--count", before+"..main")
	t.Logf("20 concurrent writes landed in %s commit(s)", strings.TrimSpace(n))
}

// Proof 6: 5 writes on one item from the same stale base, each touching a
// different field, all merge; 2 writes setting the same field: one wins,
// the other gets stale_sha with the current value.
func TestStaleBaseMergesAndConflicts(t *testing.T) {
	w, _, ctx := newTestWriter(t)
	base := create(t, ctx, w, "CAD-1").BlobSHA
	ops := []Op{
		SetState{State: "ready"},
		SetFields{Title: ptr("New title")},
		SetFields{Priority: ptr("P0")},
		Assign{Add: []string{"cad-coord"}},
		Comment{Text: "looks good"},
	}
	// Move the item on first so every write is from a stale base.
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: base, Op: SetFields{Area: ptr("kernel")}, By: erin}); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for _, op := range ops {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: base, Op: op, By: coord}); err != nil {
				t.Errorf("%T: %v", op, err)
			}
		}()
	}
	wg.Wait()
	it, cur, _ := w.Get(ctx, "examplecad", "CAD-1")
	m := it.Meta()
	if m.State != "ready" || m.Title != "New title" || m.Priority != "P0" || m.Area != "kernel" || len(m.Assignees) != 1 || !strings.Contains(string(it.Render()), "> looks good") {
		t.Fatalf("merge lost something: %+v", m)
	}

	// Two conflicting writes on the same field from the same base.
	results := make([]error, 2)
	for i, st := range []string{"blocked", "review"} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, results[i] = w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: cur, Op: SetState{State: st}, By: coord})
		}()
	}
	wg.Wait()
	var stale *StaleError
	ok, bad := 0, 0
	for _, err := range results {
		switch {
		case err == nil:
			ok++
		case errors.As(err, &stale):
			bad++
		default:
			t.Fatal(err)
		}
	}
	if ok != 1 || bad != 1 {
		t.Fatalf("want one win and one stale_sha, got %v", results)
	}
	it, now, _ := w.Get(ctx, "examplecad", "CAD-1")
	if stale.Field != "state" || stale.Current != it.Meta().State || stale.CurrentSHA != now {
		t.Fatalf("stale error does not carry the current value and sha: %+v (state %s, sha %s)", stale, it.Meta().State, now)
	}
	// Body is strict: an unknown base or any body change is stale.
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: strings.Repeat("0", 40), Op: SetState{State: "done"}, By: coord}); !errors.As(err, &stale) {
		t.Fatal(err)
	}
}

// racyRemote pushes an outside commit just before the writer's commit, the
// first n times: the writer must re-read and re-apply, never fail.
type racyRemote struct {
	*LocalRepo
	mu sync.Mutex
	n  int
}

func (r *racyRemote) Commit(ctx context.Context, c CommitRequest) (CommitResult, error) {
	r.mu.Lock()
	if r.n > 0 {
		r.n--
		head, _ := r.LocalRepo.Head(ctx)
		path := fmt.Sprintf("notes/outside-%d.md", r.n)
		if _, err := r.LocalRepo.Commit(ctx, CommitRequest{Parent: head, Files: []FileChange{{Path: path, Content: []byte("x\n")}}, Message: "outside", AuthorName: "someone", AuthorEmail: "s@x"}); err != nil {
			panic(err)
		}
	}
	r.mu.Unlock()
	return r.LocalRepo.Commit(ctx, c)
}

func TestRefMovedIsRetried(t *testing.T) {
	repo, _ := InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	rr := &racyRemote{LocalRepo: repo}
	w := &Writer{Remote: rr}
	w.Start(ctx)
	sha := create(t, ctx, w, "CAD-1").BlobSHA
	rr.n = 2
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: sha, Op: SetState{State: "ready"}, By: erin}); err != nil {
		t.Fatalf("2 ref moves must be retried: %v", err)
	}
	rr.n = 10
	if _, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", Op: Comment{Text: "x"}, By: erin}); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("after 3 retries the write must be unavailable, got %v", err)
	}
}

func TestQueueCap(t *testing.T) {
	repo, _ := InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	w := &Writer{Remote: repo, QueueCap: 2}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	w.Start(ctx)
	block := make(chan struct{})
	w.AfterCommit = func() error { <-block; return nil }
	go w.Submit(ctx, Request{Project: "p", ID: "X-1", Op: Create{Meta: Meta{Title: "a"}}, By: erin})
	time.Sleep(200 * time.Millisecond) // the writer is now inside that commit
	go w.Submit(ctx, Request{Project: "p", ID: "X-2", Op: Create{Meta: Meta{Title: "b"}}, By: erin})
	go w.Submit(ctx, Request{Project: "p", ID: "X-3", Op: Create{Meta: Meta{Title: "c"}}, By: erin})
	time.Sleep(100 * time.Millisecond)
	if _, err := w.Submit(ctx, Request{Project: "p", ID: "X-4", Op: Create{Meta: Meta{Title: "d"}}, By: erin}); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("want unavailable, got %v", err)
	}
	close(block)
}

// Proof 6: p95 < 3 s per write at queue depth 1 (local bare repo; GitHub
// latency is measured separately against a real repo).
func TestLatencyDepthOne(t *testing.T) {
	w, _, ctx := newTestWriter(t)
	sha := create(t, ctx, w, "CAD-1").BlobSHA
	var d []time.Duration
	for i := 0; i < 40; i++ {
		start := time.Now()
		res, err := w.Submit(ctx, Request{Project: "examplecad", ID: "CAD-1", BaseSHA: sha, Op: SetFields{Area: ptr(fmt.Sprint("a", i))}, By: erin})
		if err != nil {
			t.Fatal(err)
		}
		sha = res.BlobSHA
		d = append(d, time.Since(start))
	}
	sort.Slice(d, func(i, j int) bool { return d[i] < d[j] })
	p95 := d[len(d)*95/100]
	t.Logf("local p95 %v", p95)
	if p95 > 3*time.Second {
		t.Fatal("p95 over 3 s")
	}
}
