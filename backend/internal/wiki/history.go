package wiki

import (
	"context"
	"errors"
	"strings"

	"github.com/sergi/go-diff/diffmatchpatch"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// History lists the commits that changed a page, newest first (git history
// is page history). Renames are not followed: a moved page's history before
// the move is on its old path, which keeps a redirect stub.
func (s *Service) History(ctx context.Context, space, path string, limit int) ([]gitstore.CommitInfo, error) {
	path, err := CleanPath(path)
	if err != nil {
		return nil, errf(CodeInvalid, "%s", err)
	}
	h, ok := s.Remote.(gitstore.Historian)
	if !ok {
		return nil, errf(CodeBusy, "this data repo cannot list history")
	}
	out, err := h.FileLog(ctx, FilePath(space, path), limit)
	if out == nil && err == nil {
		out = []gitstore.CommitInfo{}
	}
	return out, err
}

// Version reads a page as it was at a commit.
func (s *Service) Version(ctx context.Context, space, path, commit string) (*Page, error) {
	path, err := CleanPath(path)
	if err != nil {
		return nil, errf(CodeInvalid, "%s", err)
	}
	if !isSHA(commit) {
		return nil, errf(CodeInvalid, "commit must be a full commit sha")
	}
	b, blob, err := s.Remote.ReadFile(ctx, commit, FilePath(space, path))
	if errors.Is(err, gitstore.ErrNotFound) {
		return nil, errf(CodeNotFound, "page %s did not exist at %s", orHome(path), commit[:7])
	}
	if err != nil {
		return nil, err
	}
	return makePage(space, path, blob, b), nil
}

func isSHA(s string) bool {
	if len(s) != 40 {
		return false
	}
	for _, c := range s {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			return false
		}
	}
	return true
}

// DiffLine is one line of a line diff: op is "=", "+" or "-".
type DiffLine struct {
	Op   string `json:"op"`
	Text string `json:"text"`
}

// Diff is a line diff between two texts (go-diff, MIT, line mode).
func Diff(a, b string) []DiffLine {
	dmp := diffmatchpatch.New()
	ca, cb, lines := dmp.DiffLinesToChars(a, b)
	diffs := dmp.DiffCharsToLines(dmp.DiffMain(ca, cb, false), lines)
	var out []DiffLine
	for _, d := range diffs {
		op := "="
		switch d.Type {
		case diffmatchpatch.DiffInsert:
			op = "+"
		case diffmatchpatch.DiffDelete:
			op = "-"
		}
		text := strings.TrimSuffix(d.Text, "\n")
		for _, l := range strings.Split(text, "\n") {
			out = append(out, DiffLine{op, l})
		}
	}
	return out
}

// fileText is a page file as one text (front matter and body), for diffs.
func fileText(p *Page) string {
	if p == nil {
		return ""
	}
	return string(renderPage(p.Front, p.Body))
}

// DiffAt diffs a page at a commit against the version before it (the
// previous commit in its history), or against nothing for the first one.
func (s *Service) DiffAt(ctx context.Context, space, path, commit string) ([]DiffLine, error) {
	cur, err := s.Version(ctx, space, path, commit)
	if err != nil && Code(err) != CodeNotFound {
		return nil, err
	}
	hist, err := s.History(ctx, space, path, 100)
	if err != nil {
		return nil, err
	}
	var prev *Page
	for i, c := range hist {
		if c.SHA == commit && i+1 < len(hist) {
			prev, _ = s.Version(ctx, space, path, hist[i+1].SHA)
			break
		}
	}
	return Diff(fileText(prev), fileText(cur)), nil
}
