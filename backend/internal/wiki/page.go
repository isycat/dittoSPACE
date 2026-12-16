// Package wiki is the global wiki: one space per project (made automatically
// for every project in config/projects.yaml) plus a Shared space, with
// Confluence-style nested pages. Pages are markdown files with YAML front
// matter in the data repo, so git history is page history:
//
//	wiki/<space>/_home.md            the space's home page (path "")
//	wiki/<space>/<a>/<b>.md          page a/b, a child of page a
//
// A page can have child pages whether or not it has a file of its own; a
// folder without a file is shown as an empty page that can be written.
package wiki

import (
	"bytes"
	"fmt"
	"regexp"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

const (
	// SharedSpace is the cross-project space (not a project). Its folder is
	// wiki/_shared; the leading underscore keeps it clear of project ids.
	SharedSpace = "_shared"
	homeFile    = "_home"
	// MaxBody is the largest page body (DS-2 plan: 64 KB per page).
	MaxBody  = 64 << 10
	MaxTitle = 160
	MaxDepth = 8
	maxSeg   = 64
)

// Kinds a page can have (DS-2). "" is a plain page.
var Kinds = []string{"page", "design", "decision", "process", "note"}

// Statuses for decision pages.
var Statuses = []string{"proposed", "accepted", "superseded"}

var segRe = regexp.MustCompile(`^[a-z0-9][a-z0-9._-]*$`)

// CleanPath normalises a page path ("/Design/Sketcher/" → "design/sketcher")
// and checks it. "" is the space home.
func CleanPath(p string) (string, error) {
	p = strings.Trim(strings.TrimSpace(p), "/")
	p = strings.TrimSuffix(p, ".md")
	if p == "" {
		return "", nil
	}
	segs := strings.Split(strings.ToLower(p), "/")
	if len(segs) > MaxDepth {
		return "", fmt.Errorf("path %q is deeper than %d levels", p, MaxDepth)
	}
	for i, s := range segs {
		s = strings.ReplaceAll(strings.TrimSpace(s), " ", "-")
		segs[i] = s
		if len(s) > maxSeg || !segRe.MatchString(s) || strings.Contains(s, "..") {
			return "", fmt.Errorf("path segment %q: use lowercase letters, digits, '-', '_' and '.', starting with a letter or digit, at most %d characters", s, maxSeg)
		}
	}
	return strings.Join(segs, "/"), nil
}

// Slug turns a title into a path segment ("Constraint solver!" → "constraint-solver").
func Slug(title string) string {
	var b strings.Builder
	dash := false
	for _, r := range strings.ToLower(title) {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			b.WriteRune(r)
			dash = false
		default:
			if b.Len() > 0 && !dash {
				b.WriteByte('-')
				dash = true
			}
		}
		if b.Len() >= 48 {
			break
		}
	}
	return strings.Trim(b.String(), "-")
}

// FilePath is a page's file in the data repo.
func FilePath(space, path string) string {
	if path == "" {
		return "wiki/" + space + "/" + homeFile + ".md"
	}
	return "wiki/" + space + "/" + path + ".md"
}

// parseFilePath is the inverse of FilePath.
func parseFilePath(f string) (space, path string, ok bool) {
	rest, ok := strings.CutPrefix(f, "wiki/")
	if !ok || !strings.HasSuffix(rest, ".md") {
		return "", "", false
	}
	rest = strings.TrimSuffix(rest, ".md")
	space, path, ok = strings.Cut(rest, "/")
	if !ok || space == "" {
		return "", "", false
	}
	if path == homeFile {
		return space, "", true
	}
	if p, err := CleanPath(path); err != nil || p != path {
		return "", "", false
	}
	return space, path, true
}

// Front is a page's front matter.
type Front struct {
	Title        string   `yaml:"title" json:"title"`
	Kind         string   `yaml:"kind,omitempty" json:"kind,omitempty"`
	Tags         []string `yaml:"tags,omitempty" json:"tags,omitempty"`
	Status       string   `yaml:"status,omitempty" json:"status,omitempty"`
	SupersededBy string   `yaml:"superseded_by,omitempty" json:"superseded_by,omitempty"`
	MovedTo      string   `yaml:"moved_to,omitempty" json:"moved_to,omitempty"`
	Created      string   `yaml:"created,omitempty" json:"created,omitempty"`
	Updated      string   `yaml:"updated,omitempty" json:"updated,omitempty"`
	Authors      []string `yaml:"authors,omitempty" json:"authors,omitempty"`
}

// parsePage splits a page file. A file without front matter is all body
// (pages written by hand on github.com still show).
func parsePage(b []byte) (Front, string, error) {
	s := strings.ReplaceAll(string(b), "\r\n", "\n")
	if !strings.HasPrefix(s, "---\n") {
		return Front{}, s, nil
	}
	end := strings.Index(s[4:], "\n---")
	if end < 0 {
		return Front{}, s, fmt.Errorf("front matter is not closed with ---")
	}
	head := s[4 : 4+end]
	body := s[4+end+4:]
	body = strings.TrimPrefix(body, "\n")
	var f Front
	if err := yaml.Unmarshal([]byte(head), &f); err != nil {
		return Front{}, s, fmt.Errorf("front matter: %w", err)
	}
	return f, body, nil
}

// renderPage writes a page file.
func renderPage(f Front, body string) []byte {
	var buf bytes.Buffer
	buf.WriteString("---\n")
	enc := yaml.NewEncoder(&buf)
	enc.SetIndent(2)
	_ = enc.Encode(f)
	_ = enc.Close()
	buf.WriteString("---\n")
	body = strings.TrimLeft(body, "\n")
	buf.WriteString(body)
	if body != "" && !strings.HasSuffix(body, "\n") {
		buf.WriteByte('\n')
	}
	return buf.Bytes()
}

// defaultTitle is the title of a page without one: its last segment, spaced out.
func defaultTitle(path string) string {
	if path == "" {
		return "Home"
	}
	seg := path[strings.LastIndex(path, "/")+1:]
	seg = strings.NewReplacer("-", " ", "_", " ").Replace(seg)
	if seg == "" {
		return path
	}
	return strings.ToUpper(seg[:1]) + seg[1:]
}

func stamp(t time.Time) string { return t.UTC().Format("2006-01-02 15:04Z") }

func parent(path string) string {
	if i := strings.LastIndex(path, "/"); i >= 0 {
		return path[:i]
	}
	return ""
}
