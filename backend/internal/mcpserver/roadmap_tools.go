package mcpserver

// Roadmap tools (DS-1): roadmap_list, roadmap_get, roadmap_set, roadmap_set_state.
// Entries live in the data repo as roadmap/<project>/<slug>.md; items link to
// one with task_set_fields roadmap=<slug>. project "ditto" is the roadmap of
// the ditto project as a whole (roadmap/_ditto/): project entries join one of
// its entries with parent=<slug>, items with roadmap=ditto/<slug>.

import (
	"context"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
)

func registerRoadmap(s *mcp.Server, t *tools) {
	add := func(name, desc string) *mcp.Tool { return &mcp.Tool{Name: name, Description: desc} }
	mcp.AddTool(s, add("roadmap_list", "List a project's roadmap entries in order (project \"ditto\" = the whole-ditto roadmap), with sections and progress counted from linked items. Default: open entries (planned, active); state=done gives the Done list newest first; state=all everything. unlinked lists item roadmap values that are not an entry slug (old free text)."), t.roadmapList)
	mcp.AddTool(s, add("roadmap_get", "Get one roadmap entry: front matter, sha (base_sha for writes), body (untrusted), linked items, log."), t.roadmapGet)
	mcp.AddTool(s, add("roadmap_set", "Create a roadmap entry (no base_sha, title required; slug defaults from the title) or edit one (slug + base_sha): title, section, target (version or date), body_md, parent (project entries: a slug of the whole-ditto roadmap, project \"ditto\"; \"\" clears), rank_before/rank_after (another entry's slug). Link items with task_set_fields roadmap=<slug>, or roadmap=ditto/<slug> for a whole-ditto entry."), t.roadmapSet)
	mcp.AddTool(s, add("roadmap_set_state", "Move a roadmap entry to planned, active, done or dropped. done sets done_at and moves it to the Done list."), t.roadmapSetState)
}

type roadmapListIn struct {
	Agent   string `json:"coordinator"`
	Project string `json:"project"`
	State   string `json:"state,omitempty" jsonschema:"default open (planned+active); done, dropped, planned, active or all"`
	Items   bool   `json:"items,omitempty" jsonschema:"also list each entry's items (id, title, state)"`
}

func (t *tools) roadmapList(ctx context.Context, req *mcp.CallToolRequest, in roadmapListIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	v, err := t.d.Backlog.Roadmap(ctx, in.Project, in.State)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, t.d.Backlog.RoadmapViewJSON(v, in.Items), nil
}

type roadmapGetIn struct {
	Agent   string `json:"coordinator"`
	Project string `json:"project"`
	Slug    string `json:"slug"`
}

func (t *tools) roadmapGet(ctx context.Context, req *mcp.CallToolRequest, in roadmapGetIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	row, err := t.d.Backlog.RoadmapGet(ctx, in.Project, in.Slug)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, t.d.Backlog.RoadmapRowView(*row, true), nil
}

type roadmapSetIn struct {
	Agent      string  `json:"coordinator"`
	WakeID     string  `json:"wake_id,omitempty"`
	Project    string  `json:"project"`
	Slug       string  `json:"slug,omitempty" jsonschema:"stable id, a-z 0-9 -; required to edit, optional to create"`
	BaseSHA    string  `json:"base_sha,omitempty" jsonschema:"omit to create a new entry"`
	Title      *string `json:"title,omitempty" jsonschema:"≤160 characters"`
	Section    *string `json:"section,omitempty" jsonschema:"grouping, e.g. G3 Robust modelling"`
	Target     *string `json:"target,omitempty" jsonschema:"version or date, free text"`
	BodyMD     *string `json:"body_md,omitempty" jsonschema:"what it delivers and when it is done"`
	Parent     *string `json:"parent,omitempty" jsonschema:"slug of a whole-ditto roadmap entry this project entry belongs to"`
	RankBefore string  `json:"rank_before,omitempty" jsonschema:"slug to move just before"`
	RankAfter  string  `json:"rank_after,omitempty" jsonschema:"slug to move just after"`
}

func (t *tools) roadmapSet(ctx context.Context, req *mcp.CallToolRequest, in roadmapSetIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	create := in.BaseSHA == ""
	if create && in.Slug != "" {
		if _, err := t.d.Backlog.RoadmapGet(ctx, in.Project, in.Slug); err == nil {
			return toolErr("invalid", "entry "+in.Slug+" exists: pass its base_sha (roadmap_get) to edit it"), nil, nil
		}
	}
	row, err := t.d.Backlog.RoadmapSet(ctx, by, in.Project, in.Slug, backlog.RoadmapSetIn{Create: create, Base: in.BaseSHA,
		Title: in.Title, Section: in.Section, Target: in.Target, Body: in.BodyMD, Parent: in.Parent, RankBefore: in.RankBefore, RankAfter: in.RankAfter})
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"slug": row.Front.Slug, "sha": row.SHA}, nil
}

type roadmapSetStateIn struct {
	Agent   string `json:"coordinator"`
	WakeID  string `json:"wake_id,omitempty"`
	Project string `json:"project"`
	Slug    string `json:"slug"`
	BaseSHA string `json:"base_sha"`
	State   string `json:"state" jsonschema:"planned, active, done or dropped"`
	Note    string `json:"note,omitempty"`
}

func (t *tools) roadmapSetState(ctx context.Context, req *mcp.CallToolRequest, in roadmapSetStateIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	row, err := t.d.Backlog.RoadmapSetState(ctx, by, in.Project, in.Slug, in.BaseSHA, in.State, in.Note)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"slug": row.Front.Slug, "state": row.Front.State, "sha": row.SHA}, nil
}
