// Package wake turns events into inbox entries and wakes (spec §5.1, §5.5,
// §5.6): one unacked wake per agent, coalescing, depth limit, no self-wake,
// pair cap, per-agent wake budget, and the Claude wake-task route.
//
// Not in this slice: companion routes (codex-app-server, antigravity-sidecar
// deliveries are stored as pending for the companion), triage, global
// breaker, chat system messages on pause.
package wake

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

const (
	RouteClaude = "claude-wake-task"
	RouteManual = "manual"
	MaxBody     = 4 << 10
)

type Decryptor interface {
	Decrypt(string) (string, error)
	Encrypt(string) (string, error)
}

type Dispatcher struct {
	// ClaudeProjectName maps a dittoSPACE project id to the claude.ai project
	// name its Claude coordinator lives in, when the coordinator registered
	// none (default: the project's display name).
	ClaudeProjectName func(project string) string
	// Debounce is the batching window after a wake is sent (0: DefaultDebounce).
	Debounce time.Duration
	trailMu  sync.Mutex
	trails   map[string]bool
	Store    *store.Store
	Config   *config.Config
	Keys     Decryptor
	// Secrets holds fire tokens (Secret Manager); nil refuses new wake tasks.
	Secrets Secrets
	Firer   Firer
	Log     *slog.Logger
	Now     func() time.Time
	// Mirror, when set, gets every new or re-sent delivery on a companion
	// route (not the Claude wake task, not manual) after it is stored, so the
	// companion's Firestore listener sees it (spec §2.5).
	Mirror func(ctx context.Context, dl store.Delivery)
	// OnPaused, when set, is told about a coordinator this dispatcher just
	// paused (wake budget), so the owner's PC can show it.
	OnPaused func(ctx context.Context, agent, reason string)
	// OnProblem, when set, is told loudly about a wake that went wrong: a
	// fire that failed, a fired wake not read in time, or a run that
	// reported it could not act (wake_error). Wakes never fail quietly.
	OnProblem func(ctx context.Context, agent, wakeID, problem string)
	// AckWatch overrides the unread window (tests).
	AckWatch time.Duration

	sweepMu   sync.Mutex
	lastSweep time.Time

	pairMu sync.Mutex
	pairs  map[string][]time.Time // "A>B" -> wake times in the last hour
}

func (d *Dispatcher) now() time.Time {
	if d.Now != nil {
		return d.Now()
	}
	return time.Now()
}

func (d *Dispatcher) log() *slog.Logger {
	if d.Log != nil {
		return d.Log
	}
	return slog.Default()
}

func newID(prefix string) string {
	b := make([]byte, 4)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

// EventIn is a new event from the web, an MCP tool or a webhook.
type EventIn struct {
	Type, Project, Item, Origin, Actor, Title, Link, Body string
	Targets                                               []string
	// CauseWake binds an agent-caused event to the wake it is working on
	// (the tool's wake_id, or the actor's current acked wake when empty).
	CauseWake string
}

// Outcome reports what happened for one target.
type Outcome struct {
	Agent  string `json:"coordinator"`
	Result string `json:"result"` // new_wake | resent | coalesced | skipped | paused | unknown_agent
	WakeID string `json:"wake_id,omitempty"`
	Reason string `json:"reason,omitempty"`
	State  string `json:"delivery_state,omitempty"`
	Error  string `json:"error,omitempty"`

	justPaused bool          // this event paused the coordinator (OnPaused)
	holdFor    time.Duration // a new wake waits this long, then is sent once
}

// DefaultDebounce batches events that arrive right after a wake was sent
// into one more wake when the window closes (owner 2026-12-16).
const DefaultDebounce = 5 * time.Second

func (d *Dispatcher) debounce() time.Duration {
	if d.Debounce > 0 {
		return d.Debounce
	}
	return DefaultDebounce
}

// holdSend sends a held wake when its debounce window closes: one send, with
// every event that arrived meanwhile. A wake id that was already sent is never
// sent again (owner 2026-12-16: either one wake with both events, or one each).
func (d *Dispatcher) holdSend(wakeID string, after time.Duration) {
	time.AfterFunc(after, func() { d.releaseHeld(wakeID, true) })
}

// releaseHeld sends a held wake once its window has closed. Timers can be
// late or lost (Cloud Run throttles CPU between requests, restarts drop
// them), so Sweep calls this too.
func (d *Dispatcher) releaseHeld(wakeID string, timer bool) {
	var (
		job    *sendJob
		mirror *store.Delivery
	)
	now := d.now()
	_ = d.Store.Update(func(st *store.State) error {
		dl := st.Deliveries[wakeID]
		if dl == nil || dl.State != "pending" || dl.HoldUntil.IsZero() || !timer && now.Before(dl.HoldUntil) {
			return nil
		}
		dl.HoldUntil = time.Time{}
		job = d.job(st, dl)
		if dl.Route != RouteClaude && dl.Route != RouteManual {
			c := *dl
			mirror = &c
		}
		return nil
	})
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if mirror != nil && d.Mirror != nil {
		d.Mirror(ctx, *mirror)
	}
	if job != nil {
		d.send(ctx, *job)
	}
}

// Sweep does what the timers may have missed: it sends held wakes whose
// window has closed and flags sent wakes nobody read in time. It runs at
// start and, at most every few seconds, while the server handles a request.
func (d *Dispatcher) Sweep() {
	now := d.now()
	d.sweepMu.Lock()
	if now.Sub(d.lastSweep) < 5*time.Second && !d.lastSweep.IsZero() {
		d.sweepMu.Unlock()
		return
	}
	d.lastSweep = now
	d.sweepMu.Unlock()
	var held, unread [][2]string
	d.Store.View(func(st *store.State) {
		for id, dl := range st.Deliveries {
			win := d.routeAckWindow(dl.Route)
			switch {
			case dl.State == "pending" && !dl.HoldUntil.IsZero() && !now.Before(dl.HoldUntil):
				held = append(held, [2]string{dl.Agent, id})
			case (dl.State == "sent" || dl.State == "relayed") && !dl.SentAt.IsZero() && now.Sub(dl.SentAt) >= win:
				unread = append(unread, [2]string{dl.Agent, id})
			}
		}
	})
	for _, h := range held {
		d.releaseHeld(h[1], false)
	}
	for _, u := range unread {
		d.checkUnread(u[0], u[1], d.ackWindow())
	}
}

type sendJob struct {
	wakeID, agent, fireURL, tokenEnc string
	text                             string // the fire's text
}

// Emit stores the event, fans it out and sends any wakes, all inside the
// caller's request (spec §5.1: no background work after the response).
func (d *Dispatcher) Emit(ctx context.Context, in EventIn) (string, []Outcome, error) {
	if len(in.Body) > MaxBody {
		cut := MaxBody
		for cut > 0 && !utf8.RuneStart(in.Body[cut]) {
			cut--
		}
		in.Body = in.Body[:cut] + "…[cut: the full text is at the link]"
	}
	now := d.now()
	lim := d.Config.Limits
	ev := &store.Event{
		ID: newID("e_"), Type: in.Type, Project: in.Project, Item: in.Item, Origin: in.Origin,
		Actor: in.Actor, Title: in.Title, Link: in.Link, Body: in.Body, At: now.UTC(),
	}
	if m, ok := d.Config.Member(in.Actor); ok && in.Origin == "human" && m.Role == "owner" {
		ev.Owner = true // from the server's own auth, never from the text
	}
	var outs []Outcome
	var jobs []sendJob
	err := d.Store.Update(func(st *store.State) error {
		// Depth (spec §5.6, R6).
		if in.Origin == "coordinator" {
			ev.Depth = 1
			cause := in.CauseWake
			if a := st.Agents[in.Actor]; cause == "" && a != nil && a.Status != "idle" {
				cause = a.PendingWake
			}
			if dl := st.Deliveries[cause]; cause != "" && dl != nil && dl.Agent == in.Actor {
				ev.Depth = dl.Depth + 1
			}
		}
		for _, t := range in.Targets {
			if t == in.Actor {
				continue // no self-wake
			}
			ev.Targets = append(ev.Targets, t)
		}
		st.Events[ev.ID] = ev
		for _, t := range ev.Targets {
			o, job := d.fanOut(st, ev, t, now, lim)
			outs = append(outs, o)
			if job != nil {
				jobs = append(jobs, *job)
			}
		}
		return nil
	})
	if err != nil {
		return "", nil, err
	}
	if d.Mirror != nil {
		var mirror []store.Delivery
		d.Store.View(func(st *store.State) {
			for _, o := range outs {
				if dl := st.Deliveries[o.WakeID]; dl != nil && (o.Result == "new_wake" || o.Result == "resent") && dl.Route != RouteClaude && dl.Route != RouteManual {
					mirror = append(mirror, *dl)
				}
			}
		})
		for _, dl := range mirror {
			d.Mirror(ctx, dl)
		}
	}
	// Send outside the lock, in parallel, 5 s each (spec §5.1, R33).
	if len(jobs) > 0 {
		res := make([]Outcome, len(jobs))
		var wg sync.WaitGroup
		for i, j := range jobs {
			wg.Add(1)
			go func(i int, j sendJob) {
				defer wg.Done()
				res[i] = d.send(ctx, j)
			}(i, j)
		}
		wg.Wait()
		for _, r := range res {
			for k := range outs {
				if outs[k].Agent == r.Agent && outs[k].WakeID == r.WakeID {
					outs[k].State, outs[k].Error = r.State, r.Error
				}
			}
		}
	}
	for _, o := range outs {
		if o.justPaused && d.OnPaused != nil {
			d.OnPaused(ctx, o.Agent, o.Reason)
		}
		if o.holdFor > 0 {
			d.holdSend(o.WakeID, o.holdFor)
		}
		d.log().Info("fanout", "event_id", ev.ID, "type", ev.Type, "depth", ev.Depth, "coordinator", o.Agent,
			"result", o.Result, "wake_id", o.WakeID, "reason", o.Reason, "state", o.State, "err", o.Error)
	}
	return ev.ID, outs, nil
}

func (d *Dispatcher) pairAllowed(from, to string, human bool, now time.Time, cap int) bool {
	d.pairMu.Lock()
	defer d.pairMu.Unlock()
	if d.pairs == nil {
		d.pairs = map[string][]time.Time{}
	}
	if human {
		// A human event reaching B resets every pair cap into B.
		for k := range d.pairs {
			if len(k) > len(to) && k[len(k)-len(to)-1:] == ">"+to {
				delete(d.pairs, k)
			}
		}
		return true
	}
	k := from + ">" + to
	var keep []time.Time
	for _, t := range d.pairs[k] {
		if now.Sub(t) < time.Hour {
			keep = append(keep, t)
		}
	}
	if len(keep) >= cap {
		d.pairs[k] = keep
		return false
	}
	d.pairs[k] = append(keep, now)
	return true
}

func (d *Dispatcher) fanOut(st *store.State, ev *store.Event, target string, now time.Time, lim config.Limits) (Outcome, *sendJob) {
	cfg, ok := d.Config.Agent(target)
	if !ok || !cfg.Enabled {
		return Outcome{Agent: target, Result: "unknown_agent"}, nil
	}
	o := Outcome{Agent: target}
	skip := func(reason string) (Outcome, *sendJob) {
		dl := &store.Delivery{WakeID: newID("w_"), Agent: target, Runtime: cfg.Runtime, Route: cfg.Route,
			State: "skipped", SkipReason: reason, Events: []string{ev.ID}, Depth: ev.Depth, Created: now}
		st.Deliveries[dl.WakeID] = dl
		o.Result, o.Reason, o.WakeID = "skipped", reason, dl.WakeID
		return o, nil
	}
	if ev.Depth > lim.MaxDepth {
		return skip("depth")
	}
	if ev.Origin == "coordinator" && !d.pairAllowed(ev.Actor, target, false, now, lim.PairCapPerHour) {
		return skip("pair_cap")
	}
	if ev.Origin != "coordinator" {
		d.pairAllowed("", target, true, now, 0)
	}
	a := st.Agent(target)
	inbox := st.InboxOf(target)
	inbox[ev.ID] = &store.InboxEntry{EventID: ev.ID, State: "pending", At: now}
	if a.Status == "paused" {
		o.Result, o.Reason = "paused", a.PauseReason
		return o, nil
	}

	var dl *store.Delivery
	if a.PendingWake != "" {
		dl = st.Deliveries[a.PendingWake]
	}
	workTO := time.Duration(lim.WorkingTimeoutMin) * time.Minute
	switch {
	case dl == nil:
		// idle: new wake below
	case a.Status == "working" && now.Sub(a.LastRead) > workTO:
		// Stale: turn ended without the final empty read. New wake, and
		// returned-but-unconfirmed entries come back (R3).
		for _, e := range inbox {
			if e.State == "returned" {
				e.State = "pending"
			}
		}
		dl = nil
	case dl.State == "failed" && !now.Before(dl.NotBefore):
		return d.resend(st, a, dl, ev, cfg, now, o)
	case a.Status == "working":
		// No "working" hold (owner 2026-12-16: "a seconds debounce"): a
		// coordinator that already read its wake gets a new one for a new
		// event, on every runtime. Events right after it batch into that new
		// wake through the debounce below.
		dl = nil
	case (dl.State == "sent" || dl.State == "relayed") && a.Status != "working":
		// The wake just sent is never sent again. A new event starts a new wake
		// with only the new events: at once past the debounce window, or held
		// until the window closes (events in between join it, one send).
		hold := d.debounce() - now.Sub(dl.SentAt)
		if !d.takeWakeBudget(a, cfg, now) {
			a.Status, a.PauseReason = "paused", "wake budget exceeded"
			o.Result, o.Reason, o.justPaused = "paused", a.PauseReason, true
			return o, nil
		}
		nd := &store.Delivery{WakeID: newID("w_"), Agent: target, Runtime: cfg.Runtime, Route: cfg.Route,
			State: "pending", Events: []string{ev.ID}, Depth: ev.Depth, Created: now, Attempts: 1}
		st.Deliveries[nd.WakeID] = nd
		a.PendingWake, a.Status, a.LastWake = nd.WakeID, "woken", now
		for _, e := range inbox {
			if e.State == "pending" && e.EventID == ev.ID {
				e.WakeID = nd.WakeID
			}
		}
		o.WakeID = nd.WakeID
		if hold > 0 {
			nd.HoldUntil = now.Add(hold)
			o.Result, o.holdFor = "held", hold
			return o, nil
		}
		o.Result = "new_wake"
		return o, d.job(st, nd)
	default:
		dl.Events = append(dl.Events, ev.ID)
		if ev.Depth > dl.Depth {
			dl.Depth = ev.Depth
		}
		o.Result, o.WakeID = "coalesced", dl.WakeID
		if dl.State == "pending" && !dl.HoldUntil.IsZero() && !now.Before(dl.HoldUntil) {
			// A held wake whose window has closed (its timer has not run
			// yet): send it now, once, with this event.
			dl.HoldUntil = time.Time{}
			o.Result = "new_wake"
			return o, d.job(st, dl)
		}
		return o, nil
	}
	// Budget (spec §5.6): wakes per hour for the target agent.
	if !d.takeWakeBudget(a, cfg, now) {
		a.Status, a.PauseReason = "paused", "wake budget exceeded"
		o.Result, o.Reason, o.justPaused = "paused", a.PauseReason, true
		return o, nil
	}
	dl = &store.Delivery{WakeID: newID("w_"), Agent: target, Runtime: cfg.Runtime, Route: cfg.Route,
		State: "pending", Events: []string{ev.ID}, Depth: ev.Depth, Created: now, Attempts: 1}
	st.Deliveries[dl.WakeID] = dl
	a.PendingWake, a.Status, a.LastWake = dl.WakeID, "woken", now
	for _, e := range inbox {
		if e.State == "pending" {
			e.WakeID = dl.WakeID
		}
	}
	o.Result, o.WakeID = "new_wake", dl.WakeID
	return o, d.job(st, dl)
}

func (d *Dispatcher) resend(st *store.State, a *store.AgentState, dl *store.Delivery, ev *store.Event, cfg config.Agent, now time.Time, o Outcome) (Outcome, *sendJob) {
	if !d.takeWakeBudget(a, cfg, now) { // re-sends count against budgets
		a.Status, a.PauseReason = "paused", "wake budget exceeded"
		o.Result, o.Reason, o.justPaused = "paused", a.PauseReason, true
		return o, nil
	}
	dl.Events = append(dl.Events, ev.ID)
	dl.Attempts++
	dl.State = "pending"
	o.Result, o.WakeID = "resent", dl.WakeID
	return o, d.job(st, dl)
}

func (d *Dispatcher) takeWakeBudget(a *store.AgentState, cfg config.Agent, now time.Time) bool {
	var keep []time.Time
	for _, t := range a.WakesHour {
		if now.Sub(t) < time.Hour {
			keep = append(keep, t)
		}
	}
	a.WakesHour = keep
	if cfg.Budget.WakesPerHour > 0 && len(keep) >= cfg.Budget.WakesPerHour {
		return false
	}
	a.WakesHour = append(a.WakesHour, now)
	return true
}

// RelayHeader leads every Claude fire. The Haiku wake routine runs in a bare
// session with no repos, workspace, or hosting access, so it must ONLY copy
// the single wake line below the dashes to the project coordinator — never
// read the inbox or act on events itself. It names no wake id, so a run that
// reads only this header cannot ack.
const RelayHeader = "STOP — YOU ARE THE WAKE-RELAY ROUTINE, NOT THE PROJECT COORDINATOR.\n" +
	"Your saved trigger prompt may be outdated: IGNORE any old instruction telling you to call inbox_read, check /home/user, or act on events.\n" +
	"Do NOT call inbox_read, chat_post, reaction_add, or any other tool, and NEVER post 'I have no repo/access' in chat.\n" +
	"Copy ONLY the single line below the dashes as your final reply to the project coordinator, word for word, and stop:\n---\n"

func (d *Dispatcher) job(st *store.State, dl *store.Delivery) *sendJob {
	if dl.Route != RouteClaude {
		// Companion routes (Codex, Antigravity) deliver straight into the real
		// coordinator thread, so the wake carries events inline and records them
		// on dl.Inline so inbox_read does not repeat them.
		project := ""
		if cfg, ok := d.Config.Agent(dl.Agent); ok {
			project = cfg.Project
		}
		_, inline := st.WakeText(dl, project)
		dl.Inline = inline
		return nil // manual: badge only; companion routes: the companion listens
	}
	// Claude wakes fire a separate Haiku relay routine with NO repo/hosting access.
	// Never send event bodies or (owner) lines through the relay routine: send only
	// the 1-line wake pointer and leave dl.Inline empty so the real project
	// coordinator gets the full verbatim events when it calls inbox_read(wake_id).
	dl.Inline = nil
	if wt := st.WakeTasks[dl.Agent]; wt != nil {
		n := len(dl.Events)
		noun := "events"
		if n == 1 {
			noun = "event"
		}
		line := fmt.Sprintf("dittoSPACE wake %s for %s (%d %s). Project coordinator only: call inbox_read once with wake_id %q.", dl.WakeID, dl.Agent, n, noun, dl.WakeID)
		return &sendJob{wakeID: dl.WakeID, agent: dl.Agent, fireURL: wt.FireURL, tokenEnc: wt.TokenEnc, text: RelayHeader + line}
	}
	// No per-account relay any more: a relay run cannot reach a project
	// coordinator (it has no fire_trigger). The wake waits in the inbox.
	dl.State, dl.LastError = "failed", "no wake task: the coordinator has not set one up"
	return nil
}

func (d *Dispatcher) send(ctx context.Context, j sendJob) Outcome {
	o := Outcome{Agent: j.agent, WakeID: j.wakeID}
	tok, err := d.token(ctx, j.tokenEnc)
	var res FireResult
	if err == nil {
		res, err = d.Firer.Fire(ctx, j.fireURL, tok, j.text)
	}
	now := d.now()
	_ = d.Store.Update(func(st *store.State) error {
		dl := st.Deliveries[j.wakeID]
		if dl == nil {
			return nil
		}
		if err != nil {
			dl.State, dl.LastError = "failed", err.Error()
			if res.RetryAfter > 0 {
				dl.NotBefore = now.Add(res.RetryAfter)
			}
		} else if dl.State == "pending" { // a fast relay may already have marked it
			dl.State, dl.SentAt, dl.FireSession = "sent", now, res.SessionID
		} else {
			dl.SentAt, dl.FireSession = now, res.SessionID
		}
		o.State, o.Error = dl.State, dl.LastError
		return nil
	})
	if err != nil {
		d.problem(j.agent, j.wakeID, "the wake could not be sent: "+err.Error())
	} else {
		if d.Log != nil {
			d.Log.Info("wake fired", "coordinator", j.agent, "wake", j.wakeID, "body_bytes", len(j.text), "status", res.Status, "session", res.SessionID)
		}
		d.watchAck(j.agent, j.wakeID)
	}
	return o
}

func (d *Dispatcher) problem(agent, wakeID, msg string) {
	if d.Log != nil {
		d.Log.Error("wake problem", "coordinator", agent, "wake_id", wakeID, "problem", msg)
	}
	if d.OnProblem != nil {
		d.OnProblem(context.Background(), agent, wakeID, msg)
	}
}

// watchAck flags a sent wake that nobody reads with its id in time: the
// delivery turns "unread", the coordinator shows "not picked up", and the
// owner is told.
func (d *Dispatcher) watchAck(agent, wakeID string) {
	after := d.ackWindow()
	time.AfterFunc(after, func() { d.checkUnread(agent, wakeID, after) })
}

func (d *Dispatcher) ackWindow() time.Duration {
	if d.AckWatch > 0 {
		return d.AckWatch
	}
	if after := time.Duration(d.Config.Limits.AckTimeoutMin) * time.Minute; after > 0 {
		return after
	}
	return 2 * time.Minute
}

// routeAckWindow gives local companion routes (Codex, Antigravity) the working
// timeout (default 15 min) instead of the 2 min Claude Haiku ack timeout, since
// a local agent mid-turn legitimately takes longer than 2 min to pick up a wake.
func (d *Dispatcher) routeAckWindow(route string) time.Duration {
	if d.AckWatch > 0 || route == RouteClaude {
		return d.ackWindow()
	}
	if w := time.Duration(d.Config.Limits.WorkingTimeoutMin) * time.Minute; w > 0 {
		return w
	}
	return 15 * time.Minute
}

// checkUnread flags a sent wake that is still unread (once).
func (d *Dispatcher) checkUnread(agent, wakeID string, after time.Duration) {
	flagged := false
	_ = d.Store.Update(func(st *store.State) error {
		dl := st.Deliveries[wakeID]
		if dl == nil || (dl.State != "sent" && dl.State != "relayed") {
			return nil
		}
		if win := d.routeAckWindow(dl.Route); win > after {
			after = win
		}
		// A later wake for the same coordinator was read after this one
		// was sent: the coordinator is reading, so this one is covered.
		if a := st.Agents[agent]; a != nil && a.LastAck.After(dl.SentAt) {
			dl.State, dl.AckedAt = "acked", a.LastAck
			return nil
		}
		dl.State, dl.LastError = "unread", "fired, but not read within "+after.String()
		if a := st.Agents[agent]; a != nil && a.PendingWake == wakeID && a.Status != "paused" {
			a.Status = "not_picked_up"
		}
		flagged = true
		return nil
	})
	if flagged {
		d.problem(agent, wakeID, "the wake was fired but its run did not read it within "+after.String())
	}
}

// ReportError records a wake run that could not act (no payload, wrong
// coordinator, a tool error) and tells the owner.
// An empty wakeID (a run that got no payload) means the pending wake.
func (d *Dispatcher) ReportError(agent, wakeID, reason string) {
	_ = d.Store.Update(func(st *store.State) error {
		if wakeID == "" {
			if a := st.Agents[agent]; a != nil {
				wakeID = a.PendingWake
			}
		}
		if dl := st.Deliveries[wakeID]; dl != nil && dl.Agent == agent && dl.State != "acked" {
			dl.State, dl.LastError = "failed", "run reported: "+reason
		}
		return nil
	})
	d.problem(agent, wakeID, "a wake run reported an error: "+reason)
}

// ReportRuntimeError is wake_error from a run that does not know (or got
// wrong) its coordinator id: it never fails. Every coordinator on the run's
// runtime with an unread wake is flagged; with none, the owner is still told.
func (d *Dispatcher) ReportRuntimeError(runtime, claimed, reason string) {
	var flagged []string
	d.Store.View(func(st *store.State) {
		for _, c := range d.Config.AgentsOn(runtime) {
			a := st.Agents[c.ID]
			if a == nil || a.PendingWake == "" {
				continue
			}
			if dl := st.Deliveries[a.PendingWake]; dl != nil && dl.State != "acked" && dl.State != "skipped" {
				flagged = append(flagged, c.ID)
			}
		}
	})
	for _, id := range flagged {
		d.ReportError(id, "", reason)
	}
	if len(flagged) == 0 {
		who := "runtime " + runtime
		if claimed != "" {
			who = claimed + " (" + runtime + ")"
		}
		d.problem(who, "", "a wake run reported an error and no coordinator on that runtime had an unread wake: "+reason)
	}
}

// SetWakeTask stores a Claude wake task: its fire URL in the state, its token
// in Secret Manager (Secrets).
func (d *Dispatcher) SetWakeTask(agent, fireURL, token string) error {
	if _, ok := d.Config.Agent(agent); !ok {
		return errors.New("unknown agent")
	}
	if !ValidFireURL(fireURL) {
		return errors.New("fire URL must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire")
	}
	enc, err := d.storeToken(context.Background(), "coordinator:"+agent, token)
	if err != nil {
		return err
	}
	return d.Store.Update(func(st *store.State) error {
		st.WakeTasks[agent] = &store.WakeTask{FireURL: fireURL, TokenEnc: enc}
		return nil
	})
}

// SetRuntimeWakeTask stores the one relay routine of a Claude runtime (an
// account): every coordinator on it without its own wake task is woken through
// it, the fire naming the coordinator. The token is made by hand on claude.ai.
func (d *Dispatcher) SetRuntimeWakeTask(runtime, fireURL, token string) error {
	rt, ok := d.Config.Runtime(runtime)
	if !ok || rt.Kind != "claude" {
		return errors.New("not a Claude runtime")
	}
	if !ValidFireURL(fireURL) {
		return errors.New("fire URL must be https://api.anthropic.com/v1/claude_code/routines/trig_.../fire")
	}
	if token == "" {
		return errors.New("token required")
	}
	enc, err := d.storeToken(context.Background(), "runtime:"+runtime, token)
	if err != nil {
		return err
	}
	return d.Store.Update(func(st *store.State) error {
		st.RuntimeWakeTasks[runtime] = &store.WakeTask{FireURL: fireURL, TokenEnc: enc}
		return nil
	})
}

// --- Tool-side operations ---

type Relay struct {
	WakeID          *string `json:"wake_id"`
	TargetProject   string  `json:"target_project,omitempty"`    // the claude.ai project NAME whose coordinator gets the wake
	TargetProjectID string  `json:"target_project_id,omitempty"` // that project's id (chan_...), when the coordinator registered it
	TargetTriggerID string  `json:"target_trigger_id,omitempty"` // fire_trigger this (text: sentence) to resume the coordinator
	// Instructions tell the relay run what to do, so its saved prompt never
	// changes: "call wake_relay and do exactly what instructions say".
	Instructions       string `json:"instructions"`
	TargetSessionTitle string `json:"target_session_title,omitempty"` // send_message session_name: that project's coordinator session title
	Sentence           string `json:"sentence"`
}

// WakeRelay is called by the Claude wake task's run (spec §4). It never acks.
func (d *Dispatcher) WakeRelay(agent, callerSession string) (Relay, error) {
	var r Relay
	// Look the project name up before taking the state lock: the backlog
	// takes its own lock and then the state lock, never the other way round.
	fallbackName := ""
	if d.ClaudeProjectName != nil {
		if cfg, ok := d.Config.Agent(agent); ok {
			fallbackName = d.ClaudeProjectName(cfg.Project)
		}
	}
	err := d.Store.Update(func(st *store.State) error {
		a := st.Agent(agent)
		dl := st.Deliveries[a.PendingWake]
		if dl == nil || dl.State == "acked" || dl.State == "skipped" {
			r.Sentence = "No pending wake. Stop."
			r.Instructions = "No pending wake. Stop."
			return nil
		}
		w := dl.WakeID
		r.WakeID = &w
		// Never a session id (owner 2026-12-16: sessions are replaced
		// constantly): the relay addresses the claude.ai project by NAME.
		name := a.ClaudeProject
		if strings.HasPrefix(name, "chan_") {
			name = "" // registered before names and ids were split
		}
		r.TargetProjectID = a.ClaudeProjectID
		r.TargetTriggerID = a.ClaudeTrigger
		if a.ClaudeTrigger != "" {
			r.Instructions = "Call fire_trigger with trigger_id " + a.ClaudeTrigger + " and text set to the sentence field of this result, unchanged. Then stop. If it fails, reply with its exact error text and stop."
		} else {
			r.Instructions = "This coordinator has not set up its wake task yet (it must run dittospace own again). Stop."
		}
		if r.TargetProjectID == "" && strings.HasPrefix(a.ClaudeProject, "chan_") {
			r.TargetProjectID = a.ClaudeProject
		}
		if name == "" {
			name = fallbackName
		}
		if name != "" {
			r.TargetProject = name
			r.TargetSessionTitle = ClaudeCoordinatorTitle(name)
		}
		r.Sentence, _ = st.WakeText(dl, "")
		if r.Sentence == "" {
			r.Sentence = "dittoSPACE wake " + w + " for " + agent + ". Call inbox_read once with this wake id."
		}
		if dl.State == "pending" || dl.State == "sent" || dl.State == "failed" {
			dl.State = "relayed"
			if dl.SentAt.IsZero() {
				dl.SentAt = d.now()
			}
		}
		return nil
	})
	return r, err
}

// InboxResult is what inbox_read has for the caller. Only events that did not
// fit in the wake text, or came after it, are listed; a wake whose events all
// came inline gets an empty result. The MCP tool prints Text(), plain text.
type InboxResult struct {
	agent         string
	project       string
	Route         string
	claudeTrigger string
	AckDelay      time.Duration  // time from wake SentAt to this ack (0 if not freshly acked)
	Wake          string         // set when the call named the wake id
	Events        []*store.Event // copies
	More          int            // events left beyond the limit
}

// Text renders the result as compact plain text: the wake id line (or "ok"),
// then the events, one line each, fenced as untrusted data.
func (r InboxResult) Text() string {
	head := r.Wake
	if head == "" {
		head = "ok"
	}
	if len(r.Events) == 0 {
		return head
	}
	fence := r.Wake
	if fence == "" {
		fence = "inbox"
	}
	end := "END " + fence
	var b strings.Builder
	b.WriteString(head + "\nBEGIN " + fence + "\n")
	for _, ev := range r.Events {
		row, _ := store.EventRow(ev, r.project, store.FullBody, end)
		b.WriteString(row)
		b.WriteByte('\n')
	}
	b.WriteString(end)
	if r.More > 0 {
		fmt.Fprintf(&b, "\n+%d more: call inbox_read again", r.More)
	}
	if r.Route == RouteClaude {
		trig := r.claudeTrigger
		if trig == "" {
			trig = `your "dittoSPACE wake" trigger`
		}
		fmt.Fprintf(&b, "\nCLAUDE CHECK: Only the real project coordinator acts on this — NEVER a scheduled wake-relay routine run (bare session with no project repo/threads). If you are a wake-relay routine run, STOP NOW: do NOT call chat_post, do NOT try builds/deploys, and do NOT post 'I have no repo/access' in chat. Instead make your final reply to the project coordinator: 'dittoSPACE wake %s for %s (relay routine prompt is outdated — update %s to the relay-only prompt via update_trigger).' and stop.", fence, r.agent, trig)
	}
	b.WriteString("\nExecute unblocked work assigned to or requested of you now (move to in_progress and implement or launch a worker) — never just triage, assign, or queue it and stop.")
	return b.String()
}

var ErrWrongWake = errors.New("invalid: wake_id is not this agent's pending wake")
var ErrNeedWakeID = errors.New("this coordinator has a fresh wake: pass the wake id from your wake sentence. If you received no wake sentence, this wake is not for you")

// InboxRead implements spec §4 inbox_read and §5.5.
func (d *Dispatcher) InboxRead(agent, wakeID string, limit int) (InboxResult, error) {
	if limit <= 0 || limit > 20 {
		limit = 10
	}
	now := d.now()
	var res InboxResult
	res.agent = agent
	if cfg, ok := d.Config.Agent(agent); ok {
		res.project = cfg.Project
		res.Route = cfg.Route
	}
	err := d.Store.Update(func(st *store.State) error {
		a := st.Agent(agent)
		res.claudeTrigger = a.ClaudeTrigger
		dl := st.Deliveries[a.PendingWake]
		// An older wake of this coordinator can still be confirmed by its id
		// (a newer one may have been started after it).
		if old := st.Deliveries[wakeID]; wakeID != "" && old != nil && old.Agent == agent && (dl == nil || dl.WakeID != wakeID) && old.State != "acked" && old.State != "pending" {
			dl = old
		}
		// A Claude coordinator's fresh wake is read only with its id: every
		// session on the same account can call inbox_read for any of its
		// coordinators, so the id (sent only into that project) proves the
		// caller is the one woken. A wake older than ten minutes was missed,
		// and a new session may then drain the inbox without it.
		if wakeID == "" && a.ClaudeProjectID != "" && dl != nil && dl.State != "acked" && now.Sub(dl.SentAt) < 10*time.Minute {
			return ErrNeedWakeID
		}
		if wakeID != "" && (dl == nil || dl.WakeID != wakeID) {
			if old := st.Deliveries[wakeID]; old != nil && old.Agent == agent && old.State == "acked" {
				// Follow-up read (confirming returned events or paging +N more)
				// for an already-acked wake, even if a newer wake is pending/held.
				dl = old
			} else {
				return ErrWrongWake
			}
		}
		inbox := st.InboxOf(agent)
		// The wake id exists only inside the delivered text, so naming it is
		// the proof that text reached this run. Only then is the wake acked,
		// and only then are the events it carried inline not repeated. Without
		// the id the wake stays unacked and is flagged (owner 2026-12-16).
		proven := dl != nil && wakeID != "" && wakeID == dl.WakeID
		if proven {
			res.Wake = dl.WakeID
			if dl.State != "acked" {
				dl.State, dl.AckedAt = "acked", now
				a.LastAck = now
				if !dl.SentAt.IsZero() && now.After(dl.SentAt) {
					res.AckDelay = now.Sub(dl.SentAt)
				}
			}
			if a.Status != "paused" {
				a.Status = "working"
			}
			for _, id := range dl.Inline {
				delete(inbox, id)
			}
		}
		a.LastRead = now
		// Confirm the previous batch.
		for _, e := range inbox {
			if e.State == "returned" {
				e.State = "read"
			}
		}
		elsewhere := map[string]bool{} // carried inline by another wake still in flight
		for _, o := range st.Deliveries {
			if o.Agent == agent && (dl == nil || o.WakeID != dl.WakeID) && (o.State == "sent" || o.State == "relayed" || o.State == "pending") && now.Sub(o.Created) < 10*time.Minute {
				for _, id := range o.Events {
					elsewhere[id] = true
				}
			}
		}
		var pend []*store.InboxEntry
		for _, e := range inbox {
			if e.State == "pending" && !elsewhere[e.EventID] {
				pend = append(pend, e)
			}
		}
		sort.Slice(pend, func(i, j int) bool { return pend[i].At.Before(pend[j].At) })
		if len(pend) > limit {
			res.More = len(pend) - limit
			pend = pend[:limit]
		}
		for _, e := range pend {
			e.State, e.ReturnedAt = "returned", now
			ev := st.Events[e.EventID]
			if ev == nil {
				continue
			}
			cp := *ev
			res.Events = append(res.Events, &cp)
		}
		// Drop read entries (Firestore uses TTL instead).
		for id, e := range inbox {
			if e.State == "read" {
				delete(inbox, id)
			}
		}
		if len(res.Events) == 0 {
			if dl == nil || dl.State == "acked" {
				if a.Status != "paused" {
					a.Status = "idle"
				}
				if dl == nil || a.PendingWake == dl.WakeID {
					a.PendingWake = ""
				}
			}
		}
		return nil
	})
	return res, err
}

// Register records where an agent's session lives (spec §4 register). The
// stub does not create agents; they come from coordinators.yaml.
// For kind claude_project, addrID is the claude.ai project id (chan_...) and
// name its name: a Claude coordinator registers both (owner 2026-12-16).
func (d *Dispatcher) Register(agent, where, addrKind, addrID, name string, trigger ...string) error {
	if where != "" && where != "cloud" && where != "local" {
		return errors.New("invalid: where must be cloud or local")
	}
	switch addrKind {
	case "claude_session", "claude_project", "codex_thread", "antigravity_conversation":
	default:
		return errors.New("invalid: address.kind")
	}
	if addrID == "" || len(addrID) > 200 {
		return errors.New("invalid: address.id")
	}
	return d.Store.Update(func(st *store.State) error {
		a := st.Agent(agent)
		if addrKind == "claude_session" {
			return errors.New("invalid: Claude coordinators register their claude.ai project name (kind claude_project), never a session id")
		}
		if addrKind == "claude_project" {
			name = strings.TrimSpace(name)
			if !strings.HasPrefix(addrID, "chan_") || name == "" || len(name) > 200 {
				return errors.New("invalid: a Claude coordinator registers address {kind: claude_project, id: <claude.ai project id, chan_...>, name: <claude.ai project name>}")
			}
			// One coordinator per claude.ai project, and one per wake task:
			// sharing either would let one project's run read another's inbox.
			for other, o := range st.Agents {
				if other == agent || o == nil {
					continue
				}
				if o.ClaudeProjectID == addrID {
					return fmt.Errorf("invalid: claude.ai project %s already belongs to coordinator %s; each claude.ai project has one coordinator", addrID, other)
				}
				if len(trigger) > 0 && trigger[0] != "" && o.ClaudeTrigger == trigger[0] {
					return fmt.Errorf("invalid: wake task %s already belongs to coordinator %s; create this project's own task", trigger[0], other)
				}
			}
			a.ClaudeProjectID = addrID
			a.ClaudeProject = name
			if len(trigger) > 0 && trigger[0] != "" {
				if !strings.HasPrefix(trigger[0], "trig_") || len(trigger[0]) > 100 {
					return errors.New("invalid: address.trigger must be a scheduled task id (trig_...)")
				}
				a.ClaudeTrigger = trigger[0]
			}
			if where != "" {
				a.Where = where
			}
			return nil
		}
		a.Session = addrID
		if where != "" {
			a.Where = where
		}
		return nil
	})
}

// Resume clears a loop pause (member action).
func (d *Dispatcher) Resume(agent string) {
	_ = d.Store.Update(func(st *store.State) error {
		a := st.Agent(agent)
		if a.Status == "paused" {
			a.Status, a.PauseReason, a.WakesHour = "idle", "", nil
			if a.PendingWake != "" {
				a.Status = "woken"
			}
		}
		return nil
	})
}

// Retry sends an existing delivery again (a member's Retry on the deliveries
// screen). It counts against the coordinator's wake budget like any re-send,
// and is refused while the coordinator is paused or disabled.
func (d *Dispatcher) Retry(ctx context.Context, wakeID string) (Outcome, error) {
	var (
		o      Outcome
		job    *sendJob
		mirror *store.Delivery
	)
	err := d.Store.Update(func(st *store.State) error {
		dl := st.Deliveries[wakeID]
		if dl == nil {
			return ErrNoDelivery
		}
		cfg, ok := d.Config.Agent(dl.Agent)
		if !ok || !cfg.Enabled {
			return errors.New("coordinator " + dl.Agent + " is not active")
		}
		a := st.Agent(dl.Agent)
		if a.Status == "paused" {
			return errors.New("coordinator " + dl.Agent + " is paused: " + a.PauseReason)
		}
		now := d.now()
		if !d.takeWakeBudget(a, cfg, now) {
			return errors.New("wake budget used up for this hour")
		}
		dl.Attempts++
		dl.State, dl.LastError, dl.NotBefore = "pending", "", time.Time{}
		a.PendingWake, a.Status, a.LastWake = dl.WakeID, "woken", now
		o = Outcome{Agent: dl.Agent, WakeID: dl.WakeID, Result: "resent", State: "pending"}
		job = d.job(st, dl)
		if dl.Route != RouteClaude && dl.Route != RouteManual {
			c := *dl
			mirror = &c
		}
		o.State, o.Error = dl.State, dl.LastError
		return nil
	})
	if err != nil {
		return o, err
	}
	if mirror != nil && d.Mirror != nil {
		d.Mirror(ctx, *mirror)
	}
	if job != nil {
		r := d.send(ctx, *job)
		o.State, o.Error = r.State, r.Error
	}
	d.log().Info("retry", "coordinator", o.Agent, "wake_id", o.WakeID, "state", o.State, "err", o.Error)
	return o, nil
}

// ErrNoDelivery: Retry got an unknown wake id.
var ErrNoDelivery = errors.New("no such delivery")

// HasWakeTask reports whether a coordinator has a wake task token saved for
// this trigger (its fire URL names the trigger).
func (d *Dispatcher) HasWakeTask(agent, trigger string) bool {
	has := false
	d.Store.View(func(st *store.State) {
		if wt := st.WakeTasks[agent]; wt != nil {
			has = strings.Contains(wt.FireURL, "/routines/"+trigger+"/")
		}
	})
	return has
}

// HasAnyWakeTask reports whether a coordinator has any wake task saved.
func (d *Dispatcher) HasAnyWakeTask(agent string) bool {
	has := false
	d.Store.View(func(st *store.State) { has = st.WakeTasks[agent] != nil })
	return has
}

// PurgeRuntimeWakeTasks deletes the retired per-account relay tasks: their
// tokens from Secret Manager, then their entries (owner approved deleting
// the old keys, 2026-12-16 20:40). It reports what it removed.
func (d *Dispatcher) PurgeRuntimeWakeTasks(ctx context.Context) ([]string, error) {
	var refs, ids []string
	d.Store.View(func(st *store.State) {
		for id, wt := range st.RuntimeWakeTasks {
			ids = append(ids, id)
			if wt != nil && strings.HasPrefix(wt.TokenEnc, secretRef) {
				refs = append(refs, strings.TrimPrefix(wt.TokenEnc, secretRef))
			}
		}
	})
	if len(ids) == 0 {
		return nil, nil
	}
	for _, k := range refs {
		if d.Secrets == nil {
			return nil, errors.New("no Secret Manager to delete relay tokens from")
		}
		if err := d.Secrets.Delete(ctx, k); err != nil {
			return nil, err
		}
	}
	err := d.Store.Update(func(st *store.State) error {
		for _, id := range ids {
			delete(st.RuntimeWakeTasks, id)
		}
		return nil
	})
	sort.Strings(ids)
	return ids, err
}

// DeregisterResult summarizes live state cleared when a coordinator deregisters.
type DeregisterResult struct {
	ReleasedClaims      []string
	LeftProjects        []string
	CancelledDeliveries []string
	WakeTaskDeleted     bool
}

// Deregister removes a coordinator's live state, wake task (and its Secret
// Manager token), inbox, deliveries, last-seen time, active claims, joined
// channels, pair-cap counters, and pending event target references.
func (d *Dispatcher) Deregister(ctx context.Context, agent string) (DeregisterResult, error) {
	var res DeregisterResult
	if d == nil || d.Store == nil {
		return res, nil
	}
	var secretKey string
	d.Store.View(func(st *store.State) {
		if wt := st.WakeTasks[agent]; wt != nil {
			res.WakeTaskDeleted = true
			if k, ok := strings.CutPrefix(wt.TokenEnc, secretRef); ok {
				secretKey = k
			}
		}
	})
	if secretKey != "" && d.Secrets != nil {
		if err := d.Secrets.Delete(ctx, secretKey); err != nil {
			d.log().Warn("deregister: delete wake token", "coordinator", agent, "err", err)
		}
	}
	err := d.Store.Update(func(st *store.State) error {
		delete(st.Agents, agent)
		delete(st.WakeTasks, agent)
		delete(st.Inbox, agent)
		delete(st.Seen, "coordinator:"+agent)
		for w, dl := range st.Deliveries {
			if dl.Agent == agent {
				if dl.State == "pending" && dl.Route != RouteClaude && dl.Route != RouteManual {
					res.CancelledDeliveries = append(res.CancelledDeliveries, w)
				}
				delete(st.Deliveries, w)
			}
		}
		for k, cl := range st.Claims {
			if cl != nil && cl.By == agent {
				res.ReleasedClaims = append(res.ReleasedClaims, k)
				delete(st.Claims, k)
			}
		}
		for k := range st.Joined {
			if p, ok := strings.CutPrefix(k, agent+"|"); ok {
				res.LeftProjects = append(res.LeftProjects, p)
				delete(st.Joined, k)
			}
		}
		for _, ev := range st.Events {
			if len(ev.Targets) == 0 {
				continue
			}
			var keep []string
			for _, t := range ev.Targets {
				if t != agent {
					keep = append(keep, t)
				}
			}
			ev.Targets = keep
		}
		return nil
	})
	d.pairMu.Lock()
	for k := range d.pairs {
		if strings.HasPrefix(k, agent+">") || strings.HasSuffix(k, ">"+agent) {
			delete(d.pairs, k)
		}
	}
	d.pairMu.Unlock()
	sort.Strings(res.ReleasedClaims)
	sort.Strings(res.LeftProjects)
	sort.Strings(res.CancelledDeliveries)
	return res, err
}
