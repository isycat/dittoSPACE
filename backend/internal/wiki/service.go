package wiki

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Error codes (same words as the backlog's, so MCP and web share them).
const (
	CodeInvalid  = "invalid"
	CodeNotFound = "not_found"
	CodeStale    = "stale_sha"
	CodeExists   = "exists"
	CodeTooLarge = "too_large"
	CodeBusy     = "unavailable"
)

// Error is a wiki error with a code.
type Error struct {
	Code string
	Msg  string
	// Current is set for stale_sha: the page as it is now.
	Current *Page
}

func (e *Error) Error() string { return e.Code + ": " + e.Msg }

func errf(code, f string, a ...any) error { return &Error{Code: code, Msg: fmt.Sprintf(f, a...)} }

// Code returns an error's code ("unavailable" for anything else).
func Code(err error) string {
	var e *Error
	if errors.As(err, &e) {
		return e.Code
	}
	return CodeBusy
}

// SpaceInfo is one space as the service needs it.
type SpaceInfo struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Icon      string `json:"icon,omitempty"`
	IconImage string `json:"icon_image,omitempty"`
	Shared    bool   `json:"shared"` // the cross-project space
}

// Page is one page in the index.
type Page struct {
	Space string `json:"space"`
	Path  string `json:"path"`
	Front Front  `json:"front"`
	Body  string `json:"body_md"`
	SHA   string `json:"sha"` // blob sha; base_sha for the next write. "" = no file (folder only).
	// Invalid is set when the file could not be parsed; Body then holds the raw file.
	Invalid string `json:"invalid,omitempty"`
	links   []string
	lower   string
}

// Title is the page title, or one made from the path.
func (p *Page) Title() string {
	if p.Front.Title != "" {
		return p.Front.Title
	}
	return defaultTitle(p.Path)
}

func key(space, path string) string { return space + "/" + path }

// Service keeps an in-memory index of every page, built from git on first
// use, patched after its own writes, and rebuilt when the data repo moved
// under it (checked at most once a minute, and on Reload from the push hook).
type Service struct {
	Remote gitstore.Remote
	// Spaces lists the projects; every project gets a space automatically.
	Spaces func(ctx context.Context) ([]SpaceInfo, error)
	// Item resolves an item id to its project (links in pages). May be nil.
	Item func(id string) (string, bool)
	// ItemBacklinks returns backlog items that link to (space, path). May be nil.
	ItemBacklinks func(ctx context.Context, space, path string) []ItemRef
	// Changed is told about every write (events, mentions). May be nil.
	Changed func(ctx context.Context, ev ChangeEvent)
	Now     func() time.Time
	Log     *slog.Logger
	// CheckEvery is how often reads look for outside pushes (default 1 min).
	CheckEvery time.Duration

	mu      sync.Mutex
	writeMu sync.Mutex
	loaded  bool
	head    string
	checked time.Time
	pages   map[string]*Page
}

// ChangeEvent describes one write.
type ChangeEvent struct {
	Space, Path, Title string
	What               string // created, edited, moved, deleted
	NewPath            string // moves
	By                 gitstore.Actor
	Mentions           []string // @ids added by this write
	Commit             string
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) log() *slog.Logger {
	if s.Log != nil {
		return s.Log
	}
	return slog.Default()
}

// Reload drops the index; the next call rebuilds it from git.
func (s *Service) Reload() {
	s.mu.Lock()
	s.loaded = false
	s.mu.Unlock()
}

func (s *Service) ensure(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	every := s.CheckEvery
	if every == 0 {
		every = time.Minute
	}
	if s.loaded && s.now().Sub(s.checked) < every {
		return nil
	}
	head, err := s.Remote.Head(ctx)
	if err != nil {
		if s.loaded {
			s.log().Warn("wiki: head check failed; serving cached index", "err", err)
			return nil
		}
		return err
	}
	s.checked = s.now()
	if s.loaded && head == s.head {
		return nil
	}
	files, err := gitstore.ReadAll(ctx, s.Remote, head, "wiki/")
	if err != nil {
		if s.loaded {
			s.log().Warn("wiki: reload failed; serving cached index", "err", err)
			return nil
		}
		return err
	}
	pages := map[string]*Page{}
	for f, c := range files {
		space, path, ok := parseFilePath(f)
		if !ok {
			continue
		}
		pages[key(space, path)] = makePage(space, path, c.BlobSHA, c.Content)
	}
	s.pages, s.head, s.loaded = pages, head, true
	return nil
}

func makePage(space, path, sha string, b []byte) *Page {
	p := &Page{Space: space, Path: path, SHA: sha}
	f, body, err := parsePage(b)
	if err != nil {
		p.Invalid = err.Error()
	}
	p.Front, p.Body = f, body
	p.links = linkTargets(space, body)
	p.lower = strings.ToLower(p.Title() + "\n" + body)
	return p
}

// SpaceList returns every space: Shared first, then one per project.
func (s *Service) SpaceList(ctx context.Context) ([]SpaceInfo, error) {
	out := []SpaceInfo{{ID: SharedSpace, Name: "ditto.", Icon: "🌐", Shared: true}}
	if s.Spaces != nil {
		ps, err := s.Spaces(ctx)
		if err != nil {
			return nil, err
		}
		out = append(out, ps...)
	}
	return out, nil
}

// Space finds a space by id ("shared" is accepted for the Shared space).
func (s *Service) Space(ctx context.Context, id string) (SpaceInfo, error) {
	id = strings.ToLower(strings.TrimSpace(id))
	if id == "shared" {
		id = SharedSpace
	}
	ss, err := s.SpaceList(ctx)
	if err != nil {
		return SpaceInfo{}, err
	}
	for _, x := range ss {
		if x.ID == id {
			return x, nil
		}
	}
	for _, x := range ss {
		if strings.EqualFold(x.Name, id) {
			return x, nil
		}
	}
	return SpaceInfo{}, errf(CodeNotFound, "no wiki space %q (every project has one, plus shared)", id)
}

// TreeEntry is one node of a space's page tree. Pages that only exist as a
// folder (children but no file) have Folder set and no SHA.
type TreeEntry struct {
	Path     string   `json:"path"`
	Title    string   `json:"title"`
	Kind     string   `json:"kind,omitempty"`
	Status   string   `json:"status,omitempty"`
	Tags     []string `json:"tags,omitempty"`
	Updated  string   `json:"updated,omitempty"`
	Folder   bool     `json:"folder,omitempty"`
	Children int      `json:"children"`
}

// Tree lists a space's pages (home excluded), parents before children,
// siblings by title. prefix limits it to a subtree.
func (s *Service) Tree(ctx context.Context, space, prefix string) ([]TreeEntry, string, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, "", err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	nodes := map[string]*TreeEntry{}
	for _, p := range s.pages {
		if p.Space != space || p.Path == "" || p.Front.MovedTo != "" {
			continue
		}
		nodes[p.Path] = &TreeEntry{Path: p.Path, Title: p.Title(), Kind: p.Front.Kind, Status: p.Front.Status, Tags: p.Front.Tags, Updated: p.Front.Updated}
	}
	// Folders: every ancestor of a page is in the tree.
	for path := range nodes {
		for a := parent(path); a != ""; a = parent(a) {
			if _, ok := nodes[a]; !ok {
				nodes[a] = &TreeEntry{Path: a, Title: defaultTitle(a), Folder: true}
			}
		}
	}
	for path := range nodes {
		if a := parent(path); a != "" {
			nodes[a].Children++
		}
	}
	var out []TreeEntry
	for _, n := range nodes {
		if prefix != "" && n.Path != prefix && !strings.HasPrefix(n.Path, prefix+"/") {
			continue
		}
		out = append(out, *n)
	}
	sortTree(out)
	return out, s.head, nil
}

// sortTree orders entries depth-first: each parent, then its children by title.
func sortTree(es []TreeEntry) {
	titles := map[string]string{}
	for _, e := range es {
		titles[e.Path] = strings.ToLower(e.Title)
	}
	sortKey := func(p string) []string {
		segs := strings.Split(p, "/")
		k := make([]string, len(segs))
		for i := range segs {
			pp := strings.Join(segs[:i+1], "/")
			t, ok := titles[pp]
			if !ok {
				t = segs[i]
			}
			k[i] = t + "\x00" + segs[i]
		}
		return k
	}
	sort.Slice(es, func(i, j int) bool { return slices.Compare(sortKey(es[i].Path), sortKey(es[j].Path)) < 0 })
}

// ItemRef is a backlog item linking to a wiki page (derived backlink, DS-19).
type ItemRef struct {
	Project string `json:"project"`
	ID      string `json:"id"`
	Title   string `json:"title"`
	State   string `json:"state"`
}

// View is one page as read: the page, rendered HTML and its neighbourhood.
type View struct {
	*Page
	Title         string      `json:"title"`
	HTML          string      `json:"html"`
	TOC           []Heading   `json:"toc"`
	Exists        bool        `json:"exists"` // a file exists (false: folder only, or a new page)
	Children      []TreeEntry `json:"children"`
	Breadcrumbs   []Crumb     `json:"breadcrumbs"`
	Backlinks     []Crumb     `json:"backlinks"`
	ItemBacklinks []ItemRef   `json:"item_backlinks,omitempty"`
	Head          string      `json:"head_sha"`
}

// Crumb is a link to a page.
type Crumb struct {
	Space string `json:"space"`
	Path  string `json:"path"`
	Title string `json:"title"`
}

// Get reads a page. A path that does not exist but has children returns a
// folder view (Exists false); a path with neither is not_found. A moved page
// returns its stub (Front.MovedTo set) so callers can redirect.
func (s *Service) Get(ctx context.Context, space, path string, render bool) (*View, error) {
	path, err := CleanPath(path)
	if err != nil {
		return nil, errf(CodeInvalid, "%s", err)
	}
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	p, ok := s.pages[key(space, path)]
	var children []TreeEntry
	for _, c := range s.pages {
		if c.Space == space && c.Path != "" && parent(c.Path) == path && c.Front.MovedTo == "" {
			children = append(children, TreeEntry{Path: c.Path, Title: c.Title(), Kind: c.Front.Kind, Updated: c.Front.Updated})
		}
	}
	// Folder-only children (grandchildren without a file in between).
	seen := map[string]bool{}
	for _, c := range children {
		seen[c.Path] = true
	}
	for _, c := range s.pages {
		if c.Space != space || c.Front.MovedTo != "" || !strings.HasPrefix(c.Path, prefixOf(path)) || c.Path == path {
			continue
		}
		rest := strings.TrimPrefix(c.Path, prefixOf(path))
		first, _, deeper := strings.Cut(rest, "/")
		cp := prefixOf(path) + first
		if deeper && !seen[cp] {
			seen[cp] = true
			children = append(children, TreeEntry{Path: cp, Title: defaultTitle(cp), Folder: true})
		}
	}
	var back []Crumb
	target := key(space, path)
	for _, o := range s.pages {
		if o.Front.MovedTo == "" && slices.Contains(o.links, target) && !(o.Space == space && o.Path == path) {
			back = append(back, Crumb{o.Space, o.Path, o.Title()})
		}
	}
	var crumbs []Crumb
	if path != "" {
		segs := strings.Split(path, "/")
		for i := 0; i < len(segs)-1; i++ {
			a := strings.Join(segs[:i+1], "/")
			t := defaultTitle(a)
			if ap, ok := s.pages[key(space, a)]; ok {
				t = ap.Title()
			}
			crumbs = append(crumbs, Crumb{space, a, t})
		}
	}
	head := s.head
	s.mu.Unlock()

	if !ok {
		if len(children) == 0 && path != "" {
			return nil, errf(CodeNotFound, "no page %s in space %s", path, space)
		}
		p = &Page{Space: space, Path: path}
	}
	sortTree(children)
	sort.Slice(back, func(i, j int) bool { return back[i].Title < back[j].Title })
	v := &View{Page: p, Title: p.Title(), Exists: ok, Children: children, Breadcrumbs: crumbs, Backlinks: back, Head: head}
	if s.ItemBacklinks != nil {
		v.ItemBacklinks = s.ItemBacklinks(ctx, space, path)
	}
	if render {
		v.HTML, v.TOC = Render(p.Body, s.resolver(space))
	}
	if v.Children == nil {
		v.Children = []TreeEntry{}
	}
	return v, nil
}

func prefixOf(path string) string {
	if path == "" {
		return ""
	}
	return path + "/"
}

func (s *Service) resolver(space string) *Resolver {
	return &Resolver{Space: space, Item: s.Item, Page: func(sp, p string) bool {
		s.mu.Lock()
		defer s.mu.Unlock()
		if _, ok := s.pages[key(sp, p)]; ok {
			return true
		}
		for k := range s.pages {
			if strings.HasPrefix(k, key(sp, p)+"/") {
				return true
			}
		}
		return p == "" // a space home always opens
	}}
}

// Preview renders markdown for the editor's preview.
func (s *Service) Preview(ctx context.Context, space, md string) (string, []Heading) {
	_ = s.ensure(ctx)
	return Render(md, s.resolver(space))
}

// SetIn is a page write. BaseSHA "" creates the page (exists if it already does).
type SetIn struct {
	Space, Path string
	BaseSHA     string
	Title       *string
	Kind        *string
	Tags        []string // nil: unchanged
	Status      *string
	Body        *string
}

// Set creates or edits a page. Edits are strict: base_sha must be the
// page's current sha, otherwise stale_sha with the current page.
func (s *Service) Set(ctx context.Context, by gitstore.Actor, in SetIn) (*Page, error) {
	path, err := CleanPath(in.Path)
	if err != nil {
		return nil, errf(CodeInvalid, "%s", err)
	}
	if in.Title != nil {
		t := strings.TrimSpace(*in.Title)
		if len(t) > MaxTitle || strings.ContainsAny(t, "\n\r") {
			return nil, errf(CodeInvalid, "title: one line, at most %d characters", MaxTitle)
		}
		in.Title = &t
	}
	if in.Kind != nil && *in.Kind != "" && !slices.Contains(Kinds, *in.Kind) {
		return nil, errf(CodeInvalid, "kind must be one of %s", strings.Join(Kinds, ", "))
	}
	if in.Status != nil && *in.Status != "" && !slices.Contains(Statuses, *in.Status) {
		return nil, errf(CodeInvalid, "status must be one of %s", strings.Join(Statuses, ", "))
	}
	if in.Body != nil && len(*in.Body) > MaxBody {
		return nil, errf(CodeTooLarge, "page body is %d bytes; at most %d", len(*in.Body), MaxBody)
	}
	for _, t := range in.Tags {
		if t == "" || len(t) > 40 || strings.ContainsAny(t, " \n,") {
			return nil, errf(CodeInvalid, "tag %q: one word, at most 40 characters", t)
		}
	}
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	file := FilePath(in.Space, path)
	var out *Page
	var event ChangeEvent
	err = s.commit(ctx, func(head string) ([]gitstore.FileChange, string, error) {
		old, blob, err := s.Remote.ReadFile(ctx, head, file)
		if err != nil && !errors.Is(err, gitstore.ErrNotFound) {
			return nil, "", err
		}
		exists := err == nil
		var f Front
		var body, oldBody string
		created := !exists
		if exists {
			of, ob, perr := parsePage(old)
			if perr == nil {
				f, oldBody = of, ob
			} else {
				oldBody = string(old)
			}
			body = oldBody
			if of.MovedTo != "" && in.BaseSHA == "" {
				// Writing over a moved page's redirect stub makes a new page there.
				f, body, oldBody, created = Front{}, "", "", true
			} else if in.BaseSHA == "" {
				return nil, "", errf(CodeExists, "page %s already exists in %s (sha %s): pass base_sha to edit it", orHome(path), in.Space, blob)
			} else if in.BaseSHA != blob {
				cur := makePage(in.Space, path, blob, old)
				return nil, "", &Error{Code: CodeStale, Msg: fmt.Sprintf("page %s changed since base_sha (current sha %s)", orHome(path), blob), Current: cur}
			}
		} else if in.BaseSHA != "" {
			return nil, "", errf(CodeNotFound, "page %s does not exist in %s (it was deleted or moved); create it without base_sha", orHome(path), in.Space)
		}
		now := stamp(s.now())
		if created {
			f.Created = now
			if in.Title == nil || *in.Title == "" {
				t := defaultTitle(path)
				in.Title = &t
			}
		}
		if in.Title != nil && *in.Title != "" {
			f.Title = *in.Title
		}
		if in.Kind != nil {
			f.Kind = *in.Kind
			if f.Kind == "page" {
				f.Kind = ""
			}
		}
		if in.Status != nil {
			f.Status = *in.Status
		}
		if in.Tags != nil {
			f.Tags = in.Tags
			if len(f.Tags) == 0 {
				f.Tags = nil
			}
		}
		if in.Body != nil {
			body = *in.Body
		}
		f.Updated = now
		if by.ID != "" && !slices.Contains(f.Authors, by.ID) {
			f.Authors = append(f.Authors, by.ID)
		}
		content := renderPage(f, body)
		out = makePage(in.Space, path, gitstore.BlobSHA(content), content)
		what := "edited"
		if created {
			what = "created"
		}
		event = ChangeEvent{Space: in.Space, Path: path, Title: out.Title(), What: what, By: by, Mentions: added(Mentions(oldBody), Mentions(body))}
		msg := fmt.Sprintf("wiki: %s %s/%s\n\nDittoSpace-Actor: %s\n", what, in.Space, orHome(path), by.Trailer())
		return []gitstore.FileChange{{Path: file, Content: content, BaseBlob: blob}}, msg, nil
	}, by)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	s.pages[key(in.Space, path)] = out
	s.mu.Unlock()
	s.emit(ctx, event)
	return out, nil
}

func added(before, after []string) []string {
	var out []string
	for _, m := range after {
		if !slices.Contains(before, m) {
			out = append(out, m)
		}
	}
	return out
}

func orHome(path string) string {
	if path == "" {
		return "(home)"
	}
	return path
}

// commit runs build on the current head and commits its files, retrying
// when the branch moved (the per-file base check runs again each time).
func (s *Service) commit(ctx context.Context, build func(head string) ([]gitstore.FileChange, string, error), by gitstore.Actor) error {
	for try := 0; try < 4; try++ {
		head, err := s.Remote.Head(ctx)
		if err != nil {
			return err
		}
		files, msg, err := build(head)
		if err != nil {
			return err
		}
		name, email := "dittoSPACE wiki", "wiki@system.dittospace"
		if by.ID != "" {
			name = by.ID
			email = by.ID + "@members.dittospace"
			if by.Agent {
				email = by.ID + "@agents.dittospace"
			}
		}
		res, err := s.Remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Files: files, Message: msg, AuthorName: name, AuthorEmail: email})
		if err == nil {
			s.mu.Lock()
			if s.head == head || s.head == res.Parent {
				s.head = res.SHA // our commit sits right on what we had
			}
			s.mu.Unlock()
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errf(CodeBusy, "data repo kept moving; page not saved, try again")
}

func (s *Service) emit(ctx context.Context, ev ChangeEvent) {
	if s.Changed != nil {
		s.Changed(ctx, ev)
	}
}

// Move moves a page and all its child pages to newPath. Each old file is
// replaced by a redirect stub (moved_to), so old links keep working.
func (s *Service) Move(ctx context.Context, by gitstore.Actor, space, path, newPath, baseSHA string) (string, error) {
	path, err := CleanPath(path)
	if err != nil {
		return "", errf(CodeInvalid, "%s", err)
	}
	if newPath, err = CleanPath(newPath); err != nil {
		return "", errf(CodeInvalid, "new_path: %s", err)
	}
	if path == "" || newPath == "" {
		return "", errf(CodeInvalid, "the space home cannot be moved, and nothing can be moved onto it")
	}
	if newPath == path || strings.HasPrefix(newPath, path+"/") {
		return "", errf(CodeInvalid, "cannot move %s under itself", path)
	}
	if err := s.ensure(ctx); err != nil {
		return "", err
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	var moved []string
	var title string
	err = s.commit(ctx, func(head string) ([]gitstore.FileChange, string, error) {
		list, err := s.Remote.ListFiles(ctx, head, "wiki/"+space+"/")
		if err != nil {
			return nil, "", err
		}
		type mv struct{ from, to, fromFile, toFile, blob string }
		var mvs []mv
		found := false
		for f, blob := range list {
			_, p, ok := parseFilePath(f)
			if !ok || (p != path && !strings.HasPrefix(p, path+"/")) {
				continue
			}
			np := newPath + strings.TrimPrefix(p, path)
			if p == path {
				found = true
				if baseSHA != "" && baseSHA != blob {
					return nil, "", errf(CodeStale, "page %s changed since base_sha (current sha %s)", path, blob)
				}
			}
			mvs = append(mvs, mv{p, np, f, FilePath(space, np), blob})
		}
		if len(mvs) == 0 {
			return nil, "", errf(CodeNotFound, "no page %s in space %s", path, space)
		}
		if found && baseSHA == "" {
			return nil, "", errf(CodeInvalid, "base_sha is required to move a page")
		}
		var files []gitstore.FileChange
		moved = moved[:0]
		now := stamp(s.now())
		for _, m := range mvs {
			b, _, err := s.Remote.ReadFile(ctx, head, m.fromFile)
			if err != nil {
				return nil, "", err
			}
			f, body, _ := parsePage(b)
			if f.MovedTo != "" {
				continue // an old redirect stub stays where it is
			}
			tb, tblob, err := s.Remote.ReadFile(ctx, head, m.toFile)
			if err == nil {
				if tf, _, _ := parsePage(tb); tf.MovedTo == "" {
					return nil, "", errf(CodeExists, "page %s already exists; move or delete it first", m.to)
				}
			} else if !errors.Is(err, gitstore.ErrNotFound) {
				return nil, "", err
			}
			if m.from == path {
				title = f.Title
				if title == "" {
					title = defaultTitle(path)
				}
			}
			if f.Title == "" {
				f.Title = defaultTitle(m.from)
			}
			f.Updated = now
			if by.ID != "" && !slices.Contains(f.Authors, by.ID) {
				f.Authors = append(f.Authors, by.ID)
			}
			files = append(files, gitstore.FileChange{Path: m.toFile, Content: renderPage(f, body), BaseBlob: tblob})
			stub := Front{Title: f.Title, MovedTo: m.to, Updated: now}
			files = append(files, gitstore.FileChange{Path: m.fromFile, Content: renderPage(stub, "Moved to [["+m.to+"]].\n"), BaseBlob: m.blob})
			moved = append(moved, m.from+" → "+m.to)
		}
		if len(files) == 0 {
			return nil, "", errf(CodeNotFound, "no page %s in space %s", path, space)
		}
		msg := fmt.Sprintf("wiki: moved %s/%s to %s (%d pages)\n\nDittoSpace-Actor: %s\n", space, path, newPath, len(moved), by.Trailer())
		return files, msg, nil
	}, by)
	if err != nil {
		return "", err
	}
	s.Reload() // many files changed; rebuild from git on the next read
	s.emit(ctx, ChangeEvent{Space: space, Path: path, NewPath: newPath, Title: title, What: "moved", By: by})
	// The moved page's new sha is the next base_sha; read it back.
	if v, err := s.Get(ctx, space, newPath, false); err == nil {
		return v.SHA, nil
	}
	return "", nil
}

// Delete removes a page. Pages with child pages cannot be deleted (move or
// delete the children first). The file stays in git history.
func (s *Service) Delete(ctx context.Context, by gitstore.Actor, space, path, baseSHA string) error {
	path, err := CleanPath(path)
	if err != nil {
		return errf(CodeInvalid, "%s", err)
	}
	if err := s.ensure(ctx); err != nil {
		return err
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	var title string
	err = s.commit(ctx, func(head string) ([]gitstore.FileChange, string, error) {
		list, err := s.Remote.ListFiles(ctx, head, "wiki/"+space+"/")
		if err != nil {
			return nil, "", err
		}
		file := FilePath(space, path)
		blob, ok := list[file]
		if !ok {
			return nil, "", errf(CodeNotFound, "no page %s in space %s", orHome(path), space)
		}
		if baseSHA != blob {
			return nil, "", errf(CodeStale, "page %s changed since base_sha (current sha %s)", orHome(path), blob)
		}
		if path != "" {
			for f := range list {
				if _, p, ok := parseFilePath(f); ok && strings.HasPrefix(p, path+"/") {
					b, _, err := s.Remote.ReadFile(ctx, head, f)
					if err == nil {
						if fr, _, _ := parsePage(b); fr.MovedTo != "" {
							continue
						}
					}
					return nil, "", errf(CodeInvalid, "page %s has child pages (%s); move or delete them first", path, p)
				}
			}
		}
		s.mu.Lock()
		if p, ok := s.pages[key(space, path)]; ok {
			title = p.Title()
		}
		s.mu.Unlock()
		msg := fmt.Sprintf("wiki: deleted %s/%s\n\nDittoSpace-Actor: %s\n", space, orHome(path), by.Trailer())
		return []gitstore.FileChange{{Path: file, Content: nil, BaseBlob: blob}}, msg, nil
	}, by)
	if err != nil {
		return err
	}
	s.mu.Lock()
	delete(s.pages, key(space, path))
	s.mu.Unlock()
	s.emit(ctx, ChangeEvent{Space: space, Path: path, Title: title, What: "deleted", By: by})
	return nil
}

// Hit is one search result.
type Hit struct {
	Space   string `json:"space"`
	Path    string `json:"path"`
	Title   string `json:"title"`
	Kind    string `json:"kind,omitempty"`
	Snippet string `json:"snippet"`
	Updated string `json:"updated,omitempty"`
	score   int
}

// Search finds pages containing every word of q (title hits rank first).
// space "" searches every space.
func (s *Service) Search(ctx context.Context, q, space string, limit int) ([]Hit, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	words := strings.Fields(strings.ToLower(q))
	if len(words) == 0 {
		return []Hit{}, nil
	}
	if limit <= 0 || limit > 50 {
		limit = 20
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	var hits []Hit
	for _, p := range s.pages {
		if p.Front.MovedTo != "" || (space != "" && p.Space != space) {
			continue
		}
		title := strings.ToLower(p.Title() + " " + p.Path)
		score := 0
		ok := true
		for _, w := range words {
			switch {
			case strings.Contains(title, w):
				score += 10
			case strings.Contains(p.lower, w):
				score++
			default:
				ok = false
			}
			if !ok {
				break
			}
		}
		if !ok {
			continue
		}
		hits = append(hits, Hit{Space: p.Space, Path: p.Path, Title: p.Title(), Kind: p.Front.Kind, Updated: p.Front.Updated, Snippet: snippet(p.Body, words), score: score})
	}
	sort.Slice(hits, func(i, j int) bool {
		if hits[i].score != hits[j].score {
			return hits[i].score > hits[j].score
		}
		return hits[i].Updated > hits[j].Updated
	})
	if len(hits) > limit {
		hits = hits[:limit]
	}
	if hits == nil {
		hits = []Hit{}
	}
	return hits, nil
}

func snippet(body string, words []string) string {
	lb := strings.ToLower(body)
	at := -1
	for _, w := range words {
		if i := strings.Index(lb, w); i >= 0 && (at < 0 || i < at) {
			at = i
		}
	}
	r := []rune(body)
	if at < 0 {
		at = 0
	} else {
		at = len([]rune(body[:at]))
	}
	from := max(0, at-60)
	to := min(len(r), at+120)
	s := strings.Join(strings.Fields(string(r[from:to])), " ")
	if from > 0 {
		s = "…" + s
	}
	if to < len(r) {
		s += "…"
	}
	return s
}

// Recent lists the most recently updated pages (all spaces, or one).
func (s *Service) Recent(ctx context.Context, space string, limit int) ([]Hit, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []Hit
	for _, p := range s.pages {
		if p.Front.MovedTo != "" || (space != "" && p.Space != space) {
			continue
		}
		out = append(out, Hit{Space: p.Space, Path: p.Path, Title: p.Title(), Kind: p.Front.Kind, Updated: p.Front.Updated})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Updated > out[j].Updated })
	if limit > 0 && len(out) > limit {
		out = out[:limit]
	}
	if out == nil {
		out = []Hit{}
	}
	return out, nil
}

// Counts returns the number of pages per space.
func (s *Service) Counts(ctx context.Context) (map[string]int, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]int{}
	for _, p := range s.pages {
		if p.Front.MovedTo == "" {
			out[p.Space]++
		}
	}
	return out, nil
}
