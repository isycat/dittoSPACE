package gitstore

import (
	"context"
	"errors"
)

// Remote is the data repo as the writer and the reconciler see it. The
// production implementation is GitHub (github.go); tests use a local bare
// repo (localrepo.go) with the same compare-and-swap semantics.
type Remote interface {
	// Head returns the commit sha the default branch points at.
	Head(ctx context.Context) (string, error)
	// ReadFile returns a file's content and blob sha at a commit.
	// A missing file returns ErrNotFound.
	ReadFile(ctx context.Context, commit, path string) (content []byte, blobSHA string, err error)
	// ReadBlob returns a blob by sha (used to read the version a caller based a write on).
	ReadBlob(ctx context.Context, sha string) ([]byte, error)
	// Commit makes one commit on top of Parent and moves the branch with a
	// non-force update. If the branch moved and the commit cannot be applied
	// as is, it returns ErrConflict and changes nothing.
	Commit(ctx context.Context, c CommitRequest) (CommitResult, error)
	// Compare lists files changed between two commits (GitHub compare semantics).
	Compare(ctx context.Context, base, head string) (Comparison, error)
	// ListFiles lists all file paths under prefix at a commit, with blob shas
	// (GitHub: Trees API, recursive).
	ListFiles(ctx context.Context, commit, prefix string) (map[string]string, error)
}

// FileChange is one file in a commit. Content nil deletes the file.
type FileChange struct {
	Path    string
	Content []byte
	// BaseBlob is the blob sha the change was computed from ("" for a new
	// file). Remotes that write one file at a time (GitHub Contents PUT) use
	// it as the compare-and-swap value.
	BaseBlob string
}

// CommitRequest is one commit.
type CommitRequest struct {
	Parent      string
	Files       []FileChange
	Message     string
	AuthorName  string
	AuthorEmail string
}

// CommitResult says what was written.
type CommitResult struct {
	SHA    string            // new commit
	Parent string            // the commit it was made on (may differ from the request for Contents PUT)
	Blobs  map[string]string // path → new blob sha ("" for deleted)
}

// Comparison is the result of Compare.
type Comparison struct {
	Status    string // "identical", "ahead", "behind", "diverged"
	Files     []ChangedFile
	Truncated bool // the file list hit the remote's cap: rebuild instead
}

// ChangedFile is one entry of a comparison.
type ChangedFile struct {
	Path         string
	PreviousPath string // for renames
	Status       string // "added", "modified", "removed", "renamed"
}

var (
	ErrNotFound = errors.New("not found")
	ErrConflict = errors.New("ref moved: conflict")
)
