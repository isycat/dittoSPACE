package wiki

import (
	"encoding/json"
	"errors"
	"net/http"
	"strconv"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// API is the web app's wiki API (session cookie; auth runs in front).
//
//	GET    /api/wiki/spaces                         spaces with page counts
//	GET    /api/wiki/recent?space=&limit=           recently changed pages
//	GET    /api/wiki/search?q=&space=               full-text search
//	POST   /api/wiki/preview                        {space, body_md} → {html, toc}
//	GET    /api/wiki/{space}/tree?prefix=           page tree
//	GET    /api/wiki/{space}/pages/{path...}        page view (path "" = home)
//	PUT    /api/wiki/{space}/pages/{path...}        create (no base_sha) or edit
//	DELETE /api/wiki/{space}/pages/{path...}?base_sha=
//	POST   /api/wiki/{space}/move                   {path, new_path, base_sha}
//	GET    /api/wiki/{space}/history/{path...}      commits
//	GET    /api/wiki/{space}/version/{path...}?commit=   page at a commit + diff to the one before
type API struct {
	S   *Service
	Who func(*http.Request) (gitstore.Actor, bool)
}

// Register adds the routes. wrap is the auth middleware.
func (a *API) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(pattern string, f http.HandlerFunc) { mux.Handle(pattern, wrap(f)) }
	h("GET /api/wiki/spaces", a.spaces)
	h("GET /api/wiki/recent", a.recent)
	h("GET /api/wiki/search", a.search)
	h("POST /api/wiki/preview", a.preview)
	h("GET /api/wiki/{space}/tree", a.tree)
	h("GET /api/wiki/{space}/pages/{path...}", a.get)
	h("PUT /api/wiki/{space}/pages/{path...}", a.put)
	h("DELETE /api/wiki/{space}/pages/{path...}", a.del)
	h("POST /api/wiki/{space}/move", a.move)
	h("GET /api/wiki/{space}/history/{path...}", a.history)
	h("GET /api/wiki/{space}/version/{path...}", a.version)
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func sendErr(w http.ResponseWriter, err error) {
	code := Code(err)
	status := map[string]int{CodeInvalid: 400, CodeTooLarge: 413, CodeNotFound: 404, CodeStale: 409, CodeExists: 409}[code]
	if status == 0 {
		status = 503
	}
	body := map[string]any{"error": code, "message": err.Error()}
	var e *Error
	if errors.As(err, &e) && e.Current != nil {
		body["current"] = e.Current
	}
	send(w, status, body)
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, MaxBody+(16<<10))).Decode(v); err != nil {
		send(w, http.StatusBadRequest, map[string]any{"error": "bad_json", "message": err.Error()})
		return false
	}
	return true
}

func (a *API) space(w http.ResponseWriter, r *http.Request) (SpaceInfo, bool) {
	sp, err := a.S.Space(r.Context(), r.PathValue("space"))
	if err != nil {
		sendErr(w, err)
		return sp, false
	}
	return sp, true
}

func (a *API) actor(w http.ResponseWriter, r *http.Request) (gitstore.Actor, bool) {
	by, ok := a.Who(r)
	if !ok {
		send(w, http.StatusUnauthorized, map[string]any{"error": "not_signed_in"})
	}
	return by, ok
}

func (a *API) spaces(w http.ResponseWriter, r *http.Request) {
	ss, err := a.S.SpaceList(r.Context())
	if err != nil {
		sendErr(w, err)
		return
	}
	counts, err := a.S.Counts(r.Context())
	if err != nil {
		sendErr(w, err)
		return
	}
	type row struct {
		SpaceInfo
		Pages int `json:"pages"`
	}
	out := make([]row, 0, len(ss))
	for _, s := range ss {
		out = append(out, row{s, counts[s.ID]})
	}
	send(w, 200, map[string]any{"spaces": out})
}

func (a *API) recent(w http.ResponseWriter, r *http.Request) {
	space := r.URL.Query().Get("space")
	if space != "" {
		sp, err := a.S.Space(r.Context(), space)
		if err != nil {
			sendErr(w, err)
			return
		}
		space = sp.ID
	}
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	if limit <= 0 || limit > 50 {
		limit = 10
	}
	hits, err := a.S.Recent(r.Context(), space, limit)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"pages": hits})
}

func (a *API) search(w http.ResponseWriter, r *http.Request) {
	space := r.URL.Query().Get("space")
	if space != "" {
		sp, err := a.S.Space(r.Context(), space)
		if err != nil {
			sendErr(w, err)
			return
		}
		space = sp.ID
	}
	hits, err := a.S.Search(r.Context(), r.URL.Query().Get("q"), space, 30)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"hits": hits})
}

func (a *API) preview(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Space string `json:"space"`
		Body  string `json:"body_md"`
	}
	if !decode(w, r, &in) {
		return
	}
	html, toc := a.S.Preview(r.Context(), in.Space, in.Body)
	send(w, 200, map[string]any{"html": html, "toc": toc})
}

func (a *API) tree(w http.ResponseWriter, r *http.Request) {
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	t, head, err := a.S.Tree(r.Context(), sp.ID, r.URL.Query().Get("prefix"))
	if err != nil {
		sendErr(w, err)
		return
	}
	if t == nil {
		t = []TreeEntry{}
	}
	send(w, 200, map[string]any{"space": sp, "pages": t, "head_sha": head})
}

func (a *API) get(w http.ResponseWriter, r *http.Request) {
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	v, err := a.S.Get(r.Context(), sp.ID, r.PathValue("path"), true)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"space": sp, "page": v})
}

type putIn struct {
	BaseSHA string    `json:"base_sha"`
	Title   *string   `json:"title"`
	Kind    *string   `json:"kind"`
	Tags    *[]string `json:"tags"`
	Status  *string   `json:"status"`
	Body    *string   `json:"body_md"`
}

func (a *API) put(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	var in putIn
	if !decode(w, r, &in) {
		return
	}
	set := SetIn{Space: sp.ID, Path: r.PathValue("path"), BaseSHA: in.BaseSHA, Title: in.Title, Kind: in.Kind, Status: in.Status, Body: in.Body}
	if in.Tags != nil {
		set.Tags = *in.Tags
		if set.Tags == nil {
			set.Tags = []string{}
		}
	}
	p, err := a.S.Set(r.Context(), by, set)
	if err != nil {
		sendErr(w, err)
		return
	}
	v, err := a.S.Get(r.Context(), sp.ID, p.Path, true)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"space": sp, "page": v})
}

func (a *API) del(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	if err := a.S.Delete(r.Context(), by, sp.ID, r.PathValue("path"), r.URL.Query().Get("base_sha")); err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"ok": true})
}

func (a *API) move(w http.ResponseWriter, r *http.Request) {
	by, ok := a.actor(w, r)
	if !ok {
		return
	}
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	var in struct {
		Path    string `json:"path"`
		NewPath string `json:"new_path"`
		BaseSHA string `json:"base_sha"`
	}
	if !decode(w, r, &in) {
		return
	}
	sha, err := a.S.Move(r.Context(), by, sp.ID, in.Path, in.NewPath, in.BaseSHA)
	if err != nil {
		sendErr(w, err)
		return
	}
	np, _ := CleanPath(in.NewPath)
	send(w, 200, map[string]any{"path": np, "sha": sha})
}

func (a *API) history(w http.ResponseWriter, r *http.Request) {
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	cs, err := a.S.History(r.Context(), sp.ID, r.PathValue("path"), 50)
	if err != nil {
		sendErr(w, err)
		return
	}
	send(w, 200, map[string]any{"commits": cs})
}

func (a *API) version(w http.ResponseWriter, r *http.Request) {
	sp, ok := a.space(w, r)
	if !ok {
		return
	}
	commit := r.URL.Query().Get("commit")
	p, err := a.S.Version(r.Context(), sp.ID, r.PathValue("path"), commit)
	if err != nil && Code(err) != CodeNotFound {
		sendErr(w, err)
		return
	}
	diff, err := a.S.DiffAt(r.Context(), sp.ID, r.PathValue("path"), commit)
	if err != nil {
		sendErr(w, err)
		return
	}
	out := map[string]any{"commit": commit, "diff": diff}
	if p != nil {
		html, toc := a.S.Preview(r.Context(), sp.ID, p.Body)
		out["page"] = p
		out["html"] = html
		out["toc"] = toc
	}
	send(w, 200, out)
}
