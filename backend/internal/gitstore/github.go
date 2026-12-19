package gitstore

import (
	"bytes"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"unicode/utf8"
)

// GitHub is the production Remote: the data repo through the GitHub REST API,
// authenticated as the dittospace-data App installation (spec §7).
//
// Status: written to the spec, tested only against a fake server. Not yet run
// against a real repo, so every GitHub behaviour below marked [I] is
// unverified until proof 6 runs on a real test repo (needs the owner's go
// ahead to create the repo and the App).
type GitHub struct {
	Owner, Repo, Branch string
	BaseURL             string                                    // default https://api.github.com
	Token               func(ctx context.Context) (string, error) // installation access token
	HTTP                *http.Client
}

type ghError struct {
	Status int
	Body   string
}

func (e *ghError) Error() string { return fmt.Sprintf("github: HTTP %d: %s", e.Status, e.Body) }

// send makes one authenticated API request. The caller closes the body.
func (g *GitHub) send(ctx context.Context, method, path string, in any) (*http.Response, error) {
	base := g.BaseURL
	if base == "" {
		base = "https://api.github.com"
	}
	var body io.Reader
	if in != nil {
		b, err := json.Marshal(in)
		if err != nil {
			return nil, err
		}
		body = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, base+"/repos/"+g.Owner+"/"+g.Repo+path, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("X-GitHub-Api-Version", "2022-11-28")
	if g.Token != nil {
		tok, err := g.Token(ctx)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	hc := g.HTTP
	if hc == nil {
		hc = http.DefaultClient
	}
	return hc.Do(req)
}

func (g *GitHub) do(ctx context.Context, method, path string, in, out any) error {
	resp, err := g.send(ctx, method, path, in)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
	if resp.StatusCode >= 300 {
		return &ghError{resp.StatusCode, strings.TrimSpace(string(b))}
	}
	if out != nil {
		return json.Unmarshal(b, out)
	}
	return nil
}

func status(err error) int {
	if e, ok := err.(*ghError); ok {
		return e.Status
	}
	return 0
}

func esc(path string) string {
	parts := strings.Split(path, "/")
	for i, p := range parts {
		parts[i] = url.PathEscape(p)
	}
	return strings.Join(parts, "/")
}

func (g *GitHub) Head(ctx context.Context) (string, error) {
	var ref struct {
		Object struct{ SHA string } `json:"object"`
	}
	err := g.do(ctx, "GET", "/git/ref/heads/"+esc(g.Branch), nil, &ref)
	if s := status(err); s == 404 || s == 409 { // [I] 409 "Git Repository is empty"
		return "", nil
	}
	return ref.Object.SHA, err
}

func (g *GitHub) ReadFile(ctx context.Context, commit, path string) ([]byte, string, error) {
	if commit == "" {
		return nil, "", ErrNotFound
	}
	var f struct {
		SHA, Content, Encoding string
		Type                   string
	}
	err := g.do(ctx, "GET", "/contents/"+esc(path)+"?ref="+url.QueryEscape(commit), nil, &f)
	if status(err) == 404 {
		return nil, "", ErrNotFound
	}
	if err != nil {
		return nil, "", err
	}
	if f.Type != "file" {
		return nil, "", ErrNotFound
	}
	if f.Encoding != "base64" { // [I] files over 1 MB come back without content; items are far smaller
		b, err := g.ReadBlob(ctx, f.SHA)
		return b, f.SHA, err
	}
	b, err := base64.StdEncoding.DecodeString(strings.ReplaceAll(f.Content, "\n", ""))
	return b, f.SHA, err
}

func (g *GitHub) ReadBlob(ctx context.Context, sha string) ([]byte, error) {
	var b struct{ Content, Encoding string }
	err := g.do(ctx, "GET", "/git/blobs/"+url.PathEscape(sha), nil, &b)
	if s := status(err); s == 404 || s == 422 {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	return base64.StdEncoding.DecodeString(strings.ReplaceAll(b.Content, "\n", ""))
}

// BlobSHA is git's blob id for content, so the writer knows new blob shas
// without another API call.
func BlobSHA(content []byte) string {
	h := sha1.New()
	fmt.Fprintf(h, "blob %d\x00", len(content))
	h.Write(content)
	return hex.EncodeToString(h.Sum(nil))
}

type ghCommit struct {
	SHA     string `json:"sha"`
	Parents []struct {
		SHA string `json:"sha"`
	} `json:"parents"`
	Tree struct {
		SHA string `json:"sha"`
	} `json:"tree"`
}

type ghAuthor struct {
	Name  string `json:"name"`
	Email string `json:"email"`
}

// Commit: one file = one Contents PUT/DELETE with the file's blob sha as the
// check (it lands on top of the branch even if other files moved, so Parent
// in the result can differ from the request). Two or more files = one Git
// Data commit (tree → commit → non-force ref update). Spec §7.
// 409 (Contents, sha mismatch) and 422 (ref update not a fast forward) map
// to ErrConflict [V review E10 for the retry rule; exact codes I].
func (g *GitHub) Commit(ctx context.Context, c CommitRequest) (CommitResult, error) {
	author := &ghAuthor{c.AuthorName, c.AuthorEmail}
	if len(c.Files) == 1 && (c.Parent != "" || c.Files[0].Content != nil) { // Contents PUT also works on an empty repo, where the Git Data API answers 409 [I]
		return g.commitContents(ctx, c, author)
	}
	res := CommitResult{Parent: c.Parent, Blobs: map[string]string{}}
	tree := struct {
		BaseTree string           `json:"base_tree,omitempty"`
		Tree     []map[string]any `json:"tree"`
	}{}
	if c.Parent != "" {
		var pc ghCommit
		if err := g.do(ctx, "GET", "/git/commits/"+c.Parent, nil, &pc); err != nil {
			return res, err
		}
		tree.BaseTree = pc.Tree.SHA
	}
	for _, f := range c.Files {
		e := map[string]any{"path": f.Path, "mode": "100644", "type": "blob"}
		if f.Content == nil {
			e["sha"] = nil // an explicit null sha deletes the path [I]
			res.Blobs[f.Path] = ""
		} else if !utf8.Valid(f.Content) {
			// GitHub's /git/trees inline "content" is UTF-8 JSON; binary files
			// (such as PNG/WebP/JPEG project icons) must be created via
			// POST /git/blobs with base64 encoding and referenced by sha so
			// non-UTF-8 bytes are not replaced with U+FFFD.
			var bl struct{ SHA string }
			if err := g.do(ctx, "POST", "/git/blobs", map[string]any{
				"content":  base64.StdEncoding.EncodeToString(f.Content),
				"encoding": "base64",
			}, &bl); err != nil {
				return res, err
			}
			e["sha"] = bl.SHA
			res.Blobs[f.Path] = bl.SHA
		} else {
			e["content"] = string(f.Content)
			res.Blobs[f.Path] = BlobSHA(f.Content)
		}
		tree.Tree = append(tree.Tree, e)
	}
	var t struct{ SHA string }
	if err := g.do(ctx, "POST", "/git/trees", tree, &t); err != nil {
		return res, err
	}
	commit := map[string]any{"message": c.Message, "tree": t.SHA, "author": author, "parents": []string{}}
	if c.Parent != "" {
		commit["parents"] = []string{c.Parent}
	}
	var nc ghCommit
	if err := g.do(ctx, "POST", "/git/commits", commit, &nc); err != nil {
		return res, err
	}
	res.SHA = nc.SHA
	var err error
	if c.Parent == "" {
		err = g.do(ctx, "POST", "/git/refs", map[string]any{"ref": "refs/heads/" + g.Branch, "sha": nc.SHA}, nil)
	} else {
		err = g.do(ctx, "PATCH", "/git/refs/heads/"+esc(g.Branch), map[string]any{"sha": nc.SHA, "force": false}, nil)
	}
	if s := status(err); s == 422 || s == 409 {
		return CommitResult{}, ErrConflict
	}
	return res, err
}

func (g *GitHub) commitContents(ctx context.Context, c CommitRequest, author *ghAuthor) (CommitResult, error) {
	f := c.Files[0]
	body := map[string]any{"message": c.Message, "branch": g.Branch, "author": author}
	if f.BaseBlob != "" {
		body["sha"] = f.BaseBlob
	}
	method := "PUT"
	if f.Content == nil {
		method = "DELETE"
	} else {
		body["content"] = base64.StdEncoding.EncodeToString(f.Content)
	}
	var out struct {
		Content *struct{ SHA string } `json:"content"`
		Commit  ghCommit              `json:"commit"`
	}
	err := g.do(ctx, method, "/contents/"+esc(f.Path), body, &out)
	if s := status(err); s == 409 || s == 422 {
		return CommitResult{}, ErrConflict
	}
	if err != nil {
		return CommitResult{}, err
	}
	res := CommitResult{SHA: out.Commit.SHA, Blobs: map[string]string{f.Path: ""}}
	if out.Content != nil {
		res.Blobs[f.Path] = out.Content.SHA
	}
	if len(out.Commit.Parents) > 0 {
		res.Parent = out.Commit.Parents[0].SHA
	}
	return res, nil
}

// compareFileCap: GitHub's compare lists at most this many files [I: 300 per
// the REST docs as remembered; confirm]. A comparison that hits it is
// treated as truncated and the reconciler rebuilds from the tree instead.
const compareFileCap = 300

func (g *GitHub) Compare(ctx context.Context, base, head string) (Comparison, error) {
	var out struct {
		Status string `json:"status"`
		Files  []struct {
			Filename         string `json:"filename"`
			PreviousFilename string `json:"previous_filename"`
			Status           string `json:"status"`
		} `json:"files"`
	}
	if err := g.do(ctx, "GET", "/compare/"+url.PathEscape(base)+"..."+url.PathEscape(head)+"?per_page=100", nil, &out); err != nil {
		return Comparison{}, err
	}
	c := Comparison{Status: out.Status, Truncated: len(out.Files) >= compareFileCap}
	for _, f := range out.Files {
		st := f.Status
		if st == "changed" || st == "copied" || st == "unchanged" {
			st = "modified"
		}
		c.Files = append(c.Files, ChangedFile{Path: f.Filename, PreviousPath: f.PreviousFilename, Status: st})
	}
	return c, nil
}

func (g *GitHub) ListFiles(ctx context.Context, commit, prefix string) (map[string]string, error) {
	out := map[string]string{}
	if commit == "" {
		return out, nil
	}
	var t struct {
		Tree []struct {
			Path, Type, SHA string
		} `json:"tree"`
		Truncated bool `json:"truncated"`
	}
	if err := g.do(ctx, "GET", "/git/trees/"+url.PathEscape(commit)+"?recursive=1", nil, &t); err != nil {
		return nil, err
	}
	if t.Truncated { // [V review E10: directory reads via the Trees API]; truncation limit [I]
		return nil, fmt.Errorf("github: tree listing for %s is truncated", commit)
	}
	for _, e := range t.Tree {
		if e.Type == "blob" && strings.HasPrefix(e.Path, prefix) {
			out[e.Path] = e.SHA
		}
	}
	return out, nil
}
