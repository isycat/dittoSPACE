package gitstore

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// AsyncRemote wraps a Remote so Commit() updates an in-memory write-through
// overlay and returns immediately (with exact Git BlobSHAs), while a dedicated
// background goroutine pushes commits to GitHub sequentially without blocking
// user interactions or MCP tool calls (DS-23).
//
// Crucially, Head() and CommitResult.SHA always use the real remote GitHub
// commit SHA (never a synthetic SHA), so concurrent ReadFile(ctx, head, otherPath)
// calls against GitHub always pass a valid ref.
type AsyncRemote struct {
	inner Remote
	log   *slog.Logger

	mu       sync.RWMutex
	overlay  map[string]overlayEntry // path -> latest uncommitted content
	blobs    map[string][]byte       // blobSHA -> content for ReadBlob before push lands
	realHead string                  // last known real GitHub commit SHA
	seq      atomic.Int64

	pushCh chan asyncJob
	done   chan struct{}
}

type overlayEntry struct {
	content []byte // nil = deleted
	sha     string
	gen     int64
}

type asyncJob struct {
	req CommitRequest
	gen int64
}

// NewAsyncRemote wraps inner and starts the dedicated background push goroutine.
func NewAsyncRemote(inner Remote, log *slog.Logger) *AsyncRemote {
	if log == nil {
		log = slog.Default()
	}
	a := &AsyncRemote{
		inner:   inner,
		log:     log,
		overlay: map[string]overlayEntry{},
		blobs:   map[string][]byte{},
		pushCh:  make(chan asyncJob, 256),
		done:    make(chan struct{}),
	}
	go a.pushLoop()
	return a
}

// Close flushes pending pushes and stops the background goroutine.
func (a *AsyncRemote) Close() {
	close(a.pushCh)
	<-a.done
}

func (a *AsyncRemote) Head(ctx context.Context) (string, error) {
	a.mu.RLock()
	h := a.realHead
	hasPending := len(a.overlay) > 0
	a.mu.RUnlock()
	if hasPending && h != "" {
		return h, nil
	}
	h, err := a.inner.Head(ctx)
	if err == nil && h != "" {
		a.mu.Lock()
		a.realHead = h
		a.mu.Unlock()
	}
	return h, err
}

func (a *AsyncRemote) ReadFile(ctx context.Context, commit, path string) ([]byte, string, error) {
	a.mu.RLock()
	e, ok := a.overlay[path]
	a.mu.RUnlock()
	if ok {
		if e.content == nil {
			return nil, "", ErrNotFound
		}
		cp := make([]byte, len(e.content))
		copy(cp, e.content)
		return cp, e.sha, nil
	}
	return a.inner.ReadFile(ctx, commit, path)
}

func (a *AsyncRemote) ReadBlob(ctx context.Context, sha string) ([]byte, error) {
	a.mu.RLock()
	b, ok := a.blobs[sha]
	a.mu.RUnlock()
	if ok {
		cp := make([]byte, len(b))
		copy(cp, b)
		return cp, nil
	}
	return a.inner.ReadBlob(ctx, sha)
}

func (a *AsyncRemote) Compare(ctx context.Context, base, head string) (Comparison, error) {
	return a.inner.Compare(ctx, base, head)
}

func (a *AsyncRemote) ListFiles(ctx context.Context, commit, prefix string) (map[string]string, error) {
	out, err := a.inner.ListFiles(ctx, commit, prefix)
	if err != nil {
		return nil, err
	}
	a.mu.RLock()
	for p, e := range a.overlay {
		if prefix == "" || strings.HasPrefix(p, prefix) {
			if e.content == nil {
				delete(out, p)
			} else {
				out[p] = e.sha
			}
		}
	}
	a.mu.RUnlock()
	return out, nil
}

func (a *AsyncRemote) readAll(ctx context.Context, commit string, prefixes []string) (map[string]File, error) {
	out, err := ReadAll(ctx, a.inner, commit, prefixes...)
	if err != nil {
		return nil, err
	}
	a.mu.RLock()
	for p, e := range a.overlay {
		matched := len(prefixes) == 0
		for _, pref := range prefixes {
			if strings.HasPrefix(p, pref) {
				matched = true
				break
			}
		}
		if !matched {
			continue
		}
		if e.content == nil {
			delete(out, p)
		} else {
			cp := make([]byte, len(e.content))
			copy(cp, e.content)
			out[p] = File{cp, e.sha}
		}
	}
	a.mu.RUnlock()
	return out, nil
}

func (a *AsyncRemote) Commit(ctx context.Context, c CommitRequest) (CommitResult, error) {
	gen := a.seq.Add(1)
	blobs := make(map[string]string, len(c.Files))
	filesCopy := make([]FileChange, len(c.Files))
	a.mu.Lock()
	for i, f := range c.Files {
		var cp []byte
		var sha string
		if f.Content != nil {
			cp = make([]byte, len(f.Content))
			copy(cp, f.Content)
			sha = BlobSHA(cp)
			a.blobs[sha] = cp
		}
		blobs[f.Path] = sha
		filesCopy[i] = FileChange{Path: f.Path, Content: cp, BaseBlob: f.BaseBlob}
		a.overlay[f.Path] = overlayEntry{content: cp, sha: sha, gen: gen}
	}
	if c.Parent != "" {
		a.realHead = c.Parent
	}
	headSHA := a.realHead
	a.mu.Unlock()

	job := asyncJob{
		req: CommitRequest{
			Parent:      c.Parent,
			Files:       filesCopy,
			Message:     c.Message,
			AuthorName:  c.AuthorName,
			AuthorEmail: c.AuthorEmail,
		},
		gen: gen,
	}
	select {
	case a.pushCh <- job:
	default:
		// Queue saturated: fall back to synchronous push so we never drop data.
		a.log.Warn("gitstore: async push queue full, pushing synchronously")
		return a.inner.Commit(ctx, job.req)
	}
	return CommitResult{SHA: headSHA, Parent: c.Parent, Blobs: blobs}, nil
}

func (a *AsyncRemote) pushLoop() {
	defer close(a.done)
	for job := range a.pushCh {
		a.pushOne(job)
	}
}

func (a *AsyncRemote) pushOne(job asyncJob) {
	const maxAttempts = 4
	req := job.req
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		if head, err := a.inner.Head(ctx); err == nil && head != "" {
			req.Parent = head
		}
		res, err := a.inner.Commit(ctx, req)
		cancel()
		if err == nil {
			a.mu.Lock()
			if res.SHA != "" {
				a.realHead = res.SHA
			}
			for _, f := range req.Files {
				if cur, ok := a.overlay[f.Path]; ok && cur.gen <= job.gen {
					delete(a.overlay, f.Path)
				}
			}
			a.mu.Unlock()
			return
		}
		if errors.Is(err, ErrConflict) {
			// Refresh BaseBlob from remote so single-file Contents PUT succeeds on retry.
			rctx, rcancel := context.WithTimeout(context.Background(), 15*time.Second)
			if head, herr := a.inner.Head(rctx); herr == nil && head != "" {
				req.Parent = head
				for i := range req.Files {
					if _, sha, rerr := a.inner.ReadFile(rctx, head, req.Files[i].Path); rerr == nil {
						req.Files[i].BaseBlob = sha
					}
				}
			}
			rcancel()
		}
		a.log.Warn("gitstore: async push failed, retrying", "attempt", attempt, "err", err)
		time.Sleep(time.Duration(attempt) * 500 * time.Millisecond)
	}
	a.log.Error("gitstore: async push exhausted retries", "message", req.Message)
}
