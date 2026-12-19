package mcpserver

// Backlog tools (spec §4): project_list, people_list, tag_schema, task_list,
// task_get, task_create, task_set_state, task_set_fields, task_assign,
// task_set_body, task_comment, and item targets of reaction_add/reaction_remove (chat.go). They replace
// the proof versions of task_get and task_comment when Deps.Backlog is set.

import (
	"context"
	"slices"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/profile"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// ConfigDirectory is the people directory (spec §2.8) from config. Active,
// when set, gates broadcast wakes for projects a coordinator doesn't own: it
// gets them only while it is active there (owner, 2026-12-15).
type ConfigDirectory struct {
	Config *config.Config
	Active func(coordinator, project string) bool
}

func (c ConfigDirectory) Kind(id string) string {
	if _, ok := c.Config.Member(id); ok {
		return "member"
	}
	if _, ok := c.Config.Agent(id); ok {
		return "coordinator"
	}
	return ""
}

func (c ConfigDirectory) ProjectAgents(project string) []string {
	var out []string
	for _, a := range c.Config.AgentList() {
		if a.Enabled && Receives(c.Config, c.Active, a, project) {
			out = append(out, a.ID)
		}
	}
	return out
}

// WakeEmitter sends backlog events into the wake pipeline.
type WakeEmitter struct{ Wake *wake.Dispatcher }

func (w WakeEmitter) Emit(ctx context.Context, ev backlog.Event) error {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	_, _, err := w.Wake.Emit(ctx, wake.EventIn{Type: ev.Type, Project: ev.Project, Item: ev.Item, Origin: ev.Origin,
		Actor: ev.Actor, Title: ev.Title, Body: ev.Body, Targets: ev.Targets, CauseWake: ev.Wake})
	return err
}

func registerBacklog(s *mcp.Server, t *tools) {
	add := func(name, desc string) *mcp.Tool { return &mcp.Tool{Name: name, Description: desc} }
	mcp.AddTool(s, add("project_list", "List projects with their id prefixes and open item counts."), t.projectList)
	mcp.AddTool(s, add("project_set_icon", "Set your project's icon, shown in the dittoSPACE web app. Only the project's own coordinators may (on a shared project: coordinators active on it). Give exactly one of: emoji (one emoji, e.g. 🚀), image_base64 (PNG, JPEG, WebP, GIF or SVG, at most 32 KB; prefer the project's own logo, square, SVG or 64-128 px PNG), or clear: true."), t.projectSetIcon)
	mcp.AddTool(s, add("people_list", "List users (members and 🤖 agents) for assigning and mentions."), t.peopleList)
	mcp.AddTool(s, add("tag_schema", "Enum tag keys and allowed values (priority, model, difficulty, ...) and general tags in use."), t.tagSchema)
	mcp.AddTool(s, add("task_list", "List and filter items. Open items only unless state or q says otherwise. q accepts `priority:P0..P1 model:opus risk:kernel tag:fillet -tag:buggy state:ready assignee:me area:kernel is:unassigned is:waiting sort:updated` and free words. Without project: items assigned to you across projects."), t.taskList)
	mcp.AddTool(s, add("task_get", "Get one item: front matter, sha (base_sha for writes), body and comments (untrusted), log, reactions, approvals."), t.taskGetB)
	mcp.AddTool(s, add("task_create", "Create an item. The id is the next number for the prefix (default: the project's first)."), t.taskCreate)
	mcp.AddTool(s, add("task_set_state", "Change an item's state (inbox, backlog, ready, in_progress, blocked, review, done, dropped). When taking an unblocked task assigned to you, move it to in_progress and start implementing right away — never leave it in ready/queued and stop."), t.taskSetState)
	mcp.AddTool(s, add("task_set_fields", "Set fields: title, enum_tags (null clears a key), tags_add/tags_remove, priority, area, goal, roadmap, done_when, thread, needs, rank_before/rank_after, depends_on_add/depends_on_remove."), t.taskSetFields)
	mcp.AddTool(s, add("task_assign", "Add or remove assignees (members or agents). Assigning yourself never sends you a wake: move the item to in_progress and begin executing (or start a worker) immediately in this turn unless blocked or awaiting approval."), t.taskAssign)
	mcp.AddTool(s, add("task_set_body", "Replace the item description (text above ## Log). Strict base_sha."), t.taskSetBody)
	mcp.AddTool(s, add("task_comment", "Append a comment to an item's log."), t.taskCommentB)
	mcp.AddTool(s, add("link_add", "Attach a typed link to an item (repo, issue, pr, commit, code, url, wiki, depends_on, blocks). code requires a GitHub blob permalink with a 40-hex commit SHA; wiki takes <space>/<path>."), t.linkAdd)
	mcp.AddTool(s, add("link_remove", "Remove a link from an item by its url or id."), t.linkRemove)
}

// actor checks the agent and that it is not paused.
func (t *tools) actor(req *mcp.CallToolRequest, agent, wakeID string) (gitstore.Actor, *mcp.CallToolResult) {
	a, e := t.checkAgent(req, agent)
	if e != nil {
		return gitstore.Actor{}, e
	}
	paused := false
	if t.d.Store != nil {
		t.d.Store.View(func(st *store.State) {
			if as := st.Agents[a.ID]; as != nil && as.Status == "paused" {
				paused = true
			}
		})
	}
	if paused {
		return gitstore.Actor{}, toolErr("paused", "agent is paused; a member must resume it")
	}
	return gitstore.Actor{ID: a.ID, Agent: true, Runtime: a.Runtime, Wake: wakeID}, nil
}

func bErr(err error) *mcp.CallToolResult {
	code := backlog.Code(err)
	if code == backlog.CodeStale {
		return toolErr(code, err.Error())
	}
	return toolErr(code, err.Error())
}

func (t *tools) row(e *backlog.Entry) map[string]any { return t.d.Backlog.RowView(e) }

func (t *tools) detail(ctx context.Context, e *backlog.Entry, logLimit int) map[string]any {
	return t.d.Backlog.DetailView(ctx, e, logLimit)
}

// --- project_list, people_list, tag_schema ---

type agentIn struct {
	Agent string `json:"coordinator"`
}

func (t *tools) projectList(ctx context.Context, req *mcp.CallToolRequest, in agentIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	ps, err := t.d.Backlog.Projects(ctx)
	if err != nil {
		return bErr(err), nil, nil
	}
	out := []map[string]any{}
	for _, p := range ps {
		open, _, _ := t.d.Backlog.List(ctx, backlog.ListIn{Project: p.ID, Limit: backlog.MaxList, Me: in.Agent})
		mine, _, _ := t.d.Backlog.List(ctx, backlog.ListIn{Project: p.ID, Assignee: "me", Limit: backlog.MaxList, Me: in.Agent})
		out = append(out, map[string]any{"id": p.ID, "key": p.Key, "name": p.Name, "repos": nonNil(p.Repos),
			"participants": nonNil(p.Participants), "id_prefixes": p.Prefixes(), "shared": p.Shared,
			"icon": iconView(p), "counts": map[string]int{"open": len(open), "mine": len(mine)}})
	}
	return nil, map[string]any{"projects": out}, nil
}

type peopleIn struct {
	Agent   string `json:"coordinator"`
	Kind    string `json:"kind,omitempty" jsonschema:"member or coordinator"`
	Project string `json:"project,omitempty"`
}

func (t *tools) peopleList(ctx context.Context, req *mcp.CallToolRequest, in peopleIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	out := []map[string]any{}
	if in.Kind != "coordinator" && in.Project == "" {
		for _, m := range t.d.Config.Members {
			out = append(out, map[string]any{"id": m.ID, "kind": "member", "name": profile.DisplayName(t.d.Config, t.d.Store, m.ID), "icon": ""})
		}
	}
	if in.Kind != "member" {
		for _, a := range t.d.Config.AgentList() {
			if in.Project != "" && !t.d.Config.Follows(a, in.Project) {
				continue
			}
			out = append(out, map[string]any{"id": a.ID, "kind": "coordinator", "name": a.ID, "icon": "🤖",
				"project": a.Project, "runtime": a.Runtime})
		}
	}
	return nil, map[string]any{"people": out}, nil
}

type tagSchemaIn struct {
	Agent   string `json:"coordinator"`
	Project string `json:"project,omitempty"`
}

func (t *tools) tagSchema(ctx context.Context, req *mcp.CallToolRequest, in tagSchemaIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	sc, err := t.d.Backlog.Schema(ctx)
	if err != nil {
		return bErr(err), nil, nil
	}
	enums := []map[string]any{}
	for _, e := range sc.For(in.Project) {
		vals := []map[string]any{}
		for i, v := range e.Values {
			c := ""
			if i < len(e.Colours) {
				c = e.Colours[i]
			}
			vals = append(vals, map[string]any{"value": v, "order": i, "colour": c})
		}
		enums = append(enums, map[string]any{"key": e.Key, "multi": e.Multi, "default": e.Default, "values": vals})
	}
	counts, err := t.d.Backlog.TagCounts(ctx, in.Project)
	if err != nil {
		return bErr(err), nil, nil
	}
	tags := []map[string]any{}
	for k, n := range counts {
		tags = append(tags, map[string]any{"tag": k, "count": n})
	}
	slices.SortFunc(tags, func(a, b map[string]any) int { return b["count"].(int) - a["count"].(int) })
	return nil, map[string]any{"enums": enums, "tags": tags}, nil
}

// --- task_list, task_get ---

type taskListIn struct {
	Agent    string         `json:"coordinator"`
	Project  string         `json:"project,omitempty" jsonschema:"project id or key; omit for items assigned to you across projects"`
	State    string         `json:"state,omitempty"`
	Kind     string         `json:"kind,omitempty"`
	Assignee string         `json:"assignee,omitempty" jsonschema:"any user id; me = you"`
	Enum     map[string]any `json:"enum,omitempty" jsonschema:"e.g. {priority: [P0, P1], model: opus}"`
	TagsAll  []string       `json:"tags_all,omitempty"`
	TagsAny  []string       `json:"tags_any,omitempty"`
	Priority string         `json:"priority,omitempty"`
	Q        string         `json:"q,omitempty" jsonschema:"filter syntax, e.g. priority:P0..P1 model:opus tag:buggy -tag:docs"`
	Limit    int            `json:"limit,omitempty" jsonschema:"≤100, default 25"`
}

func (t *tools) taskList(ctx context.Context, req *mcp.CallToolRequest, in taskListIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	limit := in.Limit
	if limit <= 0 {
		limit = 25
	} else if limit > 100 {
		limit = 100
	}
	es, head, err := t.d.Backlog.List(ctx, backlog.ListIn{Project: in.Project, State: in.State, Kind: in.Kind, Assignee: in.Assignee,
		Enum: in.Enum, TagsAll: in.TagsAll, TagsAny: in.TagsAny, Priority: in.Priority, Q: in.Q, Limit: limit + 1, Me: in.Agent})
	if err != nil {
		return bErr(err), nil, nil
	}
	more := len(es) > limit
	if more {
		es = es[:limit]
	}
	rows := make([]map[string]any, 0, len(es))
	for _, e := range es {
		rows = append(rows, t.row(e))
	}
	out := map[string]any{"rows": rows, "head_sha": head}
	if more {
		out["more"] = true
	}
	return nil, out, nil
}

type taskGetBIn struct {
	Agent    string `json:"coordinator"`
	ID       string `json:"id" jsonschema:"CAD-142, or dittocad/KB-27 when the id is in several projects"`
	LogLimit int    `json:"log_limit,omitempty" jsonschema:"≤50, default 15"`
}

func (t *tools) taskGetB(ctx context.Context, req *mcp.CallToolRequest, in taskGetBIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	e, err := t.d.Backlog.Get(ctx, in.ID)
	if err != nil {
		return bErr(err), nil, nil
	}
	logLimit := in.LogLimit
	if logLimit <= 0 {
		logLimit = 15
	}
	return nil, t.detail(ctx, e, logLimit), nil
}

// --- writes ---

type taskCreateIn struct {
	Agent     string          `json:"coordinator"`
	WakeID    string          `json:"wake_id,omitempty"`
	Project   string          `json:"project"`
	Kind      string          `json:"kind,omitempty" jsonschema:"task, bug, feature or spec (default task)"`
	Title     string          `json:"title" jsonschema:"≤160 characters"`
	BodyMD    string          `json:"body_md,omitempty" jsonschema:"≤32 KB markdown"`
	Prefix    string          `json:"prefix,omitempty" jsonschema:"one of the project's id_prefixes"`
	State     string          `json:"state,omitempty" jsonschema:"default inbox"`
	EnumTags  map[string]any  `json:"enum_tags,omitempty"`
	Tags      []string        `json:"tags,omitempty"`
	Priority  string          `json:"priority,omitempty"`
	Area      string          `json:"area,omitempty"`
	Goal      string          `json:"goal,omitempty"`
	Roadmap   string          `json:"roadmap,omitempty"`
	DoneWhen  string          `json:"done_when,omitempty"`
	Thread    string          `json:"thread,omitempty"`
	Needs     string          `json:"needs,omitempty"`
	Assignees []string        `json:"assignees,omitempty"`
	DependsOn []string        `json:"depends_on,omitempty"`
	Links     []gitstore.Link `json:"links,omitempty"`
}

func (t *tools) taskCreate(ctx context.Context, req *mcp.CallToolRequest, in taskCreateIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, err := t.d.Backlog.Create(ctx, by, backlog.CreateIn{Project: in.Project, Kind: in.Kind, Title: in.Title, Body: in.BodyMD,
		Prefix: in.Prefix, State: in.State, EnumTags: in.EnumTags, Tags: in.Tags, Priority: in.Priority, Area: in.Area,
		Goal: in.Goal, Roadmap: in.Roadmap, DoneWhen: in.DoneWhen, Thread: in.Thread, Needs: in.Needs,
		Assignees: in.Assignees, DependsOn: in.DependsOn, Links: in.Links})
	if err != nil {
		return bErr(err), nil, nil
	}
	out := map[string]any{"id": it.ID, "project": it.Project, "sha": it.SHA, "url": "/items/" + it.Project + "/" + it.ID}
	if note := unstartedSelfNote(in.Agent, it.Meta.State, it.Meta.Assignees); note != "" {
		out["next"] = note
	}
	return nil, out, nil
}

// unstartedSelfNote reminds a coordinator when it leaves an item assigned to
// itself in inbox/backlog/ready: self-assignment never sends a wake, so ending
// the turn leaves the task stuck idle until a human intervenes.
func unstartedSelfNote(agent, state string, assignees []string) string {
	if !slices.Contains(assignees, agent) {
		return ""
	}
	switch state {
	case "inbox", "backlog", "ready":
		return "This item is assigned to you and still in " + state + ": self-assignment never sends a wake, and nothing else will wake you to start it. Move it to in_progress and begin implementing (or launch a worker) now in this turn unless blocked or waiting on owner approval."
	}
	return ""
}

func (t *tools) update(ctx context.Context, req *mcp.CallToolRequest, agent, wakeID, id, base string, u backlog.UpdateIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, agent, wakeID)
	if e != nil {
		return e, nil, nil
	}
	it, err := t.d.Backlog.Update(ctx, by, id, base, u)
	if err != nil {
		return bErr(err), nil, nil
	}
	row := t.row(it)
	if (len(u.AssignAdd) > 0 || u.State != nil) && slices.Contains(it.Meta.Assignees, agent) {
		if note := unstartedSelfNote(agent, it.Meta.State, it.Meta.Assignees); note != "" {
			row["next"] = note
		}
	}
	return nil, row, nil
}

type taskSetStateIn struct {
	Agent   string `json:"coordinator"`
	WakeID  string `json:"wake_id,omitempty"`
	ID      string `json:"id"`
	BaseSHA string `json:"base_sha"`
	State   string `json:"state"`
	Note    string `json:"note,omitempty"`
}

func (t *tools) taskSetState(ctx context.Context, req *mcp.CallToolRequest, in taskSetStateIn) (*mcp.CallToolResult, any, error) {
	return t.update(ctx, req, in.Agent, in.WakeID, in.ID, in.BaseSHA, backlog.UpdateIn{State: &in.State, StateNote: in.Note})
}

type taskSetFieldsIn struct {
	Agent           string         `json:"coordinator"`
	WakeID          string         `json:"wake_id,omitempty"`
	ID              string         `json:"id,omitempty"`
	IDs             []string       `json:"ids,omitempty" jsonschema:"bulk: up to 50 items, no base_sha, field-level merge"`
	BaseSHA         string         `json:"base_sha,omitempty"`
	Title           *string        `json:"title,omitempty"`
	EnumTags        map[string]any `json:"enum_tags,omitempty" jsonschema:"keys given are set; null clears one"`
	TagsAdd         []string       `json:"tags_add,omitempty"`
	TagsRemove      []string       `json:"tags_remove,omitempty"`
	Priority        string         `json:"priority,omitempty"`
	Area            *string        `json:"area,omitempty"`
	Goal            *string        `json:"goal,omitempty"`
	Roadmap         *string        `json:"roadmap,omitempty"`
	DoneWhen        *string        `json:"done_when,omitempty"`
	Thread          *string        `json:"thread,omitempty"`
	Needs           *string        `json:"needs,omitempty"`
	RankBefore      string         `json:"rank_before,omitempty" jsonschema:"item id to move just before"`
	RankAfter       string         `json:"rank_after,omitempty" jsonschema:"item id to move just after"`
	DependsOnAdd    []string       `json:"depends_on_add,omitempty"`
	DependsOnRemove []string       `json:"depends_on_remove,omitempty"`
}

func (t *tools) taskSetFields(ctx context.Context, req *mcp.CallToolRequest, in taskSetFieldsIn) (*mcp.CallToolResult, any, error) {
	u := backlog.UpdateIn{Title: in.Title, EnumTags: in.EnumTags, TagsAdd: in.TagsAdd, TagsRemove: in.TagsRemove,
		Priority: in.Priority, Area: in.Area, Goal: in.Goal, Roadmap: in.Roadmap, DoneWhen: in.DoneWhen, Thread: in.Thread,
		Needs: in.Needs, RankBefore: in.RankBefore, RankAfter: in.RankAfter, DepsAdd: in.DependsOnAdd, DepsRemove: in.DependsOnRemove}
	if len(in.IDs) == 0 {
		return t.update(ctx, req, in.Agent, in.WakeID, in.ID, in.BaseSHA, u)
	}
	if len(in.IDs) > 50 {
		return toolErr("invalid", "at most 50 ids"), nil, nil
	}
	if u.RankBefore != "" || u.RankAfter != "" {
		return toolErr("invalid", "rank_before/rank_after take one id"), nil, nil
	}
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	// The writer batches concurrent submits into one commit.
	type res struct {
		row map[string]any
		err error
	}
	out := make([]res, len(in.IDs))
	done := make(chan struct{})
	for i, id := range in.IDs {
		go func() {
			it, err := t.d.Backlog.Update(ctx, by, id, "", u)
			if err == nil {
				out[i].row = t.row(it)
			}
			out[i].err = err
			done <- struct{}{}
		}()
	}
	for range in.IDs {
		<-done
	}
	rows, errs := []map[string]any{}, []map[string]any{}
	for i, r := range out {
		if r.err != nil {
			errs = append(errs, map[string]any{"id": in.IDs[i], "code": backlog.Code(r.err), "message": r.err.Error()})
		} else {
			rows = append(rows, r.row)
		}
	}
	return nil, map[string]any{"rows": rows, "errors": errs}, nil
}

type taskAssignIn struct {
	Agent   string   `json:"coordinator"`
	WakeID  string   `json:"wake_id,omitempty"`
	ID      string   `json:"id"`
	BaseSHA string   `json:"base_sha,omitempty"`
	Add     []string `json:"add,omitempty"`
	Remove  []string `json:"remove,omitempty"`
}

func (t *tools) taskAssign(ctx context.Context, req *mcp.CallToolRequest, in taskAssignIn) (*mcp.CallToolResult, any, error) {
	return t.update(ctx, req, in.Agent, in.WakeID, in.ID, in.BaseSHA, backlog.UpdateIn{AssignAdd: in.Add, AssignDel: in.Remove})
}

type taskSetBodyIn struct {
	Agent   string `json:"coordinator"`
	WakeID  string `json:"wake_id,omitempty"`
	ID      string `json:"id"`
	BaseSHA string `json:"base_sha"`
	BodyMD  string `json:"body_md"`
}

func (t *tools) taskSetBody(ctx context.Context, req *mcp.CallToolRequest, in taskSetBodyIn) (*mcp.CallToolResult, any, error) {
	if in.BaseSHA == "" {
		return toolErr("invalid", "base_sha is required for task_set_body"), nil, nil
	}
	return t.update(ctx, req, in.Agent, in.WakeID, in.ID, in.BaseSHA, backlog.UpdateIn{Body: &in.BodyMD})
}

func (t *tools) taskCommentB(ctx context.Context, req *mcp.CallToolRequest, in taskCommentIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, eid, err := t.d.Backlog.Comment(ctx, by, in.ID, in.TextMD)
	if err != nil {
		return bErr(err), nil, nil
	}
	out := map[string]any{"sha": it.SHA, "entry_id": eid}
	if note := unstartedSelfNote(in.Agent, it.Meta.State, it.Meta.Assignees); note != "" {
		out["next"] = note
	}
	return nil, out, nil
}

type linkAddIn struct {
	Agent  string `json:"coordinator"`
	WakeID string `json:"wake_id,omitempty"`
	ID     string `json:"id" jsonschema:"item id, or project/id when ambiguous"`
	Type   string `json:"type" jsonschema:"repo, issue, pr, commit, code, url, wiki, depends_on, or blocks"`
	URL    string `json:"url,omitempty" jsonschema:"URL (or item/wiki id for wiki/depends_on/blocks)"`
	Target string `json:"target,omitempty" jsonschema:"item id or wiki <space>/<path> (alias for url on id-based links)"`
	Label  string `json:"label,omitempty" jsonschema:"optional short label (<=160 chars)"`
}

func (t *tools) linkAdd(ctx context.Context, req *mcp.CallToolRequest, in linkAddIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, err := t.d.Backlog.AddLink(ctx, by, in.ID, gitstore.Link{Type: in.Type, URL: in.URL, ID: in.Target, Label: in.Label})
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"id": it.ID, "project": it.Project, "sha": it.SHA, "links": it.Meta.Links}, nil
}

type linkRemoveIn struct {
	Agent  string `json:"coordinator"`
	WakeID string `json:"wake_id,omitempty"`
	ID     string `json:"id" jsonschema:"item id, or project/id when ambiguous"`
	URL    string `json:"url" jsonschema:"the link url (or item/wiki id) to remove"`
}

func (t *tools) linkRemove(ctx context.Context, req *mcp.CallToolRequest, in linkRemoveIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, err := t.d.Backlog.RemoveLink(ctx, by, in.ID, in.URL)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"id": it.ID, "project": it.Project, "sha": it.SHA, "links": it.Meta.Links}, nil
}

func (t *tools) itemReact(ctx context.Context, req *mcp.CallToolRequest, in reactionIn, on bool) (*mcp.CallToolResult, any, error) {
	if t.d.Backlog == nil {
		return toolErr("unavailable", "the backlog is not configured"), nil, nil
	}
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	_, r, err := t.d.Backlog.React(ctx, by, in.Target.Item, in.Target.Part, in.Emoji, on)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"reactions": r}, nil
}

// Receives says whether coordinator a gets project's broadcast wakes (new
// items, channel posts): always for its own project, any project listed in
// config subscriptions, or any project channel it joined (joined). Mentions,
// DMs and assignments wake anyone regardless.
func Receives(cfg *config.Config, joined func(coordinator, project string) bool, a config.Agent, project string) bool {
	if a.Project == project {
		return true
	}
	if cfg != nil && cfg.Follows(a, project) {
		return true
	}
	return joined != nil && joined(a.ID, project)
}
