// Package indexsync keeps the Firestore index (boards/{project}, items/{id},
// sys/git) in step with the data repo (spec §2.5, §7).
//
// sys/git.head_sha means "every commit up to this one is indexed". It moves
// in three ways:
//   - The git writer's own commits: the writer calls ApplyOwnCommit with the
//     files it wrote, under Lock, so the push webhook that follows sees
//     after == head_sha and costs 0 reads and 0 writes.
//   - A push webhook from an outside edit (github.com, a clone): one compare
//     from head_sha to `after`, then only the changed items are rewritten.
//   - Cold start: if the branch head is not head_sha (a webhook was dropped,
//     GitHub does not redeliver), the same compare catches up.
package indexsync

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"sync"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Store is where the index lives. Firestore in production (firestore.go),
// memory in unit tests (memstore.go).
type Store interface {
	// Head returns sys/git.head_sha ("" if never indexed).
	Head(ctx context.Context) (string, error)
	// Apply writes item docs and board rows, then sets the head. It must
	// write the head last, so a crash part way leaves the old head and the
	// next catch-up redoes the work (every write here is idempotent).
	Apply(ctx context.Context, u Update) error
}

// Update is one index change.
type Update struct {
	Head          string
	Upserts       []ItemDoc
	Deletes       []ItemRef
	FullRebuild   bool     // replace every board (diverged history or first index)
	PendingConfig []string // config/ paths changed outside dittoSPACE, waiting for the owner (§7)
}

// ItemRef names an item.
type ItemRef struct{ Project, ID string }

// ItemDoc is items/{id}, plus what its board row needs.
type ItemDoc struct {
	ID        string         `firestore:"id"`
	Project   string         `firestore:"project"`
	Path      string         `firestore:"path"`
	BlobSHA   string         `firestore:"blob_sha"`
	CommitSHA string         `firestore:"commit_sha"`
	Front     map[string]any `firestore:"front"`
	Extra     []string       `firestore:"extra"`
	BodyMD    string         `firestore:"body_md"`
	Log       []LogDoc       `firestore:"log"` // newest 50
	Invalid   string         `firestore:"invalid"`
	Row       BoardRow       `firestore:"-"`
}

// LogDoc is one log entry in the item doc.
type LogDoc struct {
	ID   string `firestore:"id"`
	Text string `firestore:"text"`
}

// BoardRow is one row of boards/{project}.rows (spec §2.5). Claim is owned
// by the lease code and kept as it is when a row is rewritten.
type BoardRow struct {
	ID        string         `firestore:"id"`
	Kind      string         `firestore:"kind"`
	Title     string         `firestore:"title"`
	State     string         `firestore:"state"`
	Priority  string         `firestore:"priority"` // enum_tags.priority, or the legacy top-level key
	EnumTags  map[string]any `firestore:"enum_tags"`
	Tags      []string       `firestore:"tags"`
	Rank      string         `firestore:"rank"`
	Thread    string         `firestore:"thread"`
	Assignees []string       `firestore:"assignees"`
	Area      string         `firestore:"area"`
	Updated   string         `firestore:"updated"`
	Claim     any            `firestore:"claim"`
	Invalid   string         `firestore:"invalid"`
}

// Open reports whether a row belongs on the live board (done and dropped
// items move to the ~done chunks, which are not built yet).
func (r BoardRow) Open() bool { return r.State != "done" && r.State != "dropped" }

// Sync implements gitstore.Indexer and handles push webhooks and cold start.
type Sync struct {
	Remote gitstore.Remote
	Store  Store
	Branch string // "main"

	mu      sync.Mutex
	head    string // cached sys/git.head_sha; valid after ColdStart
	started bool
}

func (s *Sync) Lock()   { s.mu.Lock() }
func (s *Sync) Unlock() { s.mu.Unlock() }

// IndexedHead is the cached head (for tests and task_list's head_sha).
func (s *Sync) IndexedHead() string { s.mu.Lock(); defer s.mu.Unlock(); return s.head }

// ColdStart reads sys/git and catches up if the branch moved while nobody
// was listening (a dropped webhook, or a crash after a commit).
func (s *Sync) ColdStart(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	h, err := s.Store.Head(ctx)
	if err != nil {
		return err
	}
	s.head, s.started = h, true
	remoteHead, err := s.Remote.Head(ctx)
	if err != nil {
		return err
	}
	if remoteHead == s.head {
		return nil
	}
	slog.Info("indexsync: catching up at cold start", "from", s.head, "to", remoteHead)
	return s.catchUp(ctx, remoteHead)
}

// PushEvent is the part of a GitHub push webhook payload we use.
type PushEvent struct {
	Ref    string `json:"ref"`
	Before string `json:"before"`
	After  string `json:"after"`
}

// HandlePush handles a push webhook for the data repo. The caller has
// already checked the HMAC signature.
func (s *Sync) HandlePush(ctx context.Context, ev PushEvent) error {
	if ev.Ref != "refs/heads/"+s.Branch {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.started {
		return errors.New("indexsync: push before cold start")
	}
	if ev.After == s.head {
		return nil // our own push, already indexed: 0 reads, 0 writes
	}
	return s.catchUp(ctx, ev.After)
}

// ApplyOwnCommit indexes a commit the writer just made. Called under Lock.
func (s *Sync) ApplyOwnCommit(ctx context.Context, res gitstore.CommitResult, files []gitstore.IndexedFile) error {
	if !s.started {
		return errors.New("indexsync: commit before cold start")
	}
	if res.Parent != s.head {
		// Someone else pushed in between and we have not indexed it yet.
		if err := s.catchUp(ctx, res.Parent); err != nil {
			return err
		}
	}
	var u Update
	u.Head = res.SHA
	for _, f := range files {
		id, project, ok := itemPath(f.Path)
		if !ok {
			continue
		}
		if f.Content == nil {
			u.Deletes = append(u.Deletes, ItemRef{project, id})
			continue
		}
		u.Upserts = append(u.Upserts, BuildDoc(project, id, f.Path, f.Content, f.BlobSHA, res.SHA))
	}
	if err := s.Store.Apply(ctx, u); err != nil {
		return err
	}
	s.head = res.SHA
	return nil
}

// catchUp indexes everything from s.head to target. Called under Lock.
func (s *Sync) catchUp(ctx context.Context, target string) error {
	if s.head == "" {
		return s.rebuild(ctx, target)
	}
	cmp, err := s.Remote.Compare(ctx, s.head, target)
	if err != nil {
		return err
	}
	switch cmp.Status {
	case "identical", "behind":
		return nil // a late webhook for a commit we have already indexed past
	case "diverged":
		slog.Warn("indexsync: history diverged (force push?), rebuilding", "from", s.head, "to", target)
		return s.rebuild(ctx, target)
	}
	if cmp.Truncated {
		return s.rebuild(ctx, target)
	}
	var u Update
	u.Head = target
	for _, f := range cmp.Files {
		if f.PreviousPath != "" {
			if id, project, ok := itemPath(f.PreviousPath); ok {
				u.Deletes = append(u.Deletes, ItemRef{project, id})
			}
		}
		if strings.HasPrefix(f.Path, "config/") {
			u.PendingConfig = append(u.PendingConfig, f.Path)
			continue
		}
		id, project, ok := itemPath(f.Path)
		if !ok {
			continue
		}
		if f.Status == "removed" {
			u.Deletes = append(u.Deletes, ItemRef{project, id})
			continue
		}
		b, sha, err := s.Remote.ReadFile(ctx, target, f.Path)
		if errors.Is(err, gitstore.ErrNotFound) {
			u.Deletes = append(u.Deletes, ItemRef{project, id})
			continue
		}
		if err != nil {
			return err
		}
		u.Upserts = append(u.Upserts, BuildDoc(project, id, f.Path, b, sha, target))
	}
	if err := s.Store.Apply(ctx, u); err != nil {
		return err
	}
	s.head = target
	return nil
}

func (s *Sync) rebuild(ctx context.Context, target string) error {
	files, err := gitstore.ReadAll(ctx, s.Remote, target, "items/")
	if err != nil {
		return err
	}
	u := Update{Head: target, FullRebuild: true}
	for path, f := range files {
		id, project, ok := itemPath(path)
		if !ok {
			continue
		}
		u.Upserts = append(u.Upserts, BuildDoc(project, id, path, f.Content, f.BlobSHA, target))
	}
	if err := s.Store.Apply(ctx, u); err != nil {
		return err
	}
	s.head = target
	return nil
}

// itemPath parses items/<project>/<id>.md. Anything else (wiki/, chat/,
// imports/, nested folders) is not an item.
func itemPath(p string) (id, project string, ok bool) {
	parts := strings.Split(p, "/")
	if len(parts) != 3 || parts[0] != "items" || !strings.HasSuffix(parts[2], ".md") {
		return "", "", false
	}
	return strings.TrimSuffix(parts[2], ".md"), parts[1], true
}

// BuildDoc turns an item file into its index doc and board row. A file that
// does not parse becomes an "invalid item" row with the error (review G8).
func BuildDoc(project, id, path string, content []byte, blobSHA, commit string) ItemDoc {
	d := ItemDoc{ID: id, Project: project, Path: path, BlobSHA: blobSHA, CommitSHA: commit}
	it, err := gitstore.ParseItem(content)
	if err != nil {
		d.Invalid = err.Error()
		d.BodyMD = string(content)
		d.Row = BoardRow{ID: id, Title: id, State: "inbox", Invalid: d.Invalid}
		return d
	}
	m := it.Meta()
	if m.ID != id || (m.Project != "" && m.Project != project) {
		d.Invalid = fmt.Sprintf("id/project in front matter (%s/%s) do not match the path", m.ID, m.Project)
	}
	d.Front = it.FrontMatter()
	d.Extra = it.Extra()
	d.BodyMD = it.Body
	for i, e := range it.Log {
		if i == 50 {
			break
		}
		d.Log = append(d.Log, LogDoc{ID: e.ID, Text: e.Text})
	}
	pri := m.Priority
	if p, ok := m.EnumTags["priority"].(string); ok && p != "" {
		pri = p
	}
	d.Row = BoardRow{ID: id, Kind: m.Kind, Title: m.Title, State: m.State, Priority: pri, EnumTags: m.EnumTags, Tags: m.Tags, Rank: m.Rank, Thread: m.Thread,
		Assignees: m.Assignees, Area: m.Area, Updated: m.Updated, Invalid: d.Invalid}
	if d.Row.Assignees == nil {
		d.Row.Assignees = []string{}
	}
	return d
}

// DocKey is an item's Firestore doc id, items/{project}~{id}. Ids are unique
// per project only (examplemesh and exampleCAD both have PERF-01), so the project
// is part of the key; "~" can't occur in a project id or an item id.
func DocKey(project, id string) string { return project + "~" + id }
