package gitstore

import (
	"context"
	"sync/atomic"
	"testing"
	"time"
)

type slowRemote struct {
	delay   time.Duration
	commits atomic.Int32
	files   map[string][]byte
}

func (s *slowRemote) Head(context.Context) (string, error) { return "head1", nil }
func (s *slowRemote) ReadFile(_ context.Context, _, path string) ([]byte, string, error) {
	if b, ok := s.files[path]; ok {
		return b, BlobSHA(b), nil
	}
	return nil, "", ErrNotFound
}
func (s *slowRemote) ReadBlob(context.Context, string) ([]byte, error) { return nil, ErrNotFound }
func (s *slowRemote) Compare(context.Context, string, string) (Comparison, error) {
	return Comparison{Status: "identical"}, nil
}
func (s *slowRemote) ListFiles(context.Context, string, string) (map[string]string, error) {
	out := map[string]string{}
	for p, b := range s.files {
		out[p] = BlobSHA(b)
	}
	return out, nil
}
func (s *slowRemote) Commit(_ context.Context, c CommitRequest) (CommitResult, error) {
	time.Sleep(s.delay)
	s.commits.Add(1)
	blobs := map[string]string{}
	for _, f := range c.Files {
		sha := BlobSHA(f.Content)
		blobs[f.Path] = sha
		s.files[f.Path] = f.Content
	}
	return CommitResult{SHA: "pushed-sha", Parent: c.Parent, Blobs: blobs}, nil
}

func TestAsyncRemoteReturnsImmediatelyAndPushesInBackground(t *testing.T) {
	inner := &slowRemote{delay: 250 * time.Millisecond, files: map[string][]byte{}}
	ar := NewAsyncRemote(inner, nil)

	start := time.Now()
	res, err := ar.Commit(context.Background(), CommitRequest{
		Parent:  "head1",
		Message: "test async",
		Files:   []FileChange{{Path: "items/ds/DS-1.md", Content: []byte("hello")}},
	})
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("commit: %v", err)
	}
	if elapsed > 100*time.Millisecond {
		t.Fatalf("commit blocked for %v (expected non-blocking <100ms)", elapsed)
	}
	expectedSHA := BlobSHA([]byte("hello"))
	if res.Blobs["items/ds/DS-1.md"] != expectedSHA {
		t.Fatalf("unexpected blob sha: %q", res.Blobs["items/ds/DS-1.md"])
	}
	// Immediate read & ReadBlob see the overlay before background push finishes.
	b, sha, err := ar.ReadFile(context.Background(), res.SHA, "items/ds/DS-1.md")
	if err != nil || string(b) != "hello" || sha != expectedSHA {
		t.Fatalf("overlay read failed: %v %q %q", err, string(b), sha)
	}
	if blob, berr := ar.ReadBlob(context.Background(), expectedSHA); berr != nil || string(blob) != "hello" {
		t.Fatalf("overlay ReadBlob failed: %v %q", berr, string(blob))
	}
	ar.Close()
	if inner.commits.Load() != 1 {
		t.Fatalf("expected 1 background commit after Close, got %d", inner.commits.Load())
	}
}
