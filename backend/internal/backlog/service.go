// Package backlog is the backlog engine (spec §2.3, §2.7, §2.12, §4): items
// with ids by area prefix, state, enum and general tags, rank, dependencies,
// assignees (members and agents), comments and reactions with 👍 approval.
//
// The data repo is the source of truth. Every write goes through the single
// git writer (internal/gitstore) as a field-level op; this package validates
// input, allocates ids, keeps an in-memory index for list and filter, and
// emits the item events that wake agents (§5.2).
//
// The in-memory index is built from git on first use and patched after each
// own write. Outside pushes call Reload. With max 1 Cloud Run instance this
// is the only copy that needs to be current; the Firestore board docs are
// written by internal/indexsync for the web app.
package backlog

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Directory answers who an id is: the people directory of spec §2.8.
type Directory interface {
	Kind(id string) string // "member", "coordinator" or "" (unknown)
	// ProjectAgents are the agents that get a project's item.created (its
	// coordinator, plus participants).
	ProjectAgents(project string) []string
}

// Event is an item event for the wake pipeline (spec §5.2).
type Event struct {
	Type, Project, Item, Actor, Title, Body string
	Origin                                  string // "human" or "coordinator"
	Targets                                 []string
	Wake                                    string // agent's wake id, if any
}

// Emitter sends events to the wake pipeline. Nil drops them.
type Emitter interface {
	Emit(ctx context.Context, ev Event) error
}

// Error codes (spec §4).
const (
	CodeInvalid  = "invalid"
	CodeNotFound = "not_found"
	CodeBadEnum  = "bad_enum"
	CodeStale    = "stale_sha"
	CodeTooLarge = "too_large"
	CodeBusy     = "unavailable"
)

// Error is a coded error for the tool layer.
type Error struct{ Code, Msg string }

func (e *Error) Error() string { return e.Code + ": " + e.Msg }

func errf(code, f string, a ...any) error { return &Error{code, fmt.Sprintf(f, a...)} }

// Code maps any error from this package to a spec §4 error code.
func Code(err error) string {
	var e *Error
	var be *BadEnumError
	var se *gitstore.StaleError
	var ce *ClaimConflictError
	var ie *gitstore.ErrInvalid
	switch {
	case err == nil:
		return ""
	case errors.As(err, &ce):
		return CodeClaimConflict
	case errors.As(err, &e):
		return e.Code
	case errors.As(err, &be):
		return CodeBadEnum
	case errors.As(err, &se):
		return CodeStale
	case errors.As(err, &ie):
		return CodeInvalid
	case errors.Is(err, gitstore.ErrNotFound):
		return CodeNotFound
	case errors.Is(err, gitstore.ErrUnavailable):
		return CodeBusy
	}
	return CodeBusy
}

var (
	validKinds  = []string{"task", "bug", "feature", "spec"}
	validStates = []string{"inbox", "backlog", "ready", "in_progress", "blocked", "review", "done", "dropped"}
)

// Limits from spec §4.
const (
	MaxTitle   = 160
	MaxBody    = 32 << 10
	MaxComment = 8 << 10
	MaxList    = 200
)

// Service is the backlog engine. Create with New.
type Service struct {
	Writer *gitstore.Writer
	Dir    Directory
	Events Emitter
	Log    *slog.Logger
	// Claims keeps item leases (nil: in memory). Now is the clock (nil: time.Now).
	Claims ClaimStore
	Now    func() time.Time

	mu        sync.Mutex
	claimMu   sync.Mutex
	claimOnce sync.Once
	loaded    bool
	head      string
	schema    *Schema
	projects  []Project
	items     map[string]*Entry        // by Key()
	roadmap   map[string]*RoadmapEntry // "project/slug"
	issued    map[string]int           // "project/PREFIX" → highest number handed out
}

// New makes a service on a started writer.
func New(w *gitstore.Writer, dir Directory, ev Emitter) *Service {
	return &Service{Writer: w, Dir: dir, Events: ev, Log: slog.Default()}
}

// Reload drops the index; the next call rebuilds it from git. Call it after
// a push from outside dittoSPACE (github.com edits, clones).
func (s *Service) Reload() {
	s.mu.Lock()
	s.loaded = false
	s.mu.Unlock()
}

func (s *Service) ensure(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.loaded {
		return nil
	}
	return s.loadLocked(ctx)
}

func (s *Service) loadLocked(ctx context.Context) error {
	r := s.Writer.Remote
	head, err := r.Head(ctx)
	if err != nil {
		return err
	}
	schema := DefaultSchema()
	if b, _, err := r.ReadFile(ctx, head, "config/tags.yaml"); err == nil {
		if schema, err = ParseSchema(b); err != nil {
			return err
		}
	} else if !errors.Is(err, gitstore.ErrNotFound) {
		return err
	}
	var projects []Project
	if b, _, err := r.ReadFile(ctx, head, "config/projects.yaml"); err == nil {
		if projects, err = ParseProjects(b); err != nil {
			return err
		}
	} else if !errors.Is(err, gitstore.ErrNotFound) {
		return err
	}
	for i, p := range projects {
		if !IconIsImage(p.Icon) {
			continue
		}
		b, _, err := r.ReadFile(ctx, head, "config/"+p.Icon)
		if err != nil {
			s.Log.Warn("backlog: project icon not readable", "project", p.ID, "icon", p.Icon, "err", err)
			continue
		}
		if u, ok := iconDataURL(b); ok {
			projects[i].IconImage = u
		}
	}
	files, err := gitstore.ReadAll(ctx, r, head, "items/", "roadmap/")
	if err != nil {
		return err
	}
	items := map[string]*Entry{}
	for path, f := range files {
		project, id, ok := itemPath(path)
		if !ok {
			continue
		}
		e := makeEntry(project, id, f.BlobSHA, f.Content)
		items[e.Key()] = e
	}
	roadmap := map[string]*RoadmapEntry{}
	for path, f := range files {
		if project, slug, ok := roadmapPath(path); ok {
			roadmap[project+"/"+slug] = ParseRoadmap(project, slug, f.BlobSHA, f.Content)
		}
	}
	s.head, s.schema, s.projects, s.items, s.roadmap, s.loaded = head, schema, projects, items, roadmap, true
	if s.issued == nil {
		s.issued = map[string]int{}
	}
	return nil
}

func itemPath(p string) (project, id string, ok bool) {
	parts := strings.Split(p, "/")
	if len(parts) != 3 || parts[0] != "items" || !strings.HasSuffix(parts[2], ".md") {
		return "", "", false
	}
	return parts[1], strings.TrimSuffix(parts[2], ".md"), true
}

func makeEntry(project, id, sha string, b []byte) *Entry {
	e := &Entry{Project: project, ID: id, SHA: sha}
	it, err := gitstore.ParseItem(b)
	if err != nil {
		e.Invalid = err.Error()
		e.Meta = gitstore.Meta{ID: id, Project: project, Title: id, State: "inbox"}
		e.Body = string(b)
		return e
	}
	e.item, e.Meta, e.Body = it, it.Meta(), it.Body
	if e.Meta.ID != id || (e.Meta.Project != "" && e.Meta.Project != project) {
		e.Invalid = fmt.Sprintf("id/project in front matter (%s/%s) do not match the path", e.Meta.ID, e.Meta.Project)
	}
	return e
}

// refresh re-reads one item after an own write.
func (s *Service) refresh(ctx context.Context, project, id string, res gitstore.Result) *Entry {
	b, err := s.Writer.Remote.ReadBlob(ctx, res.BlobSHA)
	s.mu.Lock()
	defer s.mu.Unlock()
	if err != nil {
		s.Log.Warn("backlog: re-read after write failed; reloading", "item", id, "err", err)
		s.loaded = false
		return &Entry{Project: project, ID: id, SHA: res.BlobSHA}
	}
	e := makeEntry(project, id, res.BlobSHA, b)
	s.items[e.Key()] = e
	s.head = res.Commit
	return e
}

// Head is the commit the index reflects.
func (s *Service) Head(ctx context.Context) (string, error) {
	if err := s.ensure(ctx); err != nil {
		return "", err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.head, nil
}

// Schema is the tag schema in effect.
func (s *Service) Schema(ctx context.Context) (*Schema, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.schema, nil
}

// Projects lists config/projects.yaml.
func (s *Service) Projects(ctx context.Context) ([]Project, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.projects), nil
}

// projectLocked finds a project by id or key ("examplecad" or "CAD").
func (s *Service) projectLocked(p string) (Project, bool) {
	for _, x := range s.projects {
		if strings.EqualFold(x.ID, p) || strings.EqualFold(x.Key, p) || strings.EqualFold(x.Name, p) {
			return x, true
		}
	}
	return Project{}, false
}

// resolveLocked finds an item by "project/ID" or a bare id.
func (s *Service) resolveLocked(ref string) (*Entry, error) {
	ref = strings.TrimSpace(ref)
	if p, id, ok := strings.Cut(ref, "/"); ok {
		if pr, found := s.projectLocked(p); found {
			p = pr.ID
		}
		if e := s.items[p+"/"+id]; e != nil {
			return e, nil
		}
		return nil, errf(CodeNotFound, "no item %s", ref)
	}
	var hits []*Entry
	for _, e := range s.items {
		if e.ID == ref {
			hits = append(hits, e)
		}
	}
	switch len(hits) {
	case 0:
		return nil, errf(CodeNotFound, "no item %s", ref)
	case 1:
		return hits[0], nil
	}
	var names []string
	for _, h := range hits {
		names = append(names, h.Key())
	}
	slices.Sort(names)
	return nil, errf(CodeInvalid, "%s is in several projects, write one of: %s", ref, strings.Join(names, ", "))
}

func (s *Service) doneLocked(project, id string) bool {
	e := s.items[project+"/"+id]
	if e == nil {
		e, _ = s.resolveLocked(id)
	}
	return e != nil && e.Meta.State == "done"
}

// Get returns one item.
func (s *Service) Get(ctx context.Context, ref string) (*Entry, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.resolveLocked(ref)
}

// Blocks lists the items that depend on e (the derived reverse link).
func (s *Service) Blocks(ctx context.Context, e *Entry) []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []string
	for _, o := range s.items {
		for _, d := range o.DependsOn() {
			if d == e.ID || d == e.Key() {
				out = append(out, o.ID)
			}
		}
	}
	slices.Sort(out)
	return out
}

// WaitingOn lists e's dependencies that are not done.
func (s *Service) WaitingOn(e *Entry) []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return e.WaitingOn(s.doneLocked)
}

// --- list ---

// ListIn is task_list's filter. Structured fields and Q combine with AND.
type ListIn struct {
	Project  string
	State    string
	Kind     string
	Assignee string // "me" = Me
	Enum     map[string]any
	TagsAll  []string
	TagsAny  []string
	Priority string
	Q        string
	Limit    int
	Me       string
	All      bool // include done and dropped (default: open only, unless a state filter is given)
}

// List filters and sorts items. Without a project it lists items assigned
// to Assignee (or the caller) across all projects, as spec §4 says.
// ListAll returns every item matching in, sorted, with no limit (in.Limit is
// ignored): callers that need a true count use its length.
func (s *Service) ListAll(ctx context.Context, in ListIn) ([]*Entry, string, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, "", err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	project := ""
	if in.Project != "" {
		p, ok := s.projectLocked(in.Project)
		if !ok && !s.hasItemsLocked(in.Project) {
			return nil, "", errf(CodeNotFound, "no project %s", in.Project)
		}
		project = in.Project
		if ok {
			project = p.ID
		}
	}
	q, err := ParseQuery(in.Q, s.schema, project, in.Me)
	if err != nil {
		return nil, "", err
	}
	add := func(k string, vals ...string) {
		q.Terms = append(q.Terms, Term{Key: k, Values: vals})
	}
	if project != "" {
		add("project", project)
	} else if in.Assignee == "" && !hasTerm(q, "assignee") {
		in.Assignee = "me"
	}
	if in.State != "" {
		if !slices.Contains(validStates, in.State) {
			return nil, "", errf(CodeInvalid, "unknown state %s", in.State)
		}
		add("state", in.State)
	}
	if in.Kind != "" {
		add("kind", in.Kind)
	}
	if in.Assignee != "" {
		a := in.Assignee
		if a == "me" {
			a = in.Me
		}
		add("assignee", a)
	}
	enum := map[string]any{}
	for k, v := range in.Enum {
		enum[k] = v
	}
	if in.Priority != "" {
		enum["priority"] = in.Priority
	}
	for k, v := range enum {
		var vals []string
		switch x := v.(type) {
		case string:
			vals = strings.Split(x, ",")
		case []any:
			for _, y := range x {
				vals = append(vals, fmt.Sprint(y))
			}
		case []string:
			vals = x
		}
		sub, err := ParseQuery(k+":"+strings.Join(vals, ","), s.schema, project, in.Me)
		if err != nil {
			return nil, "", err
		}
		q.Terms = append(q.Terms, sub.Terms...)
	}
	for _, t := range in.TagsAll {
		add("tag", t)
	}
	if len(in.TagsAny) > 0 {
		add("tag", in.TagsAny...)
	}
	if !in.All && !hasTerm(q, "state") && !hasTerm(q, "is") {
		add("is", "open")
	}
	var out []*Entry
	for _, e := range s.items {
		if q.Match(e, s.doneLocked) {
			out = append(out, e)
		}
	}
	s.sortLocked(out, q.Sort, project)
	return out, s.head, nil
}

// List is ListAll cut to in.Limit (at most MaxList).
func (s *Service) List(ctx context.Context, in ListIn) ([]*Entry, string, error) {
	out, head, err := s.ListAll(ctx, in)
	limit := in.Limit
	if limit <= 0 || limit > MaxList {
		limit = MaxList
	}
	if len(out) > limit {
		out = out[:limit]
	}
	return out, head, err
}

func hasTerm(q Query, key string) bool {
	return slices.ContainsFunc(q.Terms, func(t Term) bool { return t.Key == key })
}

func (s *Service) hasItemsLocked(project string) bool {
	for _, e := range s.items {
		if e.Project == project {
			return true
		}
	}
	return false
}

// sortLocked: priority (schema order, unset = default), then rank (unset
// last), then id number. "updated" sorts newest first.
func (s *Service) sortLocked(es []*Entry, by, project string) {
	pe, _ := s.schema.Enum(project, "priority")
	prio := func(e *Entry) int {
		p := e.Priority()
		if p == "" {
			p = pe.Default
		}
		if i := pe.Order(p); i >= 0 {
			return i
		}
		return len(pe.Values)
	}
	idCmp := func(a, b *Entry) int {
		pa, na, _ := splitID(a.ID)
		pb, nb, _ := splitID(b.ID)
		if c := strings.Compare(a.Project, b.Project); c != 0 {
			return c
		}
		if c := strings.Compare(pa, pb); c != 0 {
			return c
		}
		if na != nb {
			return na - nb
		}
		return strings.Compare(a.ID, b.ID)
	}
	slices.SortStableFunc(es, func(a, b *Entry) int {
		switch by {
		case "updated":
			if c := strings.Compare(b.Meta.Updated, a.Meta.Updated); c != 0 {
				return c
			}
			return idCmp(a, b)
		case "id":
			return idCmp(a, b)
		}
		if d := prio(a) - prio(b); d != 0 {
			return d
		}
		ra, rb := a.Meta.Rank, b.Meta.Rank
		switch {
		case ra == "" && rb != "":
			return 1
		case ra != "" && rb == "":
			return -1
		case ra != rb:
			return strings.Compare(ra, rb)
		}
		return idCmp(a, b)
	})
}

// TagCounts counts general tags over a project's items ("" = all).
func (s *Service) TagCounts(ctx context.Context, project string) (map[string]int, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]int{}
	for _, e := range s.items {
		if project == "" || e.Project == project {
			for _, t := range e.Meta.Tags {
				out[t]++
			}
		}
	}
	return out, nil
}

// --- writes ---

// multi applies several ops as one change (one log line each, one commit).
type multi []gitstore.Op

func (m multi) Sets() []string {
	var out []string
	for _, o := range m {
		out = append(out, o.Sets()...)
	}
	return out
}
func (m multi) Describe() string {
	var d []string
	for _, o := range m {
		d = append(d, o.Describe())
	}
	return strings.Join(d, "; ")
}
func (m multi) Apply(it *gitstore.Item, now time.Time, by gitstore.Actor) error {
	for _, o := range m {
		if err := o.Apply(it, now, by); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) submit(ctx context.Context, e *Entry, base string, op gitstore.Op, by gitstore.Actor) (*Entry, error) {
	if base == "" {
		base = e.SHA
	}
	res, err := s.Writer.Submit(ctx, gitstore.Request{Project: e.Project, ID: e.ID, BaseSHA: base, Op: op, By: by})
	if err != nil {
		return nil, err
	}
	return s.refresh(ctx, e.Project, e.ID, res), nil
}

func (s *Service) emit(ctx context.Context, ev Event) {
	if s.Events == nil || len(ev.Targets) == 0 {
		return
	}
	if err := s.Events.Emit(ctx, ev); err != nil {
		s.Log.Warn("backlog: event not sent", "type", ev.Type, "item", ev.Item, "err", err)
	}
}

func origin(by gitstore.Actor) string {
	if by.Agent {
		return "coordinator"
	}
	return "human"
}

func (s *Service) agentsIn(ids []string, except string) []string {
	var out []string
	for _, id := range ids {
		if id != except && s.Dir != nil && s.Dir.Kind(id) == "coordinator" && !slices.Contains(out, id) {
			out = append(out, id)
		}
	}
	return out
}

var itemMentionRe = regexp.MustCompile(`(?i)(?:^|[^a-zA-Z0-9._-])@([a-z0-9][a-z0-9-]*)`)

func extractItemMentions(text string) []string {
	var out []string
	for _, m := range itemMentionRe.FindAllStringSubmatch(text, -1) {
		id := strings.ToLower(m[1])
		if !slices.Contains(out, id) {
			out = append(out, id)
		}
	}
	return out
}

func (s *Service) checkPeople(ids []string) error {
	for _, id := range ids {
		if s.Dir == nil || s.Dir.Kind(id) == "" {
			return errf(CodeInvalid, "unknown user %q (assignees must be members or agents)", id)
		}
	}
	return nil
}

func checkTags(tags []string) error {
	for _, t := range tags {
		if err := CheckTag(t); err != nil {
			return &Error{CodeInvalid, err.Error()}
		}
	}
	return nil
}

// checkEnums validates and normalizes enum input (priority shorthand folded in).
func (s *Service) checkEnums(project string, in map[string]any, priority string, clear bool) (map[string]any, error) {
	s.mu.Lock()
	schema := s.schema
	s.mu.Unlock()
	out := map[string]any{}
	for k, v := range in {
		if v == nil && !clear {
			continue
		}
		nv, err := schema.Check(project, k, v)
		if err != nil {
			return nil, err
		}
		out[k] = nv
	}
	if priority != "" {
		nv, err := schema.Check(project, "priority", priority)
		if err != nil {
			return nil, err
		}
		out["priority"] = nv
	}
	return out, nil
}

// CreateIn is task_create.
type CreateIn struct {
	Project   string
	Kind      string
	Title     string
	Body      string
	Prefix    string
	State     string // default inbox
	EnumTags  map[string]any
	Tags      []string
	Priority  string
	Area      string
	Goal      string
	Roadmap   string
	DoneWhen  string
	Thread    string
	Needs     string
	Assignees []string
	DependsOn []string
	Links     []gitstore.Link
	ID        string // importer only: keep a legacy id as it is
}

// Create makes a new item with the next id for its prefix.
func (s *Service) Create(ctx context.Context, by gitstore.Actor, in CreateIn) (*Entry, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, err
	}
	in.Title = strings.TrimSpace(in.Title)
	switch {
	case in.Title == "":
		return nil, errf(CodeInvalid, "title is empty")
	case utf8.RuneCountInString(in.Title) > MaxTitle:
		return nil, errf(CodeTooLarge, "title over %d characters", MaxTitle)
	case len(in.Body) > MaxBody:
		return nil, errf(CodeTooLarge, "body_md over 32 KB")
	case strings.Contains("\n"+in.Body, "\n## Log"):
		return nil, errf(CodeInvalid, `body may not contain a "## Log" heading`)
	}
	if in.Kind == "" {
		in.Kind = "task"
	}
	if !slices.Contains(validKinds, in.Kind) {
		return nil, errf(CodeInvalid, "unknown kind %s (task, bug, feature, spec)", in.Kind)
	}
	if in.State == "" {
		in.State = "inbox"
	}
	if !slices.Contains(validStates, in.State) {
		return nil, errf(CodeInvalid, "unknown state %s", in.State)
	}
	s.mu.Lock()
	proj, ok := s.projectLocked(in.Project)
	s.mu.Unlock()
	if !ok {
		return nil, errf(CodeNotFound, "no project %s in config/projects.yaml", in.Project)
	}
	prefix := in.Prefix
	if prefix == "" {
		prefix = proj.Prefixes()[0]
	}
	if !slices.Contains(proj.Prefixes(), prefix) {
		return nil, errf(CodeInvalid, "prefix %s is not one of %s's id prefixes (%s)", prefix, proj.ID, strings.Join(proj.Prefixes(), ", "))
	}
	enums, err := s.checkEnums(proj.ID, in.EnumTags, in.Priority, false)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	if _, has := enums["priority"]; !has {
		if pe, ok := s.schema.Enum(proj.ID, "priority"); ok && pe.Default != "" {
			enums["priority"] = pe.Default
		}
	}
	s.mu.Unlock()
	if len(in.Tags) > MaxTags {
		return nil, errf(CodeInvalid, "more than %d tags", MaxTags)
	}
	if err := checkTags(in.Tags); err != nil {
		return nil, err
	}
	if err := s.checkPeople(in.Assignees); err != nil {
		return nil, err
	}
	if in.ID == "" {
		s.mu.Lock()
		err := s.checkRoadmapLocked(proj.ID, in.Roadmap)
		s.mu.Unlock()
		if err != nil {
			return nil, err
		}
		in.Roadmap = strings.TrimSpace(in.Roadmap)
	}
	links := slices.Clone(in.Links)
	for _, d := range in.DependsOn {
		if _, err := s.Get(ctx, d); err != nil {
			return nil, errf(CodeInvalid, "depends_on %s: no such item", d)
		}
		links = append(links, gitstore.Link{Type: "depends_on", ID: d})
	}
	meta := gitstore.Meta{
		Kind: in.Kind, Title: in.Title, State: in.State, EnumTags: enums, Tags: slices.Compact(in.Tags),
		Area: in.Area, Goal: in.Goal, Roadmap: in.Roadmap, DoneWhen: in.DoneWhen, Thread: in.Thread,
		Needs: in.Needs, Assignees: in.Assignees, Links: links,
	}

	for attempt := 0; attempt < 5; attempt++ {
		id := in.ID
		s.mu.Lock()
		if id == "" {
			id = s.nextIDLocked(proj.ID, prefix)
		}
		meta.Rank = RankAfter(s.lastRankLocked(proj.ID))
		s.mu.Unlock()
		res, err := s.Writer.Submit(ctx, gitstore.Request{Project: proj.ID, ID: id, Op: gitstore.Create{Meta: meta, Body: in.Body}, By: by})
		var ie *gitstore.ErrInvalid
		if errors.As(err, &ie) && strings.HasSuffix(ie.Msg, "already exists") && in.ID == "" {
			continue // someone else took the number (an outside push): try the next
		}
		if err != nil {
			return nil, err
		}
		e := s.refresh(ctx, proj.ID, id, res)
		s.mu.Lock()
		targets := s.agentsIn(append(s.projectAgentsLocked(proj), extractItemMentions(in.Body)...), by.ID)
		s.mu.Unlock()
		s.emit(ctx, Event{Type: "item.created", Project: proj.ID, Item: id, Actor: by.ID, Origin: origin(by),
			Title: id + " " + in.Title, Targets: targets, Wake: by.Wake})
		if as := s.agentsIn(in.Assignees, by.ID); len(as) > 0 {
			s.emit(ctx, Event{Type: "item.assigned", Project: proj.ID, Item: id, Actor: by.ID, Origin: origin(by),
				Title: "Assigned " + id + " " + in.Title, Targets: as, Wake: by.Wake})
		}
		return e, nil
	}
	return nil, errf(CodeBusy, "could not allocate an id for %s", prefix)
}

func (s *Service) projectAgentsLocked(p Project) []string {
	var out []string
	if s.Dir != nil {
		out = append(out, s.Dir.ProjectAgents(p.ID)...)
	}
	return append(out, p.Participants...)
}

func (s *Service) nextIDLocked(project, prefix string) string {
	max := s.issued[project+"/"+prefix]
	for _, e := range s.items {
		if e.Project != project {
			continue
		}
		if p, n, ok := splitID(e.ID); ok && p == prefix && n > max {
			max = n
		}
	}
	s.issued[project+"/"+prefix] = max + 1
	return fmt.Sprintf("%s-%d", prefix, max+1)
}

func (s *Service) lastRankLocked(project string) string {
	last := ""
	for _, e := range s.items {
		if e.Project == project && e.Meta.Rank > last {
			last = e.Meta.Rank
		}
	}
	return last
}

// UpdateIn is task_set_state, task_set_fields, task_assign, task_set_body
// and dependency links in one call. Nil or empty fields are left alone.
type UpdateIn struct {
	State      *string
	StateNote  string
	Title      *string
	EnumTags   map[string]any // a nil value clears the key
	Priority   string
	TagsAdd    []string
	TagsRemove []string
	Area       *string
	Goal       *string
	Roadmap    *string
	DoneWhen   *string
	Thread     *string
	Needs      *string
	RankBefore string // item id
	RankAfter  string // item id
	AssignAdd  []string
	AssignDel  []string
	Body       *string
	DepsAdd    []string
	DepsRemove []string

	rank *string
}

// Update applies field-level changes as one commit. base is the blob sha
// the caller read ("" = no conflict check).
func (s *Service) Update(ctx context.Context, by gitstore.Actor, ref, base string, in UpdateIn) (*Entry, error) {
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, err
	}
	var ops multi
	if in.State != nil {
		if !slices.Contains(validStates, *in.State) {
			return nil, errf(CodeInvalid, "unknown state %s", *in.State)
		}
		if err := s.checkClaim(by, e, *in.State); err != nil {
			return nil, err
		}
		ops = append(ops, gitstore.SetState{State: *in.State, Note: in.StateNote})
	}
	if in.Title != nil {
		t := strings.TrimSpace(*in.Title)
		if utf8.RuneCountInString(t) > MaxTitle {
			return nil, errf(CodeTooLarge, "title over %d characters", MaxTitle)
		}
		in.Title = &t
	}
	if in.RankBefore != "" || in.RankAfter != "" {
		r, err := s.rankFor(e, in.RankBefore, in.RankAfter)
		if err != nil {
			return nil, err
		}
		in.rank = &r
	}
	if in.Roadmap != nil {
		v := strings.TrimSpace(*in.Roadmap)
		s.mu.Lock()
		err := s.checkRoadmapLocked(e.Project, v)
		s.mu.Unlock()
		if err != nil {
			return nil, err
		}
		in.Roadmap = &v
	}
	f := gitstore.SetFields{Title: in.Title, Area: in.Area, Goal: in.Goal, Roadmap: in.Roadmap,
		DoneWhen: in.DoneWhen, Thread: in.Thread, Needs: in.Needs, Rank: in.rank}
	if len(f.Sets()) > 0 {
		ops = append(ops, f)
	}
	if len(in.EnumTags) > 0 || in.Priority != "" {
		enums, err := s.checkEnums(e.Project, in.EnumTags, in.Priority, true)
		if err != nil {
			return nil, err
		}
		ops = append(ops, gitstore.SetEnum{Set: enums})
	}
	if len(in.TagsAdd)+len(in.TagsRemove) > 0 {
		if err := checkTags(in.TagsAdd); err != nil {
			return nil, err
		}
		n := len(e.Meta.Tags)
		for _, t := range in.TagsAdd {
			if !slices.Contains(e.Meta.Tags, t) {
				n++
			}
		}
		if n > MaxTags {
			return nil, errf(CodeInvalid, "more than %d tags", MaxTags)
		}
		ops = append(ops, gitstore.SetTags{Add: in.TagsAdd, Remove: in.TagsRemove})
	}
	if len(in.AssignAdd)+len(in.AssignDel) > 0 {
		if err := s.checkPeople(in.AssignAdd); err != nil {
			return nil, err
		}
		ops = append(ops, gitstore.Assign{Add: in.AssignAdd, Remove: in.AssignDel})
	}
	for _, d := range in.DepsAdd {
		de, err := s.Get(ctx, d)
		if err != nil {
			return nil, errf(CodeInvalid, "depends_on %s: no such item", d)
		}
		if de.Key() == e.Key() {
			return nil, errf(CodeInvalid, "an item cannot depend on itself")
		}
		ops = append(ops, gitstore.AddLink{Link: gitstore.Link{Type: "depends_on", ID: d}})
	}
	for _, d := range in.DepsRemove {
		ops = append(ops, gitstore.RemoveLink{URL: d})
	}
	if in.Body != nil {
		if len(*in.Body) > MaxBody {
			return nil, errf(CodeTooLarge, "body_md over 32 KB")
		}
		ops = append(ops, gitstore.SetBody{Body: *in.Body})
	}
	if len(ops) == 0 {
		return nil, errf(CodeInvalid, "nothing to change")
	}
	before := e
	after, err := s.submit(ctx, e, base, ops, by)
	if err != nil {
		return nil, err
	}
	if added := newOnes(before.Meta.Assignees, after.Meta.Assignees); len(added) > 0 {
		s.emit(ctx, Event{Type: "item.assigned", Project: after.Project, Item: after.ID, Actor: by.ID, Origin: origin(by),
			Title: "Assigned " + after.ID + " " + after.Meta.Title, Targets: s.agentsIn(added, by.ID), Wake: by.Wake})
	}
	if before.Meta.State != after.Meta.State {
		s.emit(ctx, Event{Type: "item.state_changed", Project: after.Project, Item: after.ID, Actor: by.ID, Origin: origin(by),
			Title: fmt.Sprintf("%s %s → %s", after.ID, before.Meta.State, after.Meta.State), Body: in.StateNote,
			Targets: s.agentsIn(after.Meta.Assignees, by.ID), Wake: by.Wake})
	}
	if in.Body != nil {
		if addedM := newOnes(extractItemMentions(before.Body), extractItemMentions(*in.Body)); len(addedM) > 0 {
			if ms := s.agentsIn(addedM, by.ID); len(ms) > 0 {
				s.emit(ctx, Event{Type: "item.commented", Project: after.Project, Item: after.ID, Actor: by.ID, Origin: origin(by),
					Title: "Mentioned in " + after.ID + " " + after.Meta.Title, Body: *in.Body,
					Targets: ms, Wake: by.Wake})
			}
		}
	}
	return after, nil
}

func newOnes(old, cur []string) []string {
	var out []string
	for _, x := range cur {
		if !slices.Contains(old, x) {
			out = append(out, x)
		}
	}
	return out
}

// rankFor computes a rank just before or after another item of the same
// project, between it and its neighbour in rank order.
func (s *Service) rankFor(e *Entry, before, after string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var ranked []string
	for _, o := range s.items {
		if o.Project == e.Project && o.Meta.Rank != "" && o.Key() != e.Key() {
			ranked = append(ranked, o.Meta.Rank)
		}
	}
	slices.Sort(ranked)
	ref := after
	if before != "" {
		ref = before
	}
	o, err := s.resolveLocked(ref)
	if err != nil {
		return "", err
	}
	if o.Project != e.Project {
		return "", errf(CodeInvalid, "%s is in another project", ref)
	}
	if o.Meta.Rank == "" {
		return "", errf(CodeInvalid, "%s has no rank yet; rank it first", ref)
	}
	i := slices.Index(ranked, o.Meta.Rank)
	if before != "" {
		lo := ""
		if i > 0 {
			lo = ranked[i-1]
		}
		return RankBetween(lo, o.Meta.Rank), nil
	}
	hi := ""
	if i+1 < len(ranked) {
		hi = ranked[i+1]
	}
	return RankBetween(o.Meta.Rank, hi), nil
}

// commentOp records the entry id it wrote.
type commentOp struct {
	text string
	id   *string
}

func (o commentOp) Sets() []string   { return nil }
func (o commentOp) Describe() string { return "comment" }
func (o commentOp) Apply(it *gitstore.Item, now time.Time, by gitstore.Actor) error {
	if strings.TrimSpace(o.text) == "" {
		return &gitstore.ErrInvalid{Msg: "empty comment"}
	}
	*o.id = it.AppendLog(now, by, "comment", o.text)
	return nil
}

// Comment appends a comment. No sha needed: comments always merge.
func (s *Service) Comment(ctx context.Context, by gitstore.Actor, ref, text string) (*Entry, string, error) {
	if strings.TrimSpace(text) == "" {
		return nil, "", errf(CodeInvalid, "text_md is empty")
	}
	if len(text) > MaxComment {
		return nil, "", errf(CodeTooLarge, "text_md over 8 KB")
	}
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, "", err
	}
	var entryID string
	after, err := s.submit(ctx, e, e.SHA, commentOp{text: text, id: &entryID}, by)
	if err != nil {
		return nil, "", err
	}
	targets := s.agentsIn(append(append([]string{}, after.Meta.Assignees...), extractItemMentions(text)...), by.ID)
	s.emit(ctx, Event{Type: "item.commented", Project: after.Project, Item: after.ID, Actor: by.ID, Origin: origin(by),
		Title: "Comment on " + after.ID, Body: text, Targets: targets, Wake: by.Wake})
	return after, entryID, nil
}

// Emoji names of the default set (spec §2.7), GitHub style.
var emojiNames = map[string]string{
	"👍": "+1", "👎": "-1", "😄": "laugh", "🎉": "hooray", "😕": "confused", "❤️": "heart", "❤": "heart", "🚀": "rocket", "👀": "eyes",
	"thumbsup": "+1", "thumbsdown": "-1", "+1": "+1", "-1": "-1", "laugh": "laugh", "hooray": "hooray",
	"confused": "confused", "heart": "heart", "rocket": "rocket", "eyes": "eyes",
}

// NormalizeEmoji maps the default set to its names and accepts any other
// single emoji as itself.
func NormalizeEmoji(s string) (string, error) {
	s = strings.TrimSpace(strings.Trim(s, ":"))
	if n, ok := emojiNames[s]; ok {
		return n, nil
	}
	if s == "" || len(s) > 32 || utf8.RuneCountInString(s) > 8 {
		return "", errf(CodeInvalid, "emoji must be one of +1 -1 laugh hooray confused heart rocket eyes, or a single emoji")
	}
	for _, r := range s {
		if r < 0x2000 && r != 0x200d && r != 0xfe0f {
			return "", errf(CodeInvalid, "emoji must be one of +1 -1 laugh hooray confused heart rocket eyes, or a single emoji")
		}
	}
	return s, nil
}

// reactOp toggles a reaction and, for a member's 👍/👎, adds the approval
// log line (spec §2.7). changed reports whether anything happened.
type reactOp struct {
	r        gitstore.React
	approval bool
	changed  *bool
}

func (o reactOp) Sets() []string   { return nil }
func (o reactOp) Describe() string { return o.r.Describe() }
func (o reactOp) Apply(it *gitstore.Item, now time.Time, by gitstore.Actor) error {
	before := it.FieldString("reactions")
	if err := o.r.Apply(it, now, by); err != nil {
		return err
	}
	*o.changed = it.FieldString("reactions") != before
	if *o.changed && len(it.Meta().Reactions) == 0 {
		it.Delete("reactions")
	}
	if *o.changed && o.approval {
		it.AppendLog(now, by, approvalWhat(o.r.Emoji, o.r.Target, o.r.On), "")
	}
	return nil
}

// React adds (on) or removes a reaction on the body or a log entry, and
// returns that target's reactions. A member's 👍/👎 is an approval or a
// decline; an agent's never is (trust rule).
func (s *Service) React(ctx context.Context, by gitstore.Actor, ref, target, emoji string, on bool) (*Entry, map[string][]string, error) {
	emoji, err := NormalizeEmoji(emoji)
	if err != nil {
		return nil, nil, err
	}
	if target == "" {
		target = "body"
	}
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, nil, err
	}
	member := !by.Agent && s.Dir != nil && s.Dir.Kind(by.ID) == "member"
	approval := member && (emoji == "+1" || emoji == "-1")
	changed := false
	after, err := s.submit(ctx, e, e.SHA, reactOp{r: gitstore.React{Target: target, Emoji: emoji, On: on}, approval: approval, changed: &changed}, by)
	if err != nil {
		return nil, nil, err
	}
	if approval && changed {
		typ := map[[2]bool]string{{true, true}: "item.approved", {true, false}: "item.declined"}[[2]bool{on, emoji == "+1"}]
		if !on {
			typ = "item.approval_withdrawn"
		}
		targets := slices.Clone(after.Meta.Assignees)
		for _, l := range after.Log() {
			if l.ID == target && l.Agent {
				targets = append(targets, l.ActorID)
			}
		}
		s.emit(ctx, Event{Type: typ, Project: after.Project, Item: after.ID, Actor: by.ID, Origin: "human",
			Title: by.ID + " " + approvalWhat(emoji, target, on) + " on " + after.ID, Targets: s.agentsIn(targets, by.ID)})
	}
	return after, nonNilMap(after.Meta.Reactions[target]), nil
}

func asBadEnum(err error, out **BadEnumError) bool { return errors.As(err, out) }

// OpenCounts returns open items (not done or dropped) per project and per state.
func (s *Service) OpenCounts(ctx context.Context) (map[string]int, map[string]int, error) {
	if err := s.ensure(ctx); err != nil {
		return nil, nil, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	byP, byS := map[string]int{}, map[string]int{}
	for _, e := range s.items {
		if e.Open() {
			byP[e.Project]++
			byS[e.Meta.State]++
		}
	}
	return byP, byS, nil
}
