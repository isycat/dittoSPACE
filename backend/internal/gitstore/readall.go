package gitstore

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
)

// File is one file at a commit.
type File struct {
	Content []byte
	BlobSHA string
}

// ReadAll returns every file under prefix at a commit. On GitHub this is one
// archive download: a request per file takes minutes for a full backlog and
// would run into GitHub's rate limits.
func ReadAll(ctx context.Context, r Remote, commit string, prefixes ...string) (map[string]File, error) {
	if ar, ok := r.(*AsyncRemote); ok {
		return ar.readAll(ctx, commit, prefixes)
	}
	if g, ok := r.(*GitHub); ok {
		return g.readArchive(ctx, commit, prefixes)
	}
	out := map[string]File{}
	for _, prefix := range prefixes {
		list, err := r.ListFiles(ctx, commit, prefix)
		if err != nil {
			return nil, err
		}
		for path := range list {
			b, sha, err := r.ReadFile(ctx, commit, path)
			if err != nil {
				return nil, err
			}
			out[path] = File{b, sha}
		}
	}
	return out, nil
}

func hasAnyPrefix(path string, prefixes []string) bool {
	for _, p := range prefixes {
		if strings.HasPrefix(path, p) {
			return true
		}
	}
	return false
}

func (g *GitHub) readArchive(ctx context.Context, commit string, prefixes []string) (map[string]File, error) {
	out := map[string]File{}
	if commit == "" {
		return out, nil
	}
	resp, err := g.send(ctx, http.MethodGet, "/tarball/"+url.PathEscape(commit), nil)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<10))
		return nil, &ghError{resp.StatusCode, strings.TrimSpace(string(b))}
	}
	zr, err := gzip.NewReader(resp.Body)
	if err != nil {
		return nil, err
	}
	tr := tar.NewReader(zr)
	for {
		h, err := tr.Next()
		if errors.Is(err, io.EOF) {
			return out, nil
		}
		if err != nil {
			return nil, err
		}
		// Entries sit in one top folder, "<owner>-<repo>-<sha>/".
		_, path, ok := strings.Cut(h.Name, "/")
		if !ok || h.Typeflag != tar.TypeReg || !hasAnyPrefix(path, prefixes) {
			continue
		}
		b, err := io.ReadAll(tr)
		if err != nil {
			return nil, err
		}
		out[path] = File{b, BlobSHA(b)}
	}
}
