// Package admin is the stub's owner-only control surface for the proofs.
// It stands in for screens that do not exist yet (Settings → Runtimes,
// Agents → Wake token, companion pairing) and for the web/webhook event
// sources. Auth: header X-DS-Owner-Key (stub; real auth is the Firebase
// session cookie with role owner, spec §3.1).
package admin

import (
	"context"
	"encoding/json"
	"net/http"
	"sort"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

type Admin struct {
	OwnerKey string
	Auth     *authz.Server
	Wake     *wake.Dispatcher
	Store    *store.Store
}

func (a *Admin) Register(mux *http.ServeMux) {
	mux.Handle("POST /admin/static-token", a.guard(a.staticToken))
	mux.Handle("POST /admin/wake-task", a.guard(a.wakeTask))
	mux.Handle("POST /admin/events", a.guard(a.event))
	mux.Handle("POST /admin/grants/revoke", a.guard(a.revoke))
	mux.Handle("POST /admin/agents/resume", a.guard(a.resume))
	mux.Handle("POST /admin/agents/register", a.guard(a.register))
	mux.Handle("GET /admin/state", a.guard(a.state))
}

func (a *Admin) guard(f func(http.ResponseWriter, *http.Request)) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !authz.CheckOwnerKey(a.OwnerKey, r.Header.Get("X-DS-Owner-Key")) {
			http.Error(w, "owner key required", http.StatusUnauthorized)
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
		f(w, r)
	})
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	_ = enc.Encode(v)
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		reply(w, 400, map[string]string{"error": "bad JSON: " + err.Error()})
		return false
	}
	return true
}

// staticToken mints a static token for a static-auth runtime and returns it
// once. Stand-in for companion pairing (§3.4), where the companion mints it.
func (a *Admin) staticToken(w http.ResponseWriter, r *http.Request) {
	var in struct{ Runtime string }
	if !decode(w, r, &in) {
		return
	}
	tok, err := authz.MintStatic(in.Runtime)
	if err == nil {
		err = a.Auth.AddStatic(tok)
	}
	if err != nil {
		reply(w, 400, map[string]string{"error": err.Error()})
		return
	}
	reply(w, 200, map[string]string{"runtime": in.Runtime, "token": tok, "note": "Shown once. Only its hash is stored. Minting again replaces it."})
}

func (a *Admin) wakeTask(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Agent   string `json:"coordinator"`
		FireURL string `json:"fire_url"`
		Token   string `json:"token"`
	}
	if !decode(w, r, &in) {
		return
	}
	if err := a.Wake.SetWakeTask(in.Agent, in.FireURL, in.Token); err != nil {
		reply(w, 400, map[string]string{"error": err.Error()})
		return
	}
	reply(w, 200, map[string]string{"coordinator": in.Agent, "stored": "encrypted"})
}

// event injects a human event, as the web app would (e.g. assigning the
// agent or mentioning it). The owner key authors as "admin", never as a
// person: the event has no actor field, so nobody can post as a member here.
// Only a verified web session produces a person's (human) event.
func (a *Admin) event(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Type    string   `json:"type"`
		Project string   `json:"project"`
		Item    string   `json:"item"`
		Title   string   `json:"title"`
		Body    string   `json:"body"`
		Targets []string `json:"targets"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.Type == "" {
		in.Type = "item.assigned"
	}
	if len(in.Targets) == 0 {
		reply(w, 400, map[string]string{"error": "targets required"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 9*time.Second) // under GitHub's 10 s, same budget as webhooks
	defer cancel()
	id, outs, err := a.Wake.Emit(ctx, wake.EventIn{
		Type: in.Type, Project: in.Project, Item: in.Item, Origin: "admin", Actor: "admin",
		Title: in.Title, Body: in.Body, Targets: in.Targets,
	})
	if err != nil {
		reply(w, 500, map[string]string{"error": err.Error()})
		return
	}
	reply(w, 200, map[string]any{"event_id": id, "outcomes": outs})
}

func (a *Admin) revoke(w http.ResponseWriter, r *http.Request) {
	var in struct{ Runtime string }
	if !decode(w, r, &in) {
		return
	}
	reply(w, 200, map[string]any{"runtime": in.Runtime, "revoked_grants": a.Auth.RevokeRuntime(in.Runtime)})
}

func (a *Admin) resume(w http.ResponseWriter, r *http.Request) {
	var in struct{ Agent string }
	if !decode(w, r, &in) {
		return
	}
	a.Wake.Resume(in.Agent)
	reply(w, 200, map[string]string{"coordinator": in.Agent, "resumed": "ok"})
}

// state shows agents, recent deliveries and grants, without secrets.
func (a *Admin) state(w http.ResponseWriter, r *http.Request) {
	type grant struct {
		ID, Runtime, Client string
		Revoked             bool
		Created, LastUsed   time.Time
	}
	out := map[string]any{}
	a.Store.View(func(st *store.State) {
		out["coordinators"] = st.Agents
		var ds []*store.Delivery
		for _, d := range st.Deliveries {
			cp := *d
			ds = append(ds, &cp)
		}
		sort.Slice(ds, func(i, j int) bool { return ds[i].Created.After(ds[j].Created) })
		if len(ds) > 30 {
			ds = ds[:30]
		}
		out["deliveries"] = ds
		var gs []grant
		for _, g := range st.Grants {
			gs = append(gs, grant{g.ID, g.Runtime, g.ClientName, g.Revoked, g.Created, g.LastUsed})
		}
		out["grants"] = gs
		rts := map[string]int{}
		for _, rt := range st.StaticTokens {
			rts[rt]++
		}
		out["static_token_runtimes"] = rts
		wt := []string{}
		for ag := range st.WakeTasks {
			wt = append(wt, ag)
		}
		out["wake_tasks_configured"] = wt
	})
	reply(w, 200, out)
}

// register records a coordinator's address on its behalf (owner key), e.g.
// a Claude coordinator's claude.ai project id, name and wake task when its
// connector still has the old register schema.
func (a *Admin) register(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Agent, Where, Kind, ID, Name, Trigger string
	}
	if !decode(w, r, &in) {
		return
	}
	if _, ok := a.Wake.Config.Agent(in.Agent); !ok {
		reply(w, 404, map[string]string{"error": "unknown coordinator"})
		return
	}
	if err := a.Wake.Register(in.Agent, in.Where, in.Kind, in.ID, in.Name, in.Trigger); err != nil {
		reply(w, 400, map[string]string{"error": err.Error()})
		return
	}
	reply(w, 200, map[string]string{"coordinator": in.Agent, "registered": "ok"})
}
