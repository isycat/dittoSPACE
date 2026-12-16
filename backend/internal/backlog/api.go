package backlog

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// API is the web app's backlog API (spec §9: /api/* with the session
// cookie). Auth runs in front of it; Who returns the signed-in member.
//
//	GET    /api/projects
//	GET    /api/tags?project=
//	GET    /api/items?project=&q=&state=&kind=&assignee=&limit=&all=1
//	POST   /api/items                                  create
//	GET    /api/items/{project}/{id}                   detail
//	PATCH  /api/items/{project}/{id}                   fields, state, assignees, body, deps (base_sha)
//	POST   /api/items/{project}/{id}/comments          {text_md}
//	POST   /api/items/{project}/{id}/reactions         {part, emoji, on}
//	GET    /api/items/{project}/{id}.md and /items/{project}/{id}.md   raw file
type API struct {
	S   *Service
	Who func(*http.Request) (gitstore.Actor, bool)
}

// Register adds the routes. wrap is the auth middleware.
func (a *API) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(pattern string, f http.HandlerFunc) { mux.Handle(pattern, wrap(f)) }
	h("GET /api/projects", a.projects)
	h("GET /api/tags", a.tags)
	h("GET /api/items", a.list)
	h("POST /api/items", a.create)
	h("GET /api/items/{project}/{id}", a.get)
	h("PATCH /api/items/{project}/{id}", a.update)
	h("POST /api/items/{project}/{id}/comments", a.comment)
	h("POST /api/items/{project}/{id}/reactions", a.react)
	h("GET /items/{project}/{id}", a.raw)
	a.RegisterRoadmap(mux, wrap)
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func sendErr(w http.ResponseWriter, err error) {
	code := Code(err)
	status := map[string]int{CodeInvalid: 400, CodeBadEnum: 400, CodeTooLarge: 413, CodeNotFound: 404, CodeStale: 409, CodeBadRoadmap: 400}[code]
	if status == 0 {
		status = 503
	}
	body := map[string]any{"error": code, "message": err.Error()}
	var be *BadEnumError
	if asBadEnum(err, &be) {
		body["allowed"] = be.Allowed
	}
	send(w, status, body)
}

func (a *API) actor(w http.ResponseWriter, r *http.Request) (gitstore.Actor, bool) {
	by, ok := a.Who(r)
	if !ok {
		send(w, http.StatusUnauthorized, map[string]any{"error": "not_signed_in"})
	}
	return by, ok
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(v); err != nil {
		send(w, http.StatusBadRequest, map[string]any{"error": "bad_json", "message": err.Error()})
		return false
	}
	return true
}

func ref(r *http.Request) string { return r.PathValue("project") + "/" + r.PathValue("id") }

func (a *API) projects(w http.ResponseWriter, r *http.Request) {
	ps, err := a.S.Projects(r.Context())
	if err != nil {
		sendErr(w, err)
		return
	}
	out := []map[string]any{}
	for _, p := range ps {
		out = append(out, map[string]any{"id": p.ID, "key": p.Key, "name": p.Name, "repos": nonNilS(p.Repos),
			"participants": nonNilS(p.Participants), "id_prefixes": p.Prefixes(), "hidden": p.Hidden, "shared": p.Shared,
			"icon": p.IconEmoji(), "icon_image": p.IconImage})
	}
	send(w, 200, map[string]any{"projects": out})
}

func (a *API) tags(w http.ResponseWriter, r *http.Request) {
	p := r.URL.Query().Get("project")
	sc, err := a.S.Schema(r.Context())
	if err != nil {
		sendErr(w, err)
		return
	}
	counts, err := a.S.TagCounts(r.Context(), p)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"enums": sc.For(p), "tags": counts})
}

func (a *API) list(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	q := r.URL.Query()
	limit, _ := strconv.Atoi(q.Get("limit"))
	es, head, err := a.S.ListAll(r.Context(), ListIn{Project: q.Get("project"), State: q.Get("state"), Kind: q.Get("kind"),
		Assignee: q.Get("assignee"), Q: q.Get("q"), Me: by.ID, All: q.Get("all") == "1"})
	if err != nil {
		sendErr(w, err)
		return
	}
	// total counts every match (e.g. the backlog's Done count); rows stop at limit.
	total := len(es)
	if limit <= 0 || limit > MaxList {
		limit = MaxList
	}
	if len(es) > limit {
		es = es[:limit]
	}
	rows := make([]map[string]any, 0, len(es))
	for _, e := range es {
		rows = append(rows, a.S.RowView(e))
	}
	send(w, 200, map[string]any{"rows": rows, "total": total, "head_sha": head})
}

func (a *API) get(w http.ResponseWriter, r *http.Request) {
	if strings.HasSuffix(r.PathValue("id"), ".md") {
		a.raw(w, r)
		return
	}
	e, err := a.S.Get(r.Context(), ref(r))
	if err != nil {
		sendErr(w, err)
		return
	}
	logLimit, _ := strconv.Atoi(r.URL.Query().Get("log_limit"))
	send(w, 200, a.S.DetailView(r.Context(), e, logLimit))
}

// raw serves the item file as markdown (spec §4 "robots without MCP").
func (a *API) raw(w http.ResponseWriter, r *http.Request) {
	id, ok := strings.CutSuffix(r.PathValue("id"), ".md")
	if !ok {
		http.NotFound(w, r)
		return
	}
	e, err := a.S.Get(r.Context(), r.PathValue("project")+"/"+id)
	if err != nil {
		sendErr(w, err)
		return
	}
	b, err := a.S.Writer.Remote.ReadBlob(r.Context(), e.SHA)
	if err != nil {
		sendErr(w, err)
		return
	}
	w.Header().Set("Content-Type", "text/markdown; charset=utf-8")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'")
	w.Header().Set("ETag", `"`+e.SHA+`"`)
	w.Header().Set("Cache-Control", "private, no-cache")
	_, _ = w.Write(b)
}

type createBody struct {
	Project   string          `json:"project"`
	Kind      string          `json:"kind"`
	Title     string          `json:"title"`
	BodyMD    string          `json:"body_md"`
	Prefix    string          `json:"prefix"`
	State     string          `json:"state"`
	EnumTags  map[string]any  `json:"enum_tags"`
	Tags      []string        `json:"tags"`
	Priority  string          `json:"priority"`
	Area      string          `json:"area"`
	Goal      string          `json:"goal"`
	Roadmap   string          `json:"roadmap"`
	DoneWhen  string          `json:"done_when"`
	Thread    string          `json:"thread"`
	Needs     string          `json:"needs"`
	Assignees []string        `json:"assignees"`
	DependsOn []string        `json:"depends_on"`
	Links     []gitstore.Link `json:"links"`
}

func (a *API) create(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in createBody
	if !decode(w, r, &in) {
		return
	}
	e, err := a.S.Create(r.Context(), by, CreateIn{Project: in.Project, Kind: in.Kind, Title: in.Title, Body: in.BodyMD,
		Prefix: in.Prefix, State: in.State, EnumTags: in.EnumTags, Tags: in.Tags, Priority: in.Priority, Area: in.Area,
		Goal: in.Goal, Roadmap: in.Roadmap, DoneWhen: in.DoneWhen, Thread: in.Thread, Needs: in.Needs,
		Assignees: in.Assignees, DependsOn: in.DependsOn, Links: in.Links})
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 201, a.S.DetailView(r.Context(), e, 0))
}

type patchBody struct {
	BaseSHA         string         `json:"base_sha"`
	State           *string        `json:"state"`
	Note            string         `json:"note"`
	Title           *string        `json:"title"`
	EnumTags        map[string]any `json:"enum_tags"`
	Priority        string         `json:"priority"`
	TagsAdd         []string       `json:"tags_add"`
	TagsRemove      []string       `json:"tags_remove"`
	Area            *string        `json:"area"`
	Goal            *string        `json:"goal"`
	Roadmap         *string        `json:"roadmap"`
	DoneWhen        *string        `json:"done_when"`
	Thread          *string        `json:"thread"`
	Needs           *string        `json:"needs"`
	RankBefore      string         `json:"rank_before"`
	RankAfter       string         `json:"rank_after"`
	AssignAdd       []string       `json:"assign_add"`
	AssignRemove    []string       `json:"assign_remove"`
	BodyMD          *string        `json:"body_md"`
	DependsOnAdd    []string       `json:"depends_on_add"`
	DependsOnRemove []string       `json:"depends_on_remove"`
}

func (a *API) update(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in patchBody
	if !decode(w, r, &in) {
		return
	}
	if in.BodyMD != nil && in.BaseSHA == "" {
		send(w, 400, map[string]any{"error": CodeInvalid, "message": "base_sha is required to edit the description"})
		return
	}
	e, err := a.S.Update(r.Context(), by, ref(r), in.BaseSHA, UpdateIn{State: in.State, StateNote: in.Note, Title: in.Title,
		EnumTags: in.EnumTags, Priority: in.Priority, TagsAdd: in.TagsAdd, TagsRemove: in.TagsRemove, Area: in.Area,
		Goal: in.Goal, Roadmap: in.Roadmap, DoneWhen: in.DoneWhen, Thread: in.Thread, Needs: in.Needs,
		RankBefore: in.RankBefore, RankAfter: in.RankAfter, AssignAdd: in.AssignAdd, AssignDel: in.AssignRemove,
		Body: in.BodyMD, DepsAdd: in.DependsOnAdd, DepsRemove: in.DependsOnRemove})
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, a.S.DetailView(r.Context(), e, 0))
}

func (a *API) comment(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in struct {
		TextMD string `json:"text_md"`
	}
	if !decode(w, r, &in) {
		return
	}
	e, eid, err := a.S.Comment(r.Context(), by, ref(r), in.TextMD)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 201, map[string]any{"entry_id": eid, "sha": e.SHA})
}

func (a *API) react(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	var in struct {
		Part  string `json:"part"`
		Emoji string `json:"emoji"`
		On    *bool  `json:"on"`
	}
	if !decode(w, r, &in) {
		return
	}
	on := in.On == nil || *in.On
	e, rs, err := a.S.React(r.Context(), by, ref(r), in.Part, in.Emoji, on)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"reactions": rs, "sha": e.SHA})
}
