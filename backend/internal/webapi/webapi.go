// Package webapi is the web app's API for agents, runtimes, deliveries and
// the overview (spec §9 /api/*, session cookie). Items live in
// internal/backlog (API there); chat in internal/chat.
//
//	GET  /api/coordinators                      every coordinator with its live state
//	GET  /api/coordinators/{id}                 one coordinator + recent deliveries + pending inbox count
//	PUT  /api/coordinators/{id}/binding         {where, address_kind, address_id}: session / thread / conversation
//	PUT  /api/coordinators/{id}/wake-task       {fire_url, token}: Claude wake task (stored encrypted)
//	POST /api/coordinators/{id}/pause           {reason}
//	POST /api/coordinators/{id}/resume
//	DELETE /api/coordinators/{id}               deregister a coordinator (owner)
//	PUT  /api/runtimes/{id}/wake-task         {fire_url, token}: a Claude account's relay routine (owner)
//	GET  /api/runtimes                    runtimes, their coordinators, and whether they are connected
//	GET  /api/deliveries?coordinator=&state=&route=&limit=   wake log, newest first
//	GET  /api/overview                    counts, recent activity, usage vs the bill guard
package webapi

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/seen"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

// Items is what the overview needs from the backlog (nil: no item counts).
type Items interface {
	// OpenCounts returns open items per project and per state.
	OpenCounts(ctx context.Context) (byProject map[string]int, byState map[string]int, err error)
}

// Guard is the bill guard as configured (spec §10). Spend itself is known
// only to the budget alerts that reach the kill switch service, so the API
// reports the limits and the last spend figure it was given, if any.
type Guard struct {
	Currency string   `json:"currency"`
	Budget   float64  `json:"budget"`    // e.g. 500
	SoftStop float64  `json:"soft_stop"` // e.g. 250: traffic stops
	HardStop float64  `json:"hard_stop"` // e.g. 500: dittoSPACE shut down
	Spent    *float64 `json:"spent"`     // nil: not known here
	SpentAt  string   `json:"spent_at,omitempty"`
}

// API serves the routes. Who is not needed for reads; writes log the member.
type API struct {
	Config *config.Config
	Store  *store.Store
	Wake   *wake.Dispatcher
	Items  Items
	Guard  func() Guard
	Seen              *seen.Tracker // last real use; nil: from the store only
	Now               func() time.Time
	DeleteCoordinator func(ctx context.Context, id string) (wake.DeregisterResult, error)
}

func (a *API) now() time.Time {
	if a.Now != nil {
		return a.Now()
	}
	return time.Now()
}

// Register adds the routes behind wrap (the session check).
func (a *API) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(p string, f http.HandlerFunc) { mux.Handle(p, wrap(f)) }
	h("GET /api/coordinators", a.agents)
	h("GET /api/coordinators/{id}", a.agent)
	h("PUT /api/coordinators/{id}/binding", a.binding)
	h("PUT /api/coordinators/{id}/wake-task", a.wakeTask)
	h("POST /api/coordinators/{id}/pause", a.pause)
	h("POST /api/coordinators/{id}/resume", a.resume)
	h("POST /api/coordinators/{id}/resend", a.resendCoordinator)
	h("POST /api/coordinators/{id}/dismiss", a.dismissCoordinator)
	h("DELETE /api/coordinators/{id}", a.deleteCoordinator)
	h("GET /api/runtimes", a.runtimes)
	h("PUT /api/runtimes/{id}/wake-task", a.runtimeWakeTask)
	h("GET /api/deliveries", a.deliveries)
	h("POST /api/deliveries/{id}/retry", a.retry)
	h("GET /api/overview", a.overview)
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, errCode, msg string) {
	send(w, code, map[string]string{"error": errCode, "message": msg})
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10)).Decode(v); err != nil {
		fail(w, 400, "bad_json", err.Error())
		return false
	}
	return true
}

func ts(t time.Time) any {
	if t.IsZero() {
		return nil
	}
	return t.UTC().Format(time.RFC3339)
}

func nonNil(s []string) []string {
	if s == nil {
		return []string{}
	}
	return s
}

// AgentView is one agent for the Agents screen.
func (a *API) agentView(st *store.State, ag config.Agent) map[string]any {
	rt, _ := a.Config.Runtime(ag.Runtime)
	s := st.Agents[ag.ID]
	if s == nil {
		s = &store.AgentState{Status: "idle"}
	}
	hour := 0
	for _, t := range s.WakesHour {
		if a.now().Sub(t) < time.Hour {
			hour++
		}
	}
	day := 0
	for _, d := range st.Deliveries {
		if d.Agent == ag.ID && d.State != "skipped" && a.now().Sub(d.Created) < 24*time.Hour {
			day++
		}
	}
	status := s.Status
	if !ag.Enabled {
		status = "disabled"
	}
	where := ag.Where
	if s.Where != "" {
		where = s.Where
	}
	pending := 0
	for _, e := range st.Inbox[ag.ID] {
		if e.State != "read" {
			pending++
		}
	}
	_, hasTask := st.WakeTasks[ag.ID]
	return map[string]any{
		"id": ag.ID, "kind": "coordinator", "icon": "🤖", "project": ag.Project,
		"runtime": ag.Runtime, "runtime_kind": rt.Kind, "runtime_label": rt.Label,
		"route": ag.Route, "where": where, "enabled": ag.Enabled,
		"status": status, "pause_reason": s.PauseReason, "note": s.Note, "pending_wake": s.PendingWake,
		"last_wake": ts(s.LastWake), "last_ack": ts(s.LastAck), "last_read": ts(s.LastRead),
		"address":       map[string]any{"kind": addressKind(rt.Kind), "id": s.Session},
		"wake_task_set": hasTask, "inbox_pending": pending, "wake_trigger": s.ClaudeTrigger,
		"subscriptions":   nonNil(ag.Subscriptions),
		"aliases":         nonNil(ag.Aliases),
		"follows":         follows(st, ag),
		"budget":          map[string]any{"wakes_per_hour": ag.Budget.WakesPerHour, "wakes_per_day": ag.Budget.WakesPerDay, "writes_per_hour": ag.Budget.WritesPerHour, "writes_per_day": ag.Budget.WritesPerDay},
		"wakes_last_hour": hour,
		"wakes_last_day":  day,
		"last_seen":       ts(a.Seen.LastIn(st, "coordinator:"+ag.ID)),
		"use_state":       a.useState(st, "coordinator:"+ag.ID, ag.Runtime),
	}
}

func addressKind(runtimeKind string) string {
	switch runtimeKind {
	case "claude":
		return "claude_project"
	case "codex-local":
		return "codex_thread"
	case "antigravity":
		return "antigravity_conversation"
	}
	return ""
}

func (a *API) agents(w http.ResponseWriter, r *http.Request) {
	project := r.URL.Query().Get("project")
	out := []map[string]any{}
	a.Store.View(func(st *store.State) {
		for _, ag := range a.Config.AgentList() {
			if project != "" && ag.Project != project && !slices.Contains(ag.Subscriptions, project) && !st.Joined[store.JoinKey(ag.ID, project)] {
				continue
			}
			out = append(out, a.agentView(st, ag))
		}
	})
	send(w, 200, map[string]any{"coordinators": out})
}

func (a *API) agent(w http.ResponseWriter, r *http.Request) {
	ag, ok := a.Config.Agent(r.PathValue("id"))
	if !ok {
		fail(w, 404, "not_found", "no coordinator "+r.PathValue("id"))
		return
	}
	var out map[string]any
	a.Store.View(func(st *store.State) {
		out = a.agentView(st, ag)
		out["deliveries"] = a.deliveryRows(st, func(d *store.Delivery) bool { return d.Agent == ag.ID }, 20)
	})
	send(w, 200, out)
}

func (a *API) binding(w http.ResponseWriter, r *http.Request) {
	ag, ok := a.Config.Agent(r.PathValue("id"))
	if !ok {
		fail(w, 404, "not_found", "no coordinator")
		return
	}
	var in struct {
		Where       string `json:"where"`
		AddressKind string `json:"address_kind"`
		AddressID   string `json:"address_id"`
		AddressName string `json:"address_name"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.AddressKind == "" {
		rt, _ := a.Config.Runtime(ag.Runtime)
		in.AddressKind = addressKind(rt.Kind)
	}
	if err := a.Wake.Register(ag.ID, in.Where, in.AddressKind, strings.TrimSpace(in.AddressID), strings.TrimSpace(in.AddressName)); err != nil {
		fail(w, 400, "invalid", err.Error())
		return
	}
	a.agent(w, r)
}

func (a *API) wakeTask(w http.ResponseWriter, r *http.Request) {
	var in struct {
		FireURL string `json:"fire_url"`
		Token   string `json:"token"`
	}
	if !decode(w, r, &in) {
		return
	}
	if err := a.Wake.SetWakeTask(r.PathValue("id"), strings.TrimSpace(in.FireURL), strings.TrimSpace(in.Token)); err != nil {
		fail(w, 400, "invalid", err.Error())
		return
	}
	send(w, 200, map[string]any{"coordinator": r.PathValue("id"), "wake_task_set": true})
}

func (a *API) pause(w http.ResponseWriter, r *http.Request) {
	ag, ok := a.Config.Agent(r.PathValue("id"))
	if !ok {
		fail(w, 404, "not_found", "no coordinator")
		return
	}
	var in struct {
		Reason string `json:"reason"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.Reason == "" {
		in.Reason = "paused by a member"
	}
	_ = a.Store.Update(func(st *store.State) error {
		s := st.Agent(ag.ID)
		s.Status, s.PauseReason = "paused", in.Reason
		return nil
	})
	a.agent(w, r)
}

func (a *API) resume(w http.ResponseWriter, r *http.Request) {
	if _, ok := a.Config.Agent(r.PathValue("id")); !ok {
		fail(w, 404, "not_found", "no coordinator")
		return
	}
	a.Wake.Resume(r.PathValue("id"))
	a.agent(w, r)
}

// resendCoordinator retries the coordinator's pending or most recent failed/unread wake (owner only).
func (a *API) resendCoordinator(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can re-send a wake")
		return
	}
	if !sameSite(r) {
		fail(w, 403, "cross_site", "cross-site request")
		return
	}
	id := r.PathValue("id")
	if _, ok := a.Config.Agent(id); !ok {
		fail(w, 404, "not_found", "no coordinator "+id)
		return
	}
	wakeID := ""
	a.Store.View(func(st *store.State) {
		if as := st.Agents[id]; as != nil && as.PendingWake != "" {
			if dl := st.Deliveries[as.PendingWake]; dl != nil && dl.State != "acked" && dl.State != "skipped" {
				wakeID = dl.WakeID
				return
			}
		}
		var best *store.Delivery
		for _, dl := range st.Deliveries {
			if dl.Agent != id || dl.State == "acked" || dl.State == "skipped" {
				continue
			}
			if best == nil || dl.Created.After(best.Created) {
				best = dl
			}
		}
		if best != nil {
			wakeID = best.WakeID
		}
	})
	if wakeID == "" {
		fail(w, 409, "no_pending_wake", "no unacknowledged wake to re-send for "+id)
		return
	}
	out, err := a.Wake.Retry(r.Context(), wakeID)
	switch {
	case errors.Is(err, wake.ErrNoDelivery):
		fail(w, 404, "not_found", "no such delivery")
	case err != nil:
		fail(w, 409, "refused", err.Error())
	default:
		send(w, 200, map[string]any{"delivery": out})
	}
}

// dismissCoordinator clears a coordinator's not_picked_up / stale attention
// state and marks its unread/failed wakes as skipped so it drops off "Needs you".
func (a *API) dismissCoordinator(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can dismiss coordinator alerts")
		return
	}
	if !sameSite(r) {
		fail(w, 403, "cross_site", "cross-site request")
		return
	}
	id := r.PathValue("id")
	if _, ok := a.Config.Agent(id); !ok {
		fail(w, 404, "not_found", "no coordinator "+id)
		return
	}
	if err := a.Store.Update(func(st *store.State) error {
		if as := st.Agents[id]; as != nil {
			if as.Status == "not_picked_up" || as.Status == "stale" {
				as.Status = "idle"
			}
			if as.PendingWake != "" {
				if dl := st.Deliveries[as.PendingWake]; dl != nil && dl.State != "acked" {
					dl.State = "skipped"
				}
				as.PendingWake = ""
			}
		}
		for _, dl := range st.Deliveries {
			if dl.Agent == id && (dl.State == "unread" || dl.State == "failed") {
				dl.State = "skipped"
			}
		}
		return nil
	}); err != nil {
		fail(w, 500, "store_error", err.Error())
		return
	}
	send(w, 200, map[string]any{"dismissed": true, "id": id})
}

// deleteCoordinator deregisters a coordinator (owner only): removes it from
// coordinators.yaml, live config, wake state, claims, and Firestore without
// restarting the server.
func (a *API) deleteCoordinator(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can remove a coordinator")
		return
	}
	if !sameSite(r) {
		fail(w, 403, "cross_site", "cross-site request")
		return
	}
	id := r.PathValue("id")
	ag, ok := a.Config.Agent(id)
	if !ok {
		fail(w, 404, "not_found", "no coordinator "+id)
		return
	}
	var (
		res wake.DeregisterResult
		err error
	)
	if a.DeleteCoordinator != nil {
		res, err = a.DeleteCoordinator(r.Context(), id)
	} else {
		a.Config.RemoveAgent(id)
		if a.Wake != nil {
			res, err = a.Wake.Deregister(r.Context(), id)
		}
	}
	if err != nil {
		fail(w, 502, "not_saved", "could not remove coordinator "+id+": "+err.Error())
		return
	}
	send(w, 200, map[string]any{
		"deregistered":    true,
		"coordinator":     ag.ID,
		"project":         ag.Project,
		"runtime":         ag.Runtime,
		"released_claims": nonNil(res.ReleasedClaims),
		"left_channels":   nonNil(res.LeftProjects),
	})
}

func (a *API) runtimes(w http.ResponseWriter, r *http.Request) {
	out := []map[string]any{}
	a.Store.View(func(st *store.State) {
		for _, rt := range a.Config.Runtimes {
			grants, static := 0, false
			var lastUsed time.Time
			for _, g := range st.Grants {
				if g.Runtime == rt.ID && !g.Revoked {
					grants++
					if g.LastUsed.After(lastUsed) {
						lastUsed = g.LastUsed
					}
				}
			}
			for _, r := range st.StaticTokens {
				if r == rt.ID {
					static = true
				}
			}
			var ags []string
			for _, ag := range a.Config.AgentsOn(rt.ID) {
				ags = append(ags, ag.ID)
			}
			out = append(out, map[string]any{
				"id": rt.ID, "kind": rt.Kind, "label": rt.Label, "auth": rt.Auth, "device": deviceName(st, rt), "device_id": deviceID(st, rt),
				"signed_in": grants > 0 || static, "oauth_grants": grants, "static_token": static, "wake_task_set": st.RuntimeWakeTasks[rt.ID] != nil, "wake_ready": st.RuntimeWakeTasks[rt.ID] != nil,
				"last_used": ts(lastUsed), "last_seen": ts(a.Seen.LastIn(st, "runtime:"+rt.ID)), "state": a.useState(st, "runtime:"+rt.ID, rt.ID), "coordinators": nonNil(ags),
				"budget": map[string]any{"wakes_per_hour": rt.Budget.WakesPerHour, "wakes_per_day": rt.Budget.WakesPerDay},
			})
		}
	})
	send(w, 200, map[string]any{"runtimes": out})
}

func (a *API) deliveryRows(st *store.State, keep func(*store.Delivery) bool, limit int) []map[string]any {
	var ds []*store.Delivery
	for _, d := range st.Deliveries {
		if keep(d) {
			ds = append(ds, d)
		}
	}
	sort.Slice(ds, func(i, j int) bool {
		if !ds[i].Created.Equal(ds[j].Created) {
			return ds[i].Created.After(ds[j].Created)
		}
		return ds[i].WakeID > ds[j].WakeID
	})
	if len(ds) > limit {
		ds = ds[:limit]
	}
	out := make([]map[string]any, 0, len(ds))
	for _, d := range ds {
		evs := []map[string]any{}
		for _, id := range d.Events {
			if e := st.Events[id]; e != nil {
				evs = append(evs, eventRow(e))
			}
		}
		out = append(out, map[string]any{
			"wake_id": d.WakeID, "coordinator": d.Agent, "runtime": d.Runtime, "route": d.Route, "state": d.State,
			"attempts": d.Attempts, "last_error": d.LastError, "skip_reason": d.SkipReason, "depth": d.Depth,
			"events": evs, "created": ts(d.Created), "sent_at": ts(d.SentAt), "acked_at": ts(d.AckedAt),
			"not_before": ts(d.NotBefore),
		})
	}
	return out
}

// eventRow is an event without its body (untrusted text stays in inbox_read).
func eventRow(e *store.Event) map[string]any {
	return map[string]any{"id": e.ID, "type": e.Type, "project": e.Project, "item": e.Item, "origin": e.Origin,
		"depth": e.Depth, "actor": e.Actor, "title": e.Title, "link": e.Link, "targets": nonNil(e.Targets), "at": ts(e.At)}
}

func (a *API) deliveries(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	limit, _ := strconv.Atoi(q.Get("limit"))
	if limit <= 0 || limit > 200 {
		limit = 50
	}
	agent, state, route := q.Get("coordinator"), q.Get("state"), q.Get("route")
	var rows []map[string]any
	a.Store.View(func(st *store.State) {
		rows = a.deliveryRows(st, func(d *store.Delivery) bool {
			return (agent == "" || d.Agent == agent) && (state == "" || d.State == state) && (route == "" || d.Route == route)
		}, limit)
	})
	send(w, 200, map[string]any{"deliveries": rows})
}

func (a *API) overview(w http.ResponseWriter, r *http.Request) {
	now := a.now()
	agents := map[string]int{}
	deliveries := map[string]int{}
	var recent []*store.Event
	a.Store.View(func(st *store.State) {
		for _, ag := range a.Config.AgentList() {
			s := "idle"
			if x := st.Agents[ag.ID]; x != nil && x.Status != "" {
				s = x.Status
			}
			if !ag.Enabled {
				s = "disabled"
			}
			agents[s]++
		}
		for _, d := range st.Deliveries {
			if now.Sub(d.Created) < 24*time.Hour {
				deliveries[d.State]++
			}
		}
		for _, e := range st.Events {
			cp := *e
			recent = append(recent, &cp)
		}
	})
	sort.Slice(recent, func(i, j int) bool { return recent[i].At.After(recent[j].At) })
	if len(recent) > 20 {
		recent = recent[:20]
	}
	rec := make([]map[string]any, 0, len(recent))
	for _, e := range recent {
		rec = append(rec, eventRow(e))
	}
	out := map[string]any{
		"coordinators":        map[string]any{"total": len(a.Config.AgentList()), "by_status": agents},
		"deliveries_last_24h": deliveries,
		"recent":              rec,
		"items":               nil,
		"guard":               nil,
		"generated_at":        ts(now),
	}
	if a.Items != nil {
		byP, byS, err := a.Items.OpenCounts(r.Context())
		if err == nil {
			total := 0
			for _, n := range byP {
				total += n
			}
			out["items"] = map[string]any{"open": total, "by_project": byP, "by_state": byS}
		}
	}
	if a.Guard != nil {
		out["guard"] = a.Guard()
	}
	send(w, 200, out)
}

// signedIn reports whether the runtime has a live OAuth grant or a static token.
func signedIn(st *store.State, runtime string) bool {
	for _, g := range st.Grants {
		if g.Runtime == runtime && !g.Revoked {
			return true
		}
	}
	for _, r := range st.StaticTokens {
		if r == runtime {
			return true
		}
	}
	return false
}

// useState is not_signed_in | never_used | connected (real use in the last
// 10 min) | idle. Issuing a token is not use; MCP calls, companion presence
// and acks are.
func (a *API) useState(st *store.State, key, runtime string) string {
	if !signedIn(st, runtime) {
		return "not_signed_in"
	}
	return seen.State(a.Seen.LastIn(st, key), a.now())
}

// deviceID is the PC that serves a desktop runtime: the one in config, else
// the one paired for it.
func deviceID(st *store.State, rt config.Runtime) string {
	if rt.Device != "" {
		return rt.Device
	}
	return st.RuntimeDevices[rt.ID]
}

// deviceName is that PC's name as given at pairing ("" when none).
func deviceName(st *store.State, rt config.Runtime) string {
	id := deviceID(st, rt)
	if n := st.DeviceNames[id]; n != "" {
		return n
	}
	return id
}

// retry re-sends a delivery (owner only). Response: {"delivery": Outcome}.
func (a *API) retry(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can re-send a wake")
		return
	}
	if !sameSite(r) {
		fail(w, 403, "cross_site", "cross-site request")
		return
	}
	out, err := a.Wake.Retry(r.Context(), r.PathValue("id"))
	switch {
	case errors.Is(err, wake.ErrNoDelivery):
		fail(w, 404, "not_found", "no such delivery")
	case err != nil:
		fail(w, 409, "refused", err.Error())
	default:
		send(w, 200, map[string]any{"delivery": out})
	}
}

// sameSite blocks cross-site posts (the session cookie rides on them): the
// browser's Sec-Fetch-Site, else Origin against the host or forwarded host.
func sameSite(r *http.Request) bool {
	switch r.Header.Get("Sec-Fetch-Site") {
	case "same-origin":
		return true
	case "":
	default:
		return false
	}
	o := r.Header.Get("Origin")
	if o == "" {
		return true // not a browser cross-site request
	}
	u, err := url.Parse(o)
	return err == nil && (u.Host == r.Host || u.Host == r.Header.Get("X-Forwarded-Host"))
}

// follows lists the projects whose broadcast wakes a coordinator gets: its
// own, any configured subscriptions, and any project channels it joined.
func follows(st *store.State, ag config.Agent) []string {
	out := []string{ag.Project}
	var extra []string
	extra = append(extra, ag.Subscriptions...)
	for k := range st.Joined {
		if p, ok := strings.CutPrefix(k, ag.ID+"|"); ok {
			extra = append(extra, p)
		}
	}
	slices.Sort(extra)
	for _, p := range extra {
		if p != "" && !slices.Contains(out, p) {
			out = append(out, p)
		}
	}
	return out
}

// runtimeWakeTask stores a Claude account's relay routine (owner only):
// {fire_url, token} from claude.ai/code/routines. One per runtime wakes all
// its coordinators.
func (a *API) runtimeWakeTask(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can set a wake routine")
		return
	}
	if !sameSite(r) {
		fail(w, 403, "cross_site", "cross-site request")
		return
	}
	var in struct {
		FireURL string `json:"fire_url"`
		Token   string `json:"token"`
	}
	if !decode(w, r, &in) {
		return
	}
	// The per-account relay is retired (a relay run cannot wake a project
	// coordinator): each coordinator has its own wake task instead.
	fail(w, 410, "gone", "the account relay is retired: set each coordinator's own wake task")
}
