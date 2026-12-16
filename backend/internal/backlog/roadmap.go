package backlog

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"gopkg.in/yaml.v3"
)

// Roadmap (DS-1): one file per entry, roadmap/<project>/<slug>.md in the data
// repo, markdown body + YAML front matter + an append-only "## Log". Items
// link to an entry with their `roadmap:` field (the slug). Progress is never
// stored: it is counted from the items in the index.

// CodeBadRoadmap: an item names a roadmap slug the project does not have.
const CodeBadRoadmap = "bad_roadmap"

// GlobalRoadmap is the roadmap of the ditto project as a whole (owner
// 2026-12-16). Its entries live in roadmap/_ditto/. A project entry joins one
// with `parent: <slug>`; an item can also link to it directly with
// roadmap: ditto/<slug>. Its progress counts both.
const (
	GlobalRoadmap = "ditto"
	globalFolder  = "_ditto"
	globalPrefix  = GlobalRoadmap + "/"
)

var (
	roadmapStates = []string{"planned", "active", "done", "dropped"}
	slugRe        = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,59}$`)
)

// RoadmapFront is an entry's front matter.
type RoadmapFront struct {
	Slug    string `yaml:"slug" json:"slug"`
	Project string `yaml:"project" json:"project"`
	Title   string `yaml:"title" json:"title"`
	Section string `yaml:"section,omitempty" json:"section"`
	State   string `yaml:"state" json:"state"`
	Rank    string `yaml:"rank" json:"rank"`
	Target  string `yaml:"target,omitempty" json:"target"`
	Parent  string `yaml:"parent,omitempty" json:"parent"` // project entries: slug of a whole-ditto entry
	DoneAt  string `yaml:"done_at,omitempty" json:"done_at"`
	Created string `yaml:"created" json:"created"`
	Updated string `yaml:"updated" json:"updated"`
}

// RoadmapEntry is one entry as held in memory.
type RoadmapEntry struct {
	Front   RoadmapFront
	Body    string
	Log     []string // newest first, each "- cN · time · actor · what" (+ "  > " lines)
	SHA     string
	Invalid string
}

// Open reports whether the entry is still on the roadmap (not done or dropped).
func (r *RoadmapEntry) Open() bool { return r.Front.State == "planned" || r.Front.State == "active" }

// RoadmapPath is the repo path of an entry.
func RoadmapPath(project, slug string) string {
	if project == GlobalRoadmap {
		project = globalFolder
	}
	return "roadmap/" + project + "/" + slug + ".md"
}

func roadmapPath(p string) (project, slug string, ok bool) {
	parts := strings.Split(p, "/")
	if len(parts) != 3 || parts[0] != "roadmap" || !strings.HasSuffix(parts[2], ".md") {
		return "", "", false
	}
	if parts[1] == globalFolder {
		parts[1] = GlobalRoadmap
	}
	return parts[1], strings.TrimSuffix(parts[2], ".md"), true
}

// ParseRoadmap reads an entry file.
func ParseRoadmap(project, slug, sha string, src []byte) *RoadmapEntry {
	e := &RoadmapEntry{SHA: sha, Front: RoadmapFront{Slug: slug, Project: project, Title: slug, State: "planned"}}
	s := strings.ReplaceAll(string(src), "\r\n", "\n")
	if !strings.HasPrefix(s, "---\n") {
		e.Invalid, e.Body = "missing front matter", s
		return e
	}
	rest := s[4:]
	end := strings.Index(rest, "\n---\n")
	var fm, after string
	switch {
	case end >= 0:
		fm, after = rest[:end+1], rest[end+5:]
	case strings.HasSuffix(rest, "\n---"):
		fm = rest[:len(rest)-3]
	default:
		e.Invalid, e.Body = "front matter is not closed with ---", s
		return e
	}
	var f RoadmapFront
	if err := yaml.Unmarshal([]byte(fm), &f); err != nil {
		e.Invalid, e.Body = "front matter: "+err.Error(), s
		return e
	}
	if f.Slug != slug || (f.Project != "" && f.Project != project) {
		e.Invalid = fmt.Sprintf("slug/project in front matter (%s/%s) do not match the path", f.Slug, f.Project)
	}
	f.Slug, f.Project = slug, project
	if !slices.Contains(roadmapStates, f.State) {
		f.State = "planned"
	}
	e.Front = f
	body, logText := after, ""
	if loc := regexp.MustCompile(`(?m)^## Log[ \t]*$`).FindStringIndex(after); loc != nil {
		body, logText = after[:loc[0]], after[loc[1]:]
	}
	e.Body = strings.Trim(body, "\n")
	for _, line := range strings.Split(logText, "\n") {
		switch {
		case strings.HasPrefix(line, "- c"):
			e.Log = append(e.Log, line)
		case len(e.Log) > 0 && strings.HasPrefix(line, " "):
			e.Log[len(e.Log)-1] += "\n" + line
		}
	}
	return e
}

// Render writes the entry back as markdown.
func (r *RoadmapEntry) Render() []byte {
	var b bytes.Buffer
	b.WriteString("---\n")
	enc := yaml.NewEncoder(&b)
	enc.SetIndent(2)
	_ = enc.Encode(r.Front)
	_ = enc.Close()
	b.WriteString("---\n")
	if r.Body != "" {
		b.WriteString(r.Body)
		b.WriteString("\n")
	}
	b.WriteString("\n## Log\n")
	for _, l := range r.Log {
		b.WriteString(l)
		b.WriteString("\n")
	}
	return b.Bytes()
}

func (r *RoadmapEntry) appendLog(at time.Time, by gitstore.Actor, what, note string) {
	n := 0
	for _, l := range r.Log {
		var k int
		if _, err := fmt.Sscanf(l, "- c%d ", &k); err == nil && k+1 > n {
			n = k + 1
		}
	}
	text := fmt.Sprintf("- c%d · %s · %s · %s", n, at.UTC().Format(time.RFC3339), by.LogName(), strings.Join(strings.Fields(what), " "))
	if note != "" {
		for _, l := range strings.Split(strings.TrimRight(note, "\n"), "\n") {
			text += "\n  > " + l
		}
	}
	r.Log = append([]string{text}, r.Log...)
}

func (r *RoadmapEntry) clone() *RoadmapEntry {
	c := *r
	c.Log = slices.Clone(r.Log)
	return &c
}

// RoadmapProgress counts an entry's items by state. Dropped items are left out of Total.
type RoadmapProgress struct {
	Done    int            `json:"done"`
	Open    int            `json:"open"`
	Total   int            `json:"total"`
	ByState map[string]int `json:"by_state"`
}

// RoadmapRow is an entry with its derived progress.
type RoadmapRow struct {
	*RoadmapEntry
	Progress RoadmapProgress
	Items    []*Entry // linked items, open first then by rank
	Children []*RoadmapEntry // whole-ditto entries: the project entries that joined it
}

// RoadmapView is a project's roadmap.
type RoadmapView struct {
	Project  string
	Sections []string // section order: projects.yaml roadmap_sections, then the rest by first entry
	Entries  []RoadmapRow
	Unlinked map[string]int // item roadmap values that are not a slug here → item count
	NoEntry  int            // open items with no roadmap
	Head     string
}

func (s *Service) roadmapProject(ctx context.Context, project string) (Project, error) {
	if err := s.ensure(ctx); err != nil {
		return Project{}, err
	}
	if project == GlobalRoadmap {
		return Project{ID: GlobalRoadmap, Key: "DITTO", Name: "ditto"}, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	p, ok := s.projectLocked(project)
	if !ok {
		return Project{}, errf(CodeNotFound, "no project %s in config/projects.yaml", project)
	}
	return p, nil
}

func (s *Service) rowLocked(e *RoadmapEntry) RoadmapRow {
	row := RoadmapRow{RoadmapEntry: e, Progress: RoadmapProgress{ByState: map[string]int{}}}
	global := e.Front.Project == GlobalRoadmap
	children := map[string]bool{} // "project/slug" of project entries under a whole-ditto entry
	if global {
		for k, c := range s.roadmap {
			if c.Front.Project != GlobalRoadmap && c.Front.Parent == e.Front.Slug && c.Front.State != "dropped" {
				children[k] = true
				row.Children = append(row.Children, c)
			}
		}
		sort.Slice(row.Children, func(i, j int) bool {
			a, b := row.Children[i].Front, row.Children[j].Front
			if a.Project != b.Project {
				return a.Project < b.Project
			}
			return a.Rank < b.Rank
		})
	}
	for _, it := range s.items {
		rm := strings.TrimSpace(it.Meta.Roadmap)
		switch {
		case global:
			if rm != globalPrefix+e.Front.Slug && !children[it.Project+"/"+rm] {
				continue
			}
		case it.Project != e.Front.Project || rm != e.Front.Slug:
			continue
		}
		row.Items = append(row.Items, it)
		row.Progress.ByState[it.Meta.State]++
		switch it.Meta.State {
		case "dropped":
		case "done":
			row.Progress.Done++
			row.Progress.Total++
		default:
			row.Progress.Open++
			row.Progress.Total++
		}
	}
	sort.Slice(row.Items, func(i, j int) bool {
		a, b := row.Items[i], row.Items[j]
		if a.Open() != b.Open() {
			return a.Open()
		}
		if a.Meta.Rank != b.Meta.Rank {
			return a.Meta.Rank < b.Meta.Rank
		}
		return a.ID < b.ID
	})
	return row
}

// Roadmap lists a project's entries. state: "" = open (planned, active),
// "all", "done" (newest first), or one state.
func (s *Service) Roadmap(ctx context.Context, project, state string) (*RoadmapView, error) {
	p, err := s.roadmapProject(ctx, project)
	if err != nil {
		return nil, err
	}
	if state != "" && state != "all" && !slices.Contains(roadmapStates, state) {
		return nil, errf(CodeInvalid, "unknown roadmap state %s (planned, active, done, dropped, all)", state)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	v := &RoadmapView{Project: p.ID, Unlinked: map[string]int{}, Head: s.head}
	slugs := map[string]bool{}
	var all []*RoadmapEntry
	for _, e := range s.roadmap {
		if e.Front.Project != p.ID {
			continue
		}
		slugs[e.Front.Slug] = true
		all = append(all, e)
	}
	sort.Slice(all, func(i, j int) bool {
		if all[i].Front.Rank != all[j].Front.Rank {
			return all[i].Front.Rank < all[j].Front.Rank
		}
		return all[i].Front.Slug < all[j].Front.Slug
	})
	for _, it := range s.items {
		if it.Project != p.ID || !it.Open() {
			continue
		}
		rm := strings.TrimSpace(it.Meta.Roadmap)
		switch {
		case rm == "":
			v.NoEntry++
		case strings.HasPrefix(rm, globalPrefix) && s.roadmap[rm] != nil:
		case !slugs[rm]:
			v.Unlinked[rm]++
		}
	}
	seen := map[string]bool{}
	for _, sec := range p.RoadmapSections {
		if !seen[sec] {
			seen[sec] = true
			v.Sections = append(v.Sections, sec)
		}
	}
	for _, e := range all {
		if !seen[e.Front.Section] {
			seen[e.Front.Section] = true
			v.Sections = append(v.Sections, e.Front.Section)
		}
		switch {
		case state == "all", state == e.Front.State, state == "" && e.Open():
			v.Entries = append(v.Entries, s.rowLocked(e))
		}
	}
	if state == "done" {
		sort.SliceStable(v.Entries, func(i, j int) bool { return v.Entries[i].Front.DoneAt > v.Entries[j].Front.DoneAt })
	}
	return v, nil
}

// RoadmapGet returns one entry with its items.
func (s *Service) RoadmapGet(ctx context.Context, project, slug string) (*RoadmapRow, error) {
	p, err := s.roadmapProject(ctx, project)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	e, ok := s.roadmap[p.ID+"/"+slug]
	if !ok {
		return nil, errf(CodeNotFound, "no roadmap entry %s in %s", slug, p.ID)
	}
	row := s.rowLocked(e)
	return &row, nil
}

// RoadmapSlugs lists a project's entry slugs (for bad_roadmap messages).
func (s *Service) roadmapSlugsLocked(project string) []string {
	var out []string
	for _, e := range s.roadmap {
		if e.Front.Project == project && e.Front.State != "dropped" {
			out = append(out, e.Front.Slug)
		}
	}
	slices.Sort(out)
	return out
}

// checkRoadmapLocked validates an item's roadmap value: empty, or a slug of
// an entry in the project.
func (s *Service) checkRoadmapLocked(project, v string) error {
	v = strings.TrimSpace(v)
	if v == "" {
		return nil
	}
	if g, ok := strings.CutPrefix(v, globalPrefix); ok {
		if e, ok := s.roadmap[GlobalRoadmap+"/"+g]; ok && e.Front.State != "dropped" {
			return nil
		}
		return errf(CodeBadRoadmap, "%s is not a whole-ditto roadmap entry (have: %s)", v, strings.Join(s.roadmapSlugsLocked(GlobalRoadmap), ", "))
	}
	if e, ok := s.roadmap[project+"/"+v]; ok && e.Front.State != "dropped" {
		return nil
	}
	slugs := s.roadmapSlugsLocked(project)
	if len(slugs) == 0 {
		return errf(CodeBadRoadmap, "%s has no roadmap entries yet; create one with roadmap_set first", project)
	}
	return errf(CodeBadRoadmap, "%s is not a roadmap entry of %s (have: %s)", v, project, strings.Join(slugs, ", "))
}

// RoadmapSetIn creates (Create true) or edits an entry. Nil fields stay.
type RoadmapSetIn struct {
	Create     bool
	Base       string // blob sha read; "" = no check
	Title      *string
	Section    *string
	Target     *string
	Body       *string
	Parent     *string // project entries: a whole-ditto entry slug ("" clears)
	RankBefore string // slug
	RankAfter  string // slug
}

// SlugFrom makes a slug from a title.
func SlugFrom(title string) string {
	var b strings.Builder
	dash := false
	for _, r := range strings.ToLower(title) {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			b.WriteRune(r)
			dash = false
		case !dash && b.Len() > 0:
			b.WriteByte('-')
			dash = true
		}
		if b.Len() >= 50 {
			break
		}
	}
	return strings.Trim(b.String(), "-")
}

// RoadmapSet creates or edits an entry and commits it.
func (s *Service) RoadmapSet(ctx context.Context, by gitstore.Actor, project, slug string, in RoadmapSetIn) (*RoadmapRow, error) {
	p, err := s.roadmapProject(ctx, project)
	if err != nil {
		return nil, err
	}
	if in.Title != nil {
		t := strings.TrimSpace(*in.Title)
		if t == "" {
			return nil, errf(CodeInvalid, "title is empty")
		}
		if utf8.RuneCountInString(t) > MaxTitle {
			return nil, errf(CodeTooLarge, "title over %d characters", MaxTitle)
		}
		in.Title = &t
	}
	if in.Section != nil {
		t := strings.TrimSpace(*in.Section)
		if utf8.RuneCountInString(t) > 80 {
			return nil, errf(CodeTooLarge, "section over 80 characters")
		}
		in.Section = &t
	}
	if in.Target != nil {
		t := strings.TrimSpace(*in.Target)
		if utf8.RuneCountInString(t) > 40 {
			return nil, errf(CodeTooLarge, "target over 40 characters")
		}
		in.Target = &t
	}
	if in.Body != nil {
		if len(*in.Body) > MaxBody {
			return nil, errf(CodeTooLarge, "body_md over 32 KB")
		}
		if strings.Contains("\n"+*in.Body, "\n## Log") {
			return nil, errf(CodeInvalid, `body may not contain a "## Log" heading`)
		}
	}
	if in.Parent != nil {
		v := strings.TrimPrefix(strings.TrimSpace(*in.Parent), globalPrefix)
		if v != "" {
			if p.ID == GlobalRoadmap {
				return nil, errf(CodeInvalid, "whole-ditto entries have no parent")
			}
			s.mu.Lock()
			e, ok := s.roadmap[GlobalRoadmap+"/"+v]
			slugs := s.roadmapSlugsLocked(GlobalRoadmap)
			s.mu.Unlock()
			if !ok || e.Front.State == "dropped" {
				return nil, errf(CodeBadRoadmap, "%s is not a whole-ditto roadmap entry (have: %s)", v, strings.Join(slugs, ", "))
			}
		}
		in.Parent = &v
	}
	if in.Create {
		if in.Title == nil {
			return nil, errf(CodeInvalid, "a new entry needs a title")
		}
		if slug == "" {
			slug = SlugFrom(*in.Title)
		}
	}
	if !slugRe.MatchString(slug) {
		return nil, errf(CodeInvalid, "bad slug %q (a-z, 0-9 and -, max 60)", slug)
	}
	return s.roadmapWrite(ctx, by, p.ID, slug, in.Base, in.Create, func(e *RoadmapEntry, now time.Time) (string, error) {
		var what []string
		if in.Create {
			e.Front.Rank = RankAfter(s.lastRoadmapRankLocked(p.ID))
			e.Front.State = "planned"
			e.Front.Created = now.Format(time.RFC3339)
			what = append(what, "created")
		}
		if in.Title != nil && *in.Title != e.Front.Title {
			e.Front.Title = *in.Title
			if !in.Create {
				what = append(what, "title")
			}
		}
		if in.Section != nil && *in.Section != e.Front.Section {
			e.Front.Section = *in.Section
			what = append(what, "section")
		}
		if in.Parent != nil && *in.Parent != e.Front.Parent {
			e.Front.Parent = *in.Parent
			what = append(what, "parent")
		}
		if in.Target != nil && *in.Target != e.Front.Target {
			e.Front.Target = *in.Target
			what = append(what, "target")
		}
		if in.Body != nil && strings.Trim(*in.Body, "\n") != e.Body {
			e.Body = strings.Trim(*in.Body, "\n")
			what = append(what, "description")
		}
		if in.RankBefore != "" || in.RankAfter != "" {
			r, err := s.roadmapRankLocked(p.ID, slug, in.RankBefore, in.RankAfter)
			if err != nil {
				return "", err
			}
			if r != e.Front.Rank {
				e.Front.Rank = r
				what = append(what, "order")
			}
		}
		if len(what) == 0 {
			return "", nil
		}
		if in.Create {
			return "created", nil
		}
		return "edited " + strings.Join(what, ", "), nil
	})
}

// RoadmapSetState moves an entry to planned, active, done or dropped.
func (s *Service) RoadmapSetState(ctx context.Context, by gitstore.Actor, project, slug, base, state, note string) (*RoadmapRow, error) {
	p, err := s.roadmapProject(ctx, project)
	if err != nil {
		return nil, err
	}
	if !slices.Contains(roadmapStates, state) {
		return nil, errf(CodeInvalid, "unknown roadmap state %s (planned, active, done, dropped)", state)
	}
	if len(note) > MaxComment {
		return nil, errf(CodeTooLarge, "note over 8 KB")
	}
	return s.roadmapWrite(ctx, by, p.ID, slug, base, false, func(e *RoadmapEntry, now time.Time) (string, error) {
		if e.Front.State == state {
			return "", nil
		}
		old := e.Front.State
		e.Front.State = state
		if state == "done" {
			e.Front.DoneAt = now.Format(time.RFC3339)
		} else {
			e.Front.DoneAt = ""
		}
		return "state " + old + " → " + state + "|" + note, nil
	})
}

func (s *Service) lastRoadmapRankLocked(project string) string {
	last := ""
	for _, e := range s.roadmap {
		if e.Front.Project == project && e.Front.Rank > last {
			last = e.Front.Rank
		}
	}
	return last
}

// roadmapRankLocked places slug between two entries (before: it goes right
// before that slug; after: right after it).
func (s *Service) roadmapRankLocked(project, slug, before, after string) (string, error) {
	var list []*RoadmapEntry
	for _, e := range s.roadmap {
		if e.Front.Project == project && e.Front.Slug != slug {
			list = append(list, e)
		}
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Front.Rank < list[j].Front.Rank })
	idx := -1
	ref := before
	if ref == "" {
		ref = after
	}
	for i, e := range list {
		if e.Front.Slug == ref {
			idx = i
		}
	}
	if idx < 0 {
		return "", errf(CodeInvalid, "no roadmap entry %s in %s to place against", ref, project)
	}
	lo, hi := "", ""
	if before != "" {
		hi = list[idx].Front.Rank
		if idx > 0 {
			lo = list[idx-1].Front.Rank
		}
	} else {
		lo = list[idx].Front.Rank
		if idx+1 < len(list) {
			hi = list[idx+1].Front.Rank
		}
	}
	return RankBetween(lo, hi), nil
}

// roadmapWrite applies f to the entry at head and commits the file. It
// retries when the data repo moves (the item writer commits on the same branch).
func (s *Service) roadmapWrite(ctx context.Context, by gitstore.Actor, project, slug, base string, create bool,
	f func(e *RoadmapEntry, now time.Time) (string, error)) (*RoadmapRow, error) {
	r := s.Writer.Remote
	path := RoadmapPath(project, slug)
	for try := 0; try < 4; try++ {
		head, err := r.Head(ctx)
		if err != nil {
			return nil, err
		}
		b, sha, err := r.ReadFile(ctx, head, path)
		exists := err == nil
		if err != nil && !errors.Is(err, gitstore.ErrNotFound) {
			return nil, err
		}
		var e *RoadmapEntry
		switch {
		case create && exists:
			return nil, errf(CodeInvalid, "roadmap entry %s already exists in %s", slug, project)
		case !create && !exists:
			return nil, errf(CodeNotFound, "no roadmap entry %s in %s", slug, project)
		case create:
			e = &RoadmapEntry{Front: RoadmapFront{Slug: slug, Project: project}}
		default:
			e = ParseRoadmap(project, slug, sha, b)
			if e.Invalid != "" {
				return nil, errf(CodeInvalid, "roadmap file does not parse: %s", e.Invalid)
			}
			if base != "" && base != sha {
				return nil, &gitstore.StaleError{Field: "base_sha", Current: "the entry changed since base_sha", CurrentSHA: sha}
			}
		}
		now := s.now().UTC().Truncate(time.Second)
		s.mu.Lock()
		what, err := f(e, now)
		s.mu.Unlock()
		if err != nil {
			return nil, err
		}
		if what == "" {
			if create {
				return nil, errf(CodeInvalid, "nothing to create")
			}
			return s.RoadmapGet(ctx, project, slug)
		}
		note := ""
		if i := strings.Index(what, "|"); i >= 0 {
			what, note = what[:i], what[i+1:]
		}
		e.Front.Updated = now.Format(time.RFC3339)
		e.appendLog(now, by, what, note)
		content := e.Render()
		msg := fmt.Sprintf("roadmap %s/%s: %s\n\nDittoSpace-Actor: %s\n", project, slug, what, by.Trailer())
		name, email := by.ID, by.ID+"@members.dittospace"
		if by.Agent {
			email = by.ID + "@agents.dittospace"
		} else if by.Email != "" {
			email = by.Email
		}
		res, err := r.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: msg, AuthorName: name, AuthorEmail: email,
			Files: []gitstore.FileChange{{Path: path, Content: content, BaseBlob: sha}}})
		if errors.Is(err, gitstore.ErrConflict) {
			continue
		}
		if err != nil {
			return nil, err
		}
		e.SHA = res.Blobs[path]
		if e.SHA == "" {
			e.SHA = gitstore.BlobSHA(content)
		}
		s.mu.Lock()
		if s.roadmap != nil {
			s.roadmap[project+"/"+slug] = e
		}
		s.mu.Unlock()
		return s.RoadmapGet(ctx, project, slug)
	}
	return nil, errf(CodeBusy, "data repo kept moving; roadmap entry %s not saved", slug)
}
