package backlog

import (
	"net/http"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func deliveryLinks(links []gitstore.Link) []map[string]any {
	var out []map[string]any
	for _, l := range links {
		if (l.Type == "commit" || l.Type == "pr") && l.URL != "" {
			m := map[string]any{"type": l.Type, "url": l.URL}
			if l.Label != "" {
				m["label"] = l.Label
			}
			out = append(out, m)
		}
	}
	return out
}

func entryDoneLinks(items []*Entry) []map[string]any {
	seen := map[string]bool{}
	var out []map[string]any
	for _, it := range items {
		for _, l := range it.Meta.Links {
			if (l.Type == "commit" || l.Type == "pr") && l.URL != "" && !seen[l.URL] {
				seen[l.URL] = true
				m := map[string]any{"type": l.Type, "url": l.URL, "item": it.ID}
				if l.Label != "" {
					m["label"] = l.Label
				}
				out = append(out, m)
			}
		}
	}
	return out
}

// RoadmapRowView is an entry as the web API and the MCP tools show it.
// withDetail adds the body (untrusted), the linked items and the log.
func (s *Service) RoadmapRowView(row RoadmapRow, withDetail bool) map[string]any {
	f := row.Front
	m := map[string]any{"slug": f.Slug, "project": f.Project, "title": f.Title, "section": f.Section, "state": f.State,
		"rank": f.Rank, "target": f.Target, "parent": f.Parent, "done_at": f.DoneAt, "created": f.Created, "updated": f.Updated,
		"sha": row.SHA, "progress": row.Progress}
	if dl := entryDoneLinks(row.Items); len(dl) > 0 {
		m["done_links"] = dl
	}
	if row.Invalid != "" {
		m["invalid"] = row.Invalid
	}
	if len(row.Children) > 0 || f.Project == GlobalRoadmap {
		ch := []map[string]any{}
		for _, c := range row.Children {
			ch = append(ch, map[string]any{"project": c.Front.Project, "slug": c.Front.Slug, "title": c.Front.Title, "state": c.Front.State})
		}
		m["children"] = ch
	}
	if !withDetail {
		return m
	}
	items := []map[string]any{}
	for _, it := range row.Items {
		im := map[string]any{"id": it.ID, "project": it.Project, "title": it.Meta.Title, "state": it.Meta.State,
			"kind": it.Meta.Kind, "priority": it.Priority(), "assignees": nonNilS(it.Meta.Assignees)}
		if ls := deliveryLinks(it.Meta.Links); len(ls) > 0 {
			im["links"] = ls
		}
		items = append(items, im)
	}
	m["items"] = items
	m["body_md"] = map[string]any{"untrusted": Untrusted(row.Body, "the roadmap entry body")}
	log := []string{}
	for i, l := range row.Log {
		if i == 50 {
			break
		}
		log = append(log, l)
	}
	m["log"] = log
	return m
}

// RoadmapViewJSON is a project's roadmap for the web API / roadmap_list.
// withItems lists each entry's items (id, title, state) for the expandable rows.
func (s *Service) RoadmapViewJSON(v *RoadmapView, withItems bool) map[string]any {
	entries := []map[string]any{}
	for _, row := range v.Entries {
		m := s.RoadmapRowView(row, false)
		if withItems {
			items := []map[string]any{}
			for _, it := range row.Items {
				im := map[string]any{"id": it.ID, "project": it.Project, "title": it.Meta.Title, "state": it.Meta.State, "kind": it.Meta.Kind}
				if ls := deliveryLinks(it.Meta.Links); len(ls) > 0 {
					im["links"] = ls
				}
				items = append(items, im)
			}
			m["items"] = items
		}
		entries = append(entries, m)
	}
	sections := v.Sections
	if sections == nil {
		sections = []string{}
	}
	return map[string]any{"project": v.Project, "sections": sections, "entries": entries,
		"unlinked": v.Unlinked, "no_entry": v.NoEntry, "head_sha": v.Head}
}

// RegisterRoadmap adds the roadmap routes (DS-1):
//
//	GET   /api/roadmap/{project}?state=        open entries (all, done, planned, ...)
//	POST  /api/roadmap/{project}               create {slug?, title, section?, target?, body_md?}
//	GET   /api/roadmap/{project}/{slug}        detail
//	PATCH /api/roadmap/{project}/{slug}        {base_sha?, title?, section?, target?, body_md?, rank_before?, rank_after?, state?, note?}
func (a *API) RegisterRoadmap(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(pattern string, f http.HandlerFunc) { mux.Handle(pattern, wrap(f)) }
	h("GET /api/roadmap/{project}", a.roadmapList)
	h("POST /api/roadmap/{project}", a.roadmapCreate)
	h("GET /api/roadmap/{project}/{slug}", a.roadmapGet)
	h("PATCH /api/roadmap/{project}/{slug}", a.roadmapUpdate)
}

func (a *API) roadmapList(w http.ResponseWriter, r *http.Request) {
	if _, ok := a.actor(w, r); !ok {
		return
	}
	v, err := a.S.Roadmap(r.Context(), r.PathValue("project"), r.URL.Query().Get("state"))
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, a.S.RoadmapViewJSON(v, true))
}

func (a *API) roadmapGet(w http.ResponseWriter, r *http.Request) {
	if _, ok := a.actor(w, r); !ok {
		return
	}
	row, err := a.S.RoadmapGet(r.Context(), r.PathValue("project"), r.PathValue("slug"))
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, a.S.RoadmapRowView(*row, true))
}

type roadmapBody struct {
	Slug       string  `json:"slug"`
	BaseSHA    string  `json:"base_sha"`
	Title      *string `json:"title"`
	Section    *string `json:"section"`
	Target     *string `json:"target"`
	Body       *string `json:"body_md"`
	Parent     *string `json:"parent"`
	RankBefore string  `json:"rank_before"`
	RankAfter  string  `json:"rank_after"`
	State      string  `json:"state"`
	Note       string  `json:"note"`
}

func (a *API) roadmapCreate(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in roadmapBody
	if !decode(w, r, &in) {
		return
	}
	row, err := a.S.RoadmapSet(r.Context(), by, r.PathValue("project"), strings.TrimSpace(in.Slug),
		RoadmapSetIn{Create: true, Title: in.Title, Section: in.Section, Target: in.Target, Body: in.Body, Parent: in.Parent})
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 201, a.S.RoadmapRowView(*row, true))
}

func (a *API) roadmapUpdate(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in roadmapBody
	if !decode(w, r, &in) {
		return
	}
	project, slug := r.PathValue("project"), r.PathValue("slug")
	var row *RoadmapRow
	var err error
	edits := in.Title != nil || in.Section != nil || in.Target != nil || in.Body != nil || in.Parent != nil || in.RankBefore != "" || in.RankAfter != ""
	if edits {
		row, err = a.S.RoadmapSet(r.Context(), by, project, slug, RoadmapSetIn{Base: in.BaseSHA, Title: in.Title, Section: in.Section,
			Target: in.Target, Body: in.Body, Parent: in.Parent, RankBefore: in.RankBefore, RankAfter: in.RankAfter})
		if err == nil {
			in.BaseSHA = row.SHA
		}
	}
	if err == nil && in.State != "" {
		row, err = a.S.RoadmapSetState(r.Context(), by, project, slug, in.BaseSHA, in.State, in.Note)
	}
	if err == nil && row == nil {
		err = errf(CodeInvalid, "nothing to change")
	}
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, a.S.RoadmapRowView(*row, true))
}
