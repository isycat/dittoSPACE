package gitstore

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"strings"
	"testing"
)

func TestBlobSHAMatchesGit(t *testing.T) {
	content := "---\nid: CAD-1\n---\nhello 👍\n"
	cmd := exec.Command("git", "hash-object", "--stdin")
	cmd.Stdin = strings.NewReader(content)
	out, err := cmd.Output()
	if err != nil {
		t.Fatal(err)
	}
	if got := BlobSHA([]byte(content)); got != strings.TrimSpace(string(out)) {
		t.Fatalf("BlobSHA %s, git %s", got, out)
	}
}

// Fake-server checks of request shapes and status mapping. These test our
// reading of the GitHub API, not GitHub itself.
func TestGitHubCommitShapesAndConflicts(t *testing.T) {
	var refStatus, contentsStatus = 200, 201
	var tree map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer tok" {
			t.Errorf("missing token on %s", r.URL.Path)
		}
		b, _ := io.ReadAll(r.Body)
		switch {
		case r.Method == "GET" && strings.HasSuffix(r.URL.Path, "/git/commits/p1"):
			io.WriteString(w, `{"sha":"p1","tree":{"sha":"t1"}}`)
		case r.Method == "POST" && strings.HasSuffix(r.URL.Path, "/git/trees"):
			json.Unmarshal(b, &tree)
			io.WriteString(w, `{"sha":"t2"}`)
		case r.Method == "POST" && strings.HasSuffix(r.URL.Path, "/git/commits"):
			io.WriteString(w, `{"sha":"c2"}`)
		case r.Method == "PATCH" && strings.HasSuffix(r.URL.Path, "/git/refs/heads/main"):
			if !strings.Contains(string(b), `"force":false`) {
				t.Error("ref update must not force")
			}
			w.WriteHeader(refStatus)
			io.WriteString(w, `{}`)
		case r.Method == "PUT" && strings.Contains(r.URL.Path, "/contents/items/"):
			w.WriteHeader(contentsStatus)
			io.WriteString(w, `{"content":{"sha":"b9"},"commit":{"sha":"c9","parents":[{"sha":"p0"}]}}`)
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
			w.WriteHeader(500)
		}
	}))
	defer srv.Close()
	g := &GitHub{Owner: "o", Repo: "r", Branch: "main", BaseURL: srv.URL,
		Token: func(context.Context) (string, error) { return "tok", nil }}
	ctx := context.Background()
	two := CommitRequest{Parent: "p1", Message: "m", AuthorName: "ella", AuthorEmail: "e@x",
		Files: []FileChange{{Path: "items/a/A-1.md", Content: []byte("x")}, {Path: "items/a/A-2.md"}}}
	res, err := g.Commit(ctx, two)
	if err != nil || res.SHA != "c2" || res.Blobs["items/a/A-1.md"] != BlobSHA([]byte("x")) {
		t.Fatal(res, err)
	}
	if tree["base_tree"] != "t1" {
		t.Fatal(tree)
	}
	entries := tree["tree"].([]any)
	if del := entries[1].(map[string]any); del["sha"] != nil || del["content"] != nil {
		t.Fatalf("delete entry %v", del)
	}
	if _, has := entries[1].(map[string]any)["sha"]; !has {
		t.Fatal("delete entry needs an explicit null sha")
	}
	refStatus = 422
	if _, err := g.Commit(ctx, two); !errors.Is(err, ErrConflict) {
		t.Fatalf("422 on ref update: %v", err)
	}
	one := CommitRequest{Parent: "p1", Files: []FileChange{{Path: "items/a/A-1.md", Content: []byte("y"), BaseBlob: "b1"}}}
	res, err = g.Commit(ctx, one)
	if err != nil || res.Parent != "p0" || res.Blobs["items/a/A-1.md"] != "b9" {
		t.Fatal(res, err)
	}
	contentsStatus = 409
	if _, err := g.Commit(ctx, one); !errors.Is(err, ErrConflict) {
		t.Fatalf("409 on contents: %v", err)
	}
}
