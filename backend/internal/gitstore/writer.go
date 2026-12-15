package gitstore

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sort"
	"strings"
	"time"
)

// Indexer is told about every commit the writer makes, so the Firestore index
// is written in the same request as the commit (plan: "one doc per item,
// written in the same request as the commit"). The writer holds Lock across
// commit and ApplyOwnCommit so that a push webhook for the writer's own commit
// is handled only after the index already points at it, and so costs nothing.
type Indexer interface {
	Lock()
	Unlock()
	ApplyOwnCommit(ctx context.Context, res CommitResult, files []IndexedFile) error
}

// IndexedFile is a file the writer just committed. Content nil means deleted.
type IndexedFile struct {
	Path    string
	Content []byte
	BlobSHA string
}

// Request is one queued write.
type Request struct {
	Project string // project id, the folder under items/ ("examplecad")
	ID      string // item id ("CAD-142")
	BaseSHA string // blob sha the caller read; ignored for Create
	Op      Op
	By      Actor
}

// Result of a successful write.
type Result struct {
	BlobSHA string // the item's blob sha after the write (use as the next base_sha)
	Commit  string // commit that holds it
}

// StaleError is stale_sha: a field the op sets changed since base_sha.
type StaleError struct {
	Field      string
	Current    string // current value (YAML text, or the body)
	CurrentSHA string // current blob sha of the item
}

func (e *StaleError) Error() string {
	return fmt.Sprintf("stale_sha: %s changed since base_sha (current sha %s)", e.Field, e.CurrentSHA)
}

var (
	// ErrUnavailable: queue full, or the ref kept moving (spec §4 `unavailable`).
	ErrUnavailable = errors.New("unavailable: git writer busy")
	errStopped     = errors.New("git writer stopped")
)

// ItemPath is the repo path of an item file.
func ItemPath(project, id string) string { return "items/" + project + "/" + id + ".md" }

type pending struct {
	req  Request
	done chan outcome
}

type outcome struct {
	res Result
	err error
}

// Writer is the single git writer: an in-process queue, one batch at a time
// (spec §7, plan: max 1 instance).
type Writer struct {
	Remote     Remote
	Index      Indexer // may be nil in tests
	Now        func() time.Time
	QueueCap   int // default 200
	MaxBatch   int // default 50
	MaxRetries int // default 3

	// AfterCommit, if set, runs after a commit lands and before the index is
	// written. A non-nil error stops the writer as if the process died there
	// (used by the kill-mid-write proof).
	AfterCommit func() error

	queue chan *pending
	stop  chan struct{}
}

// Start begins processing. Call once.
func (w *Writer) Start(ctx context.Context) {
	if w.QueueCap == 0 {
		w.QueueCap = 200
	}
	if w.MaxBatch == 0 {
		w.MaxBatch = 50
	}
	if w.MaxRetries == 0 {
		w.MaxRetries = 3
	}
	if w.Now == nil {
		w.Now = time.Now
	}
	w.queue = make(chan *pending, w.QueueCap)
	w.stop = make(chan struct{})
	go w.loop(ctx)
}

// Stopped is closed when the writer stops.
func (w *Writer) Stopped() <-chan struct{} { return w.stop }

// Submit queues a write and waits for its commit.
func (w *Writer) Submit(ctx context.Context, r Request) (Result, error) {
	p := &pending{req: r, done: make(chan outcome, 1)}
	select {
	case <-w.stop:
		return Result{}, errStopped
	default:
	}
	select {
	case w.queue <- p:
	default:
		return Result{}, ErrUnavailable
	}
	select {
	case o := <-p.done:
		return o.res, o.err
	case <-w.stop:
		return Result{}, errStopped
	case <-ctx.Done():
		return Result{}, ctx.Err() // the write may still land
	}
}

// Get reads an item at the current head.
func (w *Writer) Get(ctx context.Context, project, id string) (*Item, string, error) {
	head, err := w.Remote.Head(ctx)
	if err != nil {
		return nil, "", err
	}
	b, sha, err := w.Remote.ReadFile(ctx, head, ItemPath(project, id))
	if err != nil {
		return nil, "", err
	}
	it, err := ParseItem(b)
	return it, sha, err
}

func (w *Writer) loop(ctx context.Context) {
	defer close(w.stop)
	for {
		var first *pending
		select {
		case <-ctx.Done():
			return
		case first = <-w.queue:
		}
		batch := []*pending{first}
	drain:
		for len(batch) < w.MaxBatch {
			select {
			case p := <-w.queue:
				batch = append(batch, p)
			default:
				break drain
			}
		}
		if crashed := w.process(ctx, batch); crashed {
			return
		}
	}
}

type fileState struct {
	path    string
	exists  bool
	origSHA string
	orig    *Item // parsed original (nil if missing or invalid)
	parseEr error
	item    *Item // current, with this batch's changes
	touched bool
}

var errCrash = errors.New("crash injected after commit")

// process runs one batch to the end. It returns true if the writer must stop.
func (w *Writer) process(ctx context.Context, batch []*pending) bool {
	var outs []outcome
	var err error
	for attempt := 0; attempt <= w.MaxRetries; attempt++ {
		if w.Index != nil {
			w.Index.Lock()
		}
		outs, err = w.attempt(ctx, batch)
		if w.Index != nil {
			w.Index.Unlock()
		}
		if !errors.Is(err, ErrConflict) {
			break
		}
		slog.Info("gitstore: ref moved, re-reading and re-applying", "attempt", attempt+1)
	}
	if errors.Is(err, errCrash) {
		return true // callers never hear back, like a dead process
	}
	for i, p := range batch {
		switch {
		case errors.Is(err, ErrConflict):
			p.done <- outcome{err: ErrUnavailable}
		case err != nil:
			p.done <- outcome{err: err}
		default:
			p.done <- outs[i]
		}
	}
	return false
}

func (w *Writer) attempt(ctx context.Context, batch []*pending) ([]outcome, error) {
	head, err := w.Remote.Head(ctx)
	if err != nil {
		return nil, err
	}
	now := w.Now().UTC().Truncate(time.Second)
	files := map[string]*fileState{}
	var order []string
	load := func(path string) (*fileState, error) {
		if fs, ok := files[path]; ok {
			return fs, nil
		}
		fs := &fileState{path: path}
		b, sha, err := w.Remote.ReadFile(ctx, head, path)
		switch {
		case errors.Is(err, ErrNotFound):
		case err != nil:
			return nil, err
		default:
			fs.exists, fs.origSHA = true, sha
			if fs.orig, fs.parseEr = ParseItem(b); fs.parseEr == nil {
				fs.item, _ = ParseItem(b)
			}
		}
		files[path] = fs
		order = append(order, path)
		return fs, nil
	}

	outs := make([]outcome, len(batch))
	paths := make([]string, len(batch))
	for i, p := range batch {
		r := p.req
		path := ItemPath(r.Project, r.ID)
		paths[i] = path
		fs, err := load(path)
		if err != nil {
			return nil, err
		}
		if c, ok := r.Op.(Create); ok {
			if fs.exists || fs.touched {
				outs[i].err = &ErrInvalid{r.ID + " already exists"}
				continue
			}
			m := c.Meta
			m.ID, m.Project = r.ID, r.Project
			m.Created, m.Updated = now.Format(time.RFC3339), now.Format(time.RFC3339)
			if m.Reporter == "" {
				m.Reporter = r.By.ID
			}
			it, err := NewItem(m, c.Body)
			if err != nil {
				outs[i].err = &ErrInvalid{err.Error()}
				continue
			}
			it.AppendLog(now, r.By, "created", "")
			fs.item, fs.touched = it, true
			continue
		}
		if !fs.exists && !fs.touched {
			outs[i].err = ErrNotFound
			continue
		}
		if fs.item == nil {
			outs[i].err = &ErrInvalid{"item file does not parse: " + fs.parseEr.Error()}
			continue
		}
		if stale := w.checkStale(ctx, fs, r); stale != nil {
			outs[i].err = stale
			continue
		}
		before := fs.item.Render()
		if err := r.Op.Apply(fs.item, now, r.By); err != nil {
			fs.item, _ = ParseItem(before)
			outs[i].err = err
			continue
		}
		if string(fs.item.Render()) != string(before) {
			_ = fs.item.Set("updated", now.Format(time.RFC3339))
			fs.touched = true
		}
	}

	var changes []FileChange
	for _, path := range order {
		if fs := files[path]; fs.touched {
			changes = append(changes, FileChange{Path: path, Content: fs.item.Render(), BaseBlob: fs.origSHA})
		}
	}
	if len(changes) == 0 {
		for i := range outs {
			var se *StaleError
			if errors.As(outs[i].err, &se) {
				se.CurrentSHA = files[paths[i]].origSHA
			} else if outs[i].err == nil {
				outs[i].res = Result{BlobSHA: files[paths[i]].origSHA, Commit: head}
			}
		}
		return outs, nil
	}

	name, email, msg := commitText(batch, outs)
	res, err := w.Remote.Commit(ctx, CommitRequest{Parent: head, Files: changes, Message: msg, AuthorName: name, AuthorEmail: email})
	if err != nil {
		return nil, err
	}
	if w.AfterCommit != nil {
		if err := w.AfterCommit(); err != nil {
			return nil, errCrash
		}
	}
	if w.Index != nil {
		idx := make([]IndexedFile, 0, len(changes))
		for _, c := range changes {
			idx = append(idx, IndexedFile{Path: c.Path, Content: c.Content, BlobSHA: res.Blobs[c.Path]})
		}
		if err := w.Index.ApplyOwnCommit(ctx, res, idx); err != nil {
			// The commit is durable; reconciliation at the next push or cold start repairs the index.
			slog.Error("gitstore: index update failed after commit", "commit", res.SHA, "err", err)
		}
	}
	for i := range outs {
		fs := files[paths[i]]
		sha := fs.origSHA
		if fs.touched {
			sha = res.Blobs[paths[i]]
		}
		var se *StaleError
		switch {
		case errors.As(outs[i].err, &se):
			se.CurrentSHA = sha
		case outs[i].err == nil:
			outs[i].res = Result{BlobSHA: sha, Commit: res.SHA}
		}
	}
	return outs, nil
}

// checkStale applies the merge rule: when the item changed since base_sha
// (in git, or earlier in this batch), every field the op sets must still
// equal its value at base_sha.
func (w *Writer) checkStale(ctx context.Context, fs *fileState, r Request) error {
	sets := r.Op.Sets()
	if r.BaseSHA == fs.origSHA && !fs.touched {
		return nil
	}
	if len(sets) == 0 {
		return nil // element ops always merge
	}
	var base *Item
	if r.BaseSHA == fs.origSHA {
		base = fs.orig
	} else {
		b, err := w.Remote.ReadBlob(ctx, r.BaseSHA)
		if err != nil {
			return &StaleError{Field: "base_sha", Current: "unknown base_sha " + r.BaseSHA}
		}
		if base, err = ParseItem(b); err != nil {
			return &StaleError{Field: "base_sha", Current: "base_sha does not parse"}
		}
	}
	for _, k := range sets {
		if k == "body" {
			if base.Body != fs.item.Body {
				return &StaleError{Field: "body", Current: fs.item.Body}
			}
			continue
		}
		if base.FieldString(k) != fs.item.FieldString(k) {
			return &StaleError{Field: k, Current: strings.TrimSpace(fs.item.FieldString(k))}
		}
	}
	return nil
}

func commitText(batch []*pending, outs []outcome) (name, email, msg string) {
	var lines, trailers []string
	actors := map[string]Actor{}
	items := map[string]bool{}
	for i, p := range batch {
		if outs[i].err != nil {
			continue
		}
		lines = append(lines, fmt.Sprintf("%s: %s", p.req.ID, p.req.Op.Describe()))
		actors[p.req.By.Trailer()] = p.req.By
		items[p.req.ID] = true
	}
	for t := range actors {
		trailers = append(trailers, "DittoSpace-Actor: "+t)
	}
	sort.Strings(trailers)
	subject := lines[0]
	if len(lines) > 1 {
		ids := make([]string, 0, len(items))
		for id := range items {
			ids = append(ids, id)
		}
		slices.Sort(ids)
		if len(ids) > 5 {
			ids = append(ids[:5], "…")
		}
		subject = fmt.Sprintf("%d changes: %s", len(lines), strings.Join(ids, ", "))
	}
	msg = subject + "\n\n"
	if len(lines) > 1 {
		msg += strings.Join(lines, "\n") + "\n\n"
	}
	msg += strings.Join(trailers, "\n") + "\n"
	name, email = "dittoSPACE", "bot@dittospace"
	if len(actors) == 1 {
		for _, a := range actors {
			name, email = a.ID, a.commitEmail()
		}
	}
	return name, email, msg
}
