package indexsync

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Spec §12 proof 6: git writer under concurrent writes; index reconciliation.
// Runs once against the in-memory store and once against the Firestore
// emulator (skipped unless FIRESTORE_EMULATOR_HOST is set).

type testStore interface {
	Store
	writeCount() int64
	snapshot(t *testing.T, ctx context.Context) (head string, items map[string]ItemDoc, boards map[string][]BoardRow)
}

type memTS struct{ *MemStore }

func (m memTS) writeCount() int64 { return int64(m.WriteCount()) }
func (m memTS) snapshot(t *testing.T, ctx context.Context) (string, map[string]ItemDoc, map[string][]BoardRow) {
	m.mu.Lock()
	defer m.mu.Unlock()
	items := map[string]ItemDoc{}
	for k, v := range m.Items {
		items[k] = v
	}
	boards := map[string][]BoardRow{}
	for k, v := range m.Boards {
		boards[k] = v
	}
	return m.HeadSHA, items, boards
}

type fsTS struct{ *FirestoreStore }

func (f fsTS) writeCount() int64 { return f.Writes() }
func (f fsTS) snapshot(t *testing.T, ctx context.Context) (string, map[string]ItemDoc, map[string][]BoardRow) {
	t.Helper()
	head, err := f.Head(ctx)
	if err != nil {
		t.Fatal(err)
	}
	items := map[string]ItemDoc{}
	docs, err := f.Client.Collection("items").Documents(ctx).GetAll()
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range docs {
		var v ItemDoc
		if err := d.DataTo(&v); err != nil {
			t.Fatal(err)
		}
		items[d.Ref.ID] = v
	}
	boards := map[string][]BoardRow{}
	bdocs, err := f.Client.Collection("boards").Documents(ctx).GetAll()
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range bdocs {
		var b boardDoc
		if err := d.DataTo(&b); err != nil {
			t.Fatal(err)
		}
		boards[d.Ref.ID] = b.Rows
	}
	return head, items, boards
}

func TestProof6Memory(t *testing.T) { runProof6(t, memTS{NewMemStore()}) }

func TestProof6Firestore(t *testing.T) {
	if os.Getenv("FIRESTORE_EMULATOR_HOST") == "" {
		t.Skip("FIRESTORE_EMULATOR_HOST not set")
	}
	ctx := context.Background()
	project := fmt.Sprintf("demo-proof6-%d", time.Now().UnixNano())
	c, err := firestore.NewClient(ctx, project)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	runProof6(t, fsTS{&FirestoreStore{Client: c}})
}

type env struct {
	t     *testing.T
	ctx   context.Context
	repo  *gitstore.LocalRepo
	store testStore
	sync  *Sync
	w     *gitstore.Writer
	stopW context.CancelFunc
}

var (
	erin  = gitstore.Actor{ID: "erin"}
	coord = gitstore.Actor{ID: "cad-coord", Agent: true, Runtime: "claude-1"}
)

// boot is a (re)start of the backend: a fresh Sync with cold start, and a
// fresh writer, over the same repo and store.
func (e *env) boot(afterCommit func() error) {
	e.t.Helper()
	if e.stopW != nil {
		e.stopW()
	}
	e.sync = &Sync{Remote: e.repo, Store: e.store, Branch: "main"}
	if err := e.sync.ColdStart(e.ctx); err != nil {
		e.t.Fatal(err)
	}
	wctx, cancel := context.WithCancel(e.ctx)
	e.stopW = cancel
	e.w = &gitstore.Writer{Remote: e.repo, Index: e.sync, AfterCommit: afterCommit}
	e.w.Start(wctx)
}

func (e *env) submit(id, base string, op gitstore.Op, by gitstore.Actor) (gitstore.Result, error) {
	return e.w.Submit(e.ctx, gitstore.Request{Project: projectOf(id), ID: id, BaseSHA: base, Op: op, By: by})
}

func projectOf(id string) string {
	if strings.HasPrefix(id, "CODE-") {
		return "examplecode"
	}
	return "examplecad"
}

// outsidePush clones the bare repo, runs edit in the work tree, commits and
// pushes with plain git, like an edit on github.com. Returns before, after.
func (e *env) outsidePush(edit func(dir string)) (string, string) {
	e.t.Helper()
	dir := e.t.TempDir()
	run := func(args ...string) string {
		cmd := exec.Command("git", args...)
		cmd.Dir = dir
		cmd.Env = append(os.Environ(), "GIT_AUTHOR_NAME=web", "GIT_AUTHOR_EMAIL=web@x", "GIT_COMMITTER_NAME=web", "GIT_COMMITTER_EMAIL=web@x")
		out, err := cmd.CombinedOutput()
		if err != nil {
			e.t.Fatalf("git %v: %v %s", args, err, out)
		}
		return strings.TrimSpace(string(out))
	}
	run("clone", "-q", e.repo.Dir, ".")
	before := run("rev-parse", "HEAD")
	edit(dir)
	run("add", "-A")
	run("commit", "-q", "-m", "edit on the web")
	run("push", "-q", "origin", "HEAD:main")
	return before, run("rev-parse", "HEAD")
}

// checkConsistent: every item in git at head has an index doc with the same
// blob sha, board rows are exactly the open (or invalid) items, and the
// index head is the branch head.
func (e *env) checkConsistent(label string) {
	e.t.Helper()
	head, _ := e.repo.Head(e.ctx)
	ih, items, boards := e.store.snapshot(e.t, e.ctx)
	if ih != head {
		e.t.Fatalf("%s: index head %s, branch head %s", label, ih, head)
	}
	files, _ := e.repo.ListFiles(e.ctx, head, "items/")
	if len(files) != len(items) {
		e.t.Fatalf("%s: %d files in git, %d item docs", label, len(files), len(items))
	}
	want := map[string]map[string]bool{}
	for path, sha := range files {
		id, project, _ := itemPath(path)
		d, ok := items[DocKey(project, id)]
		if !ok || d.BlobSHA != sha {
			e.t.Fatalf("%s: %s doc blob %q, git %q", label, id, d.BlobSHA, sha)
		}
		b, _, _ := e.repo.ReadFile(e.ctx, head, path)
		row := BuildDoc(project, id, path, b, sha, head).Row
		if want[project] == nil {
			want[project] = map[string]bool{}
		}
		if row.Open() || row.Invalid != "" {
			want[project][id] = true
		}
	}
	for project, rows := range boards {
		if len(rows) != len(want[project]) {
			e.t.Fatalf("%s: board %s has %d rows, want %d", label, project, len(rows), len(want[project]))
		}
		for _, r := range rows {
			if !want[project][r.ID] {
				e.t.Fatalf("%s: board %s has unexpected row %s", label, project, r.ID)
			}
			if d := items[r.ID]; d.Row.Title != "" && d.Front["title"] != nil && r.Title != d.Front["title"] {
				e.t.Fatalf("%s: board row title %q, item doc %q", label, r.Title, d.Front["title"])
			}
		}
	}
}

func (e *env) row(project, id string) (BoardRow, bool) {
	_, _, boards := e.store.snapshot(e.t, e.ctx)
	for _, r := range boards[project] {
		if r.ID == id {
			return r, true
		}
	}
	return BoardRow{}, false
}

func runProof6(t *testing.T, store testStore) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	e := &env{t: t, ctx: ctx, repo: repo, store: store}
	e.boot(nil)

	// Seed 25 items in two projects.
	sha := map[string]string{}
	for i := 1; i <= 25; i++ {
		id := fmt.Sprintf("CAD-%d", i)
		if i > 20 {
			id = fmt.Sprintf("CODE-%d", i)
		}
		res, err := e.submit(id, "", gitstore.Create{Meta: gitstore.Meta{Kind: "task", Title: "Item " + id, State: "backlog", Priority: "P2"}}, erin)
		if err != nil {
			t.Fatal(err)
		}
		sha[id] = res.BlobSHA
	}
	e.checkConsistent("after seed")

	t.Run("20 concurrent writes on different items", func(t *testing.T) {
		var wg sync.WaitGroup
		var mu sync.Mutex
		bases := map[string]string{}
		for k, v := range sha {
			bases[k] = v
		}
		for i := 1; i <= 20; i++ {
			id := fmt.Sprintf("CAD-%d", i)
			base := bases[id]
			wg.Add(1)
			go func() {
				defer wg.Done()
				res, err := e.submit(id, base, gitstore.SetState{State: "in_progress"}, coord)
				if err != nil {
					t.Error(id, err)
					return
				}
				mu.Lock()
				sha[id] = res.BlobSHA
				mu.Unlock()
			}()
		}
		wg.Wait()
		e.checkConsistent("after concurrent writes")
		for i := 1; i <= 20; i++ {
			if r, _ := e.row("examplecad", fmt.Sprintf("CAD-%d", i)); r.State != "in_progress" {
				t.Fatalf("CAD-%d board row state %q", i, r.State)
			}
		}
	})

	t.Run("5 stale writes on one item merge, 2 on one field conflict", func(t *testing.T) {
		base := sha["CAD-1"]
		if _, err := e.submit("CAD-1", base, gitstore.SetFields{Area: strp("kernel")}, erin); err != nil {
			t.Fatal(err)
		}
		ops := []gitstore.Op{gitstore.SetFields{Title: strp("Merged title")}, gitstore.SetFields{Priority: strp("P0")},
			gitstore.Assign{Add: []string{"cad-coord"}}, gitstore.Comment{Text: "c"}, gitstore.React{Target: "body", Emoji: "+1", On: true}}
		var wg sync.WaitGroup
		for _, op := range ops {
			wg.Add(1)
			go func() {
				defer wg.Done()
				if _, err := e.submit("CAD-1", base, op, erin); err != nil {
					t.Errorf("%T: %v", op, err)
				}
			}()
		}
		wg.Wait()
		_, cur, _ := e.repo.ReadFile(ctx, mustHead(e), "items/examplecad/CAD-1.md")
		errs := make([]error, 2)
		for i, st := range []string{"blocked", "review"} {
			wg.Add(1)
			go func() { defer wg.Done(); _, errs[i] = e.submit("CAD-1", cur, gitstore.SetState{State: st}, coord) }()
		}
		wg.Wait()
		var stale *gitstore.StaleError
		if (errs[0] == nil) == (errs[1] == nil) || !(errors.As(errs[0], &stale) || errors.As(errs[1], &stale)) {
			t.Fatalf("want one success and one stale_sha: %v", errs)
		}
		r, _ := e.row("examplecad", "CAD-1")
		if r.Title != "Merged title" || r.Priority != "P0" || r.Area != "kernel" || len(r.Assignees) != 1 || r.State != stale.Current {
			t.Fatalf("board row after merges: %+v (stale current %q)", r, stale.Current)
		}
		e.checkConsistent("after merges")
	})

	t.Run("own pushes cost 0 index writes", func(t *testing.T) {
		before := mustHead(e)
		res, err := e.submit("CAD-2", "", gitstore.Comment{Text: "hi"}, erin)
		if err != nil {
			t.Fatal(err)
		}
		n := store.writeCount()
		if err := e.sync.HandlePush(ctx, PushEvent{Ref: "refs/heads/main", Before: before, After: res.Commit}); err != nil {
			t.Fatal(err)
		}
		if d := store.writeCount() - n; d != 0 {
			t.Fatalf("own push webhook made %d writes", d)
		}
		if fs, ok := store.(fsTS); ok {
			r := fs.Reads()
			_ = e.sync.HandlePush(ctx, PushEvent{Ref: "refs/heads/main", Before: before, After: res.Commit})
			if fs.Reads() != r {
				t.Fatal("own push webhook read Firestore")
			}
		}
		// Pushes to other branches are ignored.
		if err := e.sync.HandlePush(ctx, PushEvent{Ref: "refs/heads/other", After: "abc"}); err != nil || store.writeCount() != n {
			t.Fatal("other branch push touched the index")
		}
	})

	t.Run("outside edit reaches board and item docs", func(t *testing.T) {
		before, after := e.outsidePush(func(dir string) {
			p := filepath.Join(dir, "items/examplecad/CAD-3.md")
			b, _ := os.ReadFile(p)
			b = []byte(strings.Replace(string(b), "title: Item CAD-3", "title: Edited on the web", 1))
			os.WriteFile(p, b, 0o644)
			os.WriteFile(filepath.Join(dir, "items/examplecad/CAD-4.md"), []byte("---\nid: CAD-4\ntitle: [broken\n---\n"), 0o644)
			os.Remove(filepath.Join(dir, "items/examplecode/CODE-25.md"))
			os.MkdirAll(filepath.Join(dir, "config"), 0o755)
			os.WriteFile(filepath.Join(dir, "config/members.yaml"), []byte("members: []\n"), 0o644)
			os.MkdirAll(filepath.Join(dir, "wiki/x"), 0o755)
			os.WriteFile(filepath.Join(dir, "wiki/x/page.md"), []byte("# hi\n"), 0o644)
		})
		if err := e.sync.HandlePush(ctx, PushEvent{Ref: "refs/heads/main", Before: before, After: after}); err != nil {
			t.Fatal(err)
		}
		if r, _ := e.row("examplecad", "CAD-3"); r.Title != "Edited on the web" {
			t.Fatalf("CAD-3 row %+v", r)
		}
		if r, _ := e.row("examplecad", "CAD-4"); r.Invalid == "" {
			t.Fatalf("CAD-4 should be an invalid row: %+v", r)
		}
		if _, ok := e.row("examplecode", "CODE-25"); ok {
			t.Fatal("deleted CODE-25 still on the board")
		}
		if m, ok := store.(memTS); ok && (len(m.PendingConfig) != 1 || m.PendingConfig[0] != "config/members.yaml") {
			t.Fatalf("config change not held for the owner: %v", m.PendingConfig)
		}
		e.checkConsistent("after outside edit")

		// The writer refuses to write an item that does not parse.
		var inv *gitstore.ErrInvalid
		if _, err := e.submit("CAD-4", "", gitstore.Comment{Text: "x"}, erin); !errors.As(err, &inv) {
			t.Fatalf("write to invalid item: %v", err)
		}
		// A late webhook for an older commit changes nothing.
		n := store.writeCount()
		_ = e.sync.HandlePush(ctx, PushEvent{Ref: "refs/heads/main", After: before})
		if store.writeCount() != n {
			t.Fatal("late webhook wrote to the index")
		}
	})

	t.Run("dropped webhook is caught at cold start", func(t *testing.T) {
		e.outsidePush(func(dir string) {
			p := filepath.Join(dir, "items/examplecad/CAD-5.md")
			b, _ := os.ReadFile(p)
			os.WriteFile(p, []byte(strings.Replace(string(b), "state: in_progress", "state: done", 1)), 0o644)
		})
		// No HandlePush: the webhook was lost. Restart.
		e.boot(nil)
		if _, ok := e.row("examplecad", "CAD-5"); ok {
			t.Fatal("CAD-5 is done but still on the board")
		}
		e.checkConsistent("after cold start")
	})

	t.Run("outside push between index and own commit is indexed with it", func(t *testing.T) {
		e.outsidePush(func(dir string) {
			p := filepath.Join(dir, "items/examplecad/CAD-6.md")
			b, _ := os.ReadFile(p)
			os.WriteFile(p, []byte(strings.Replace(string(b), "title: Item CAD-6", "title: Gap edit", 1)), 0o644)
		})
		// Webhook not delivered yet; the writer commits on top.
		if _, err := e.submit("CAD-7", "", gitstore.Comment{Text: "on top"}, erin); err != nil {
			t.Fatal(err)
		}
		if r, _ := e.row("examplecad", "CAD-6"); r.Title != "Gap edit" {
			t.Fatalf("gap not indexed: %+v", r)
		}
		e.checkConsistent("after gap")
	})

	t.Run("kill mid-write: commit landed, index not written", func(t *testing.T) {
		_, base, _ := e.repo.ReadFile(ctx, mustHead(e), "items/examplecad/CAD-8.md")
		e.boot(func() error { return errors.New("SIGKILL") })
		done := make(chan error, 1)
		go func() {
			_, err := e.submit("CAD-8", base, gitstore.SetState{State: "blocked"}, erin)
			done <- err
		}()
		select {
		case err := <-done:
			if err == nil || !strings.Contains(err.Error(), "stopped") {
				t.Fatalf("a killed write must not report success, got %v", err)
			}
		case <-time.After(10 * time.Second):
			t.Fatal("caller hung after the writer died")
		}
		if r, _ := e.row("examplecad", "CAD-8"); r.State == "blocked" {
			t.Fatal("index was written although the process died")
		}
		e.boot(nil) // restart
		if r, _ := e.row("examplecad", "CAD-8"); r.State != "blocked" {
			t.Fatalf("cold start did not catch up the killed write: %+v", r)
		}
		e.checkConsistent("after kill and restart")
	})

	t.Run("cold start with nothing new costs 0 writes", func(t *testing.T) {
		n := store.writeCount()
		e.boot(nil)
		if store.writeCount() != n {
			t.Fatal("idle cold start wrote")
		}
	})
	e.stopW()
}

func strp(s string) *string { return &s }

func mustHead(e *env) string {
	h, err := e.repo.Head(e.ctx)
	if err != nil {
		e.t.Fatal(err)
	}
	return h
}
