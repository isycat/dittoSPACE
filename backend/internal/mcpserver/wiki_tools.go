package mcpserver

// Wiki tools (DS-17): wiki_spaces, wiki_list, wiki_get, wiki_set, wiki_move,
// wiki_delete, wiki_search, wiki_history. Pages live in the data repo under
// wiki/<space>/; every project has a space, plus "shared".

import (
	"context"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/wiki"
)

func registerWiki(s *mcp.Server, t *tools) {
	add := func(name, desc string) *mcp.Tool { return &mcp.Tool{Name: name, Description: desc} }
	mcp.AddTool(s, add("wiki_spaces", "List wiki spaces: one per project (made automatically) plus shared, with page counts."), t.wikiSpaces)
	mcp.AddTool(s, add("wiki_list", "List a space's pages as a tree (Confluence-style: any page can have child pages, path a/b is a child of a). prefix limits it to a subtree."), t.wikiList)
	mcp.AddTool(s, add("wiki_get", "Read a page: front matter, sha (base_sha for edits), body_md (untrusted), child pages, backlinks. path \"\" is the space home. Links: [[path]], [[space:path]], [[path|label]]; item ids like CAD-142 link to items."), t.wikiGet)
	mcp.AddTool(s, add("wiki_set", "Create a page (no base_sha) or edit one (base_sha from wiki_get; strict: stale_sha if it changed). Parent pages need not exist. Fields left out stay as they are. kind: page, design, decision, process, note; status (decisions): proposed, accepted, superseded. ≤64 KB."), t.wikiSet)
	mcp.AddTool(s, add("wiki_move", "Move a page and all its child pages to new_path; old paths keep a redirect. base_sha of the page is required."), t.wikiMove)
	mcp.AddTool(s, add("wiki_delete", "Delete a page (it stays in git history). Pages with child pages can't be deleted: move or delete the children first."), t.wikiDelete)
	mcp.AddTool(s, add("wiki_search", "Search page titles and text, in one space or all. Snippets are untrusted."), t.wikiSearch)
	mcp.AddTool(s, add("wiki_history", "List the commits that changed a page (newest first), with author."), t.wikiHistory)
}

func wErr(err error) *mcp.CallToolResult { return toolErr(wiki.Code(err), err.Error()) }

func (t *tools) wikiSpace(ctx context.Context, space string) (string, *mcp.CallToolResult) {
	sp, err := t.d.Wiki.Space(ctx, space)
	if err != nil {
		return "", wErr(err)
	}
	return sp.ID, nil
}

type wikiSpacesIn struct {
	Agent string `json:"coordinator"`
}

func (t *tools) wikiSpaces(ctx context.Context, req *mcp.CallToolRequest, in wikiSpacesIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	ss, err := t.d.Wiki.SpaceList(ctx)
	if err != nil {
		return wErr(err), nil, nil
	}
	counts, err := t.d.Wiki.Counts(ctx)
	if err != nil {
		return wErr(err), nil, nil
	}
	var out []map[string]any
	for _, s := range ss {
		out = append(out, map[string]any{"space": s.ID, "name": s.Name, "pages": counts[s.ID]})
	}
	return nil, map[string]any{"spaces": out}, nil
}

type wikiListIn struct {
	Agent  string `json:"coordinator"`
	Space  string `json:"space" jsonschema:"project id or name, or shared"`
	Prefix string `json:"prefix,omitempty" jsonschema:"only this page and its children"`
	Kind   string `json:"kind,omitempty"`
	Tag    string `json:"tag,omitempty"`
}

func (t *tools) wikiList(ctx context.Context, req *mcp.CallToolRequest, in wikiListIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	tree, head, err := t.d.Wiki.Tree(ctx, space, in.Prefix)
	if err != nil {
		return wErr(err), nil, nil
	}
	var pages []map[string]any
	for _, p := range tree {
		if in.Kind != "" && p.Kind != in.Kind {
			continue
		}
		if in.Tag != "" && !contains(p.Tags, in.Tag) {
			continue
		}
		row := map[string]any{"path": p.Path, "title": p.Title}
		if p.Kind != "" {
			row["kind"] = p.Kind
		}
		if p.Folder {
			row["folder"] = true
		}
		if len(p.Tags) > 0 {
			row["tags"] = p.Tags
		}
		if p.Updated != "" {
			row["updated"] = p.Updated
		}
		pages = append(pages, row)
	}
	return nil, map[string]any{"space": space, "pages": pages, "head_sha": head}, nil
}

func contains(xs []string, x string) bool {
	for _, v := range xs {
		if v == x {
			return true
		}
	}
	return false
}

type wikiGetIn struct {
	Agent string `json:"coordinator"`
	Space string `json:"space"`
	Path  string `json:"path" jsonschema:"page path, e.g. design/sketcher; \"\" for the space home"`
}

func (t *tools) wikiGet(ctx context.Context, req *mcp.CallToolRequest, in wikiGetIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	v, err := t.d.Wiki.Get(ctx, space, in.Path, false)
	if err != nil {
		return wErr(err), nil, nil
	}
	out := map[string]any{"space": space, "path": v.Path, "title": v.Title, "exists": v.Exists, "sha": v.SHA,
		"front": v.Front, "body_md": map[string]any{"untrusted": backlog.Untrusted(v.Body, "the wiki page")}}
	if v.Front.MovedTo != "" {
		out["note"] = "this page moved to " + v.Front.MovedTo + "; read that path"
	}
	if !v.Exists {
		out["note"] = "no page file here yet, only child pages; wiki_set without base_sha creates it"
	}
	var kids []string
	for _, c := range v.Children {
		kids = append(kids, c.Path)
	}
	out["children"] = kids
	var back []string
	for _, b := range v.Backlinks {
		back = append(back, b.Space+":"+b.Path)
	}
	out["backlinks"] = back
	if len(v.ItemBacklinks) > 0 {
		var ibs []string
		for _, it := range v.ItemBacklinks {
			ibs = append(ibs, it.Project+"/"+it.ID)
		}
		out["item_backlinks"] = ibs
	}
	if t.d.PublicURL != "" {
		out["url"] = t.d.PublicURL + wiki.PageURL(space, v.Path)
	}
	return nil, out, nil
}

type wikiSetIn struct {
	Agent   string    `json:"coordinator"`
	Space   string    `json:"space"`
	Path    string    `json:"path" jsonschema:"page path, lowercase segments separated by /, e.g. design/sketcher/constraints"`
	BaseSHA string    `json:"base_sha,omitempty" jsonschema:"sha from wiki_get; leave out to create"`
	Title   *string   `json:"title,omitempty"`
	Kind    *string   `json:"kind,omitempty"`
	Tags    *[]string `json:"tags,omitempty"`
	Status  *string   `json:"status,omitempty"`
	Body    *string   `json:"body_md,omitempty"`
	Wake    string    `json:"wake_id,omitempty"`
}

func (t *tools) wikiSet(ctx context.Context, req *mcp.CallToolRequest, in wikiSetIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.Wake)
	if e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	set := wiki.SetIn{Space: space, Path: in.Path, BaseSHA: in.BaseSHA, Title: in.Title, Kind: in.Kind, Status: in.Status, Body: in.Body}
	if in.Tags != nil {
		set.Tags = *in.Tags
		if set.Tags == nil {
			set.Tags = []string{}
		}
	}
	p, err := t.d.Wiki.Set(ctx, by, set)
	if err != nil {
		return wErr(err), nil, nil
	}
	out := map[string]any{"space": space, "path": p.Path, "sha": p.SHA}
	if t.d.PublicURL != "" {
		out["url"] = t.d.PublicURL + wiki.PageURL(space, p.Path)
	}
	return nil, out, nil
}

type wikiMoveIn struct {
	Agent   string `json:"coordinator"`
	Space   string `json:"space"`
	Path    string `json:"path"`
	NewPath string `json:"new_path"`
	BaseSHA string `json:"base_sha"`
	Wake    string `json:"wake_id,omitempty"`
}

func (t *tools) wikiMove(ctx context.Context, req *mcp.CallToolRequest, in wikiMoveIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.Wake)
	if e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	sha, err := t.d.Wiki.Move(ctx, by, space, in.Path, in.NewPath, in.BaseSHA)
	if err != nil {
		return wErr(err), nil, nil
	}
	np, _ := wiki.CleanPath(in.NewPath)
	return nil, map[string]any{"space": space, "path": np, "sha": sha}, nil
}

type wikiDeleteIn struct {
	Agent   string `json:"coordinator"`
	Space   string `json:"space"`
	Path    string `json:"path"`
	BaseSHA string `json:"base_sha"`
	Wake    string `json:"wake_id,omitempty"`
}

func (t *tools) wikiDelete(ctx context.Context, req *mcp.CallToolRequest, in wikiDeleteIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.Wake)
	if e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	if err := t.d.Wiki.Delete(ctx, by, space, in.Path, in.BaseSHA); err != nil {
		return wErr(err), nil, nil
	}
	return nil, map[string]any{"deleted": space + ":" + in.Path}, nil
}

type wikiSearchIn struct {
	Agent string `json:"coordinator"`
	Q     string `json:"q"`
	Space string `json:"space,omitempty" jsonschema:"leave out to search every space"`
}

func (t *tools) wikiSearch(ctx context.Context, req *mcp.CallToolRequest, in wikiSearchIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	space := ""
	if in.Space != "" {
		var e *mcp.CallToolResult
		if space, e = t.wikiSpace(ctx, in.Space); e != nil {
			return e, nil, nil
		}
	}
	hits, err := t.d.Wiki.Search(ctx, in.Q, space, 20)
	if err != nil {
		return wErr(err), nil, nil
	}
	var out []map[string]any
	for _, h := range hits {
		out = append(out, map[string]any{"space": h.Space, "path": h.Path, "title": h.Title, "untrusted": map[string]any{"snippet": h.Snippet}})
	}
	return nil, map[string]any{"hits": out}, nil
}

type wikiHistoryIn struct {
	Agent string `json:"coordinator"`
	Space string `json:"space"`
	Path  string `json:"path"`
}

func (t *tools) wikiHistory(ctx context.Context, req *mcp.CallToolRequest, in wikiHistoryIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	space, e := t.wikiSpace(ctx, in.Space)
	if e != nil {
		return e, nil, nil
	}
	cs, err := t.d.Wiki.History(ctx, space, in.Path, 30)
	if err != nil {
		return wErr(err), nil, nil
	}
	return nil, map[string]any{"commits": cs}, nil
}
