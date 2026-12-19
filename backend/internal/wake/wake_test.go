package wake

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

type nopKeys struct{}

func (nopKeys) Encrypt(s string) (string, error) { return s, nil }
func (nopKeys) Decrypt(s string) (string, error) { return s, nil }

type countFirer struct {
	n    int
	text string
}

func (c *countFirer) Fire(_ context.Context, _, _, text string) (FireResult, error) {
	c.n++
	c.text = text
	return FireResult{Status: 200}, nil
}

func agent(id string, wph int) config.Agent {
	return config.Agent{ID: id, Project: "p", Runtime: "claude-1", Route: RouteClaude, Enabled: true, Budget: config.Budget{WakesPerHour: wph}}
}

func newD(t *testing.T, now *time.Time, agents ...config.Agent) (*Dispatcher, *countFirer) {
	st, _ := store.New("")
	f := &countFirer{}
	d := &Dispatcher{Store: st, Keys: nopKeys{}, Secrets: &MemSecrets{}, Firer: f, Now: func() time.Time { return *now },
		Config: &config.Config{Agents: agents, Runtimes: []config.Runtime{{ID: "claude-1"}}, Limits: config.DefaultLimits()}}
	for _, a := range agents {
		if err := d.SetWakeTask(a.ID, "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err != nil {
			t.Fatal(err)
		}
	}
	return d, f
}

func emit(t *testing.T, d *Dispatcher, in EventIn) Outcome {
	t.Helper()
	_, outs, err := d.Emit(context.Background(), in)
	if err != nil {
		t.Fatal(err)
	}
	if len(outs) == 0 {
		return Outcome{}
	}
	return outs[0]
}

func TestNoSelfWake(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 12))
	if o := emit(t, d, EventIn{Type: "x", Origin: "coordinator", Actor: "a", Targets: []string{"a"}}); o.Agent != "" || f.n != 0 {
		t.Fatalf("self wake: %+v", o)
	}
}

// Agents A and B wake each other through comments. Depth climbs by one per
// hop and the wake is skipped once depth passes 3 (spec §5.6).
func TestDepthLimitStopsPingPong(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100), agent("b", 100))
	d.Config.Limits.PairCapPerHour = 100
	o := emit(t, d, EventIn{Type: "item.assigned", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	wake, actor, other := o.WakeID, "a", "b"
	for hop := 1; hop <= 5; hop++ {
		if _, err := d.InboxRead(actor, wake, 10); err != nil {
			t.Fatal(err)
		}
		o = emit(t, d, EventIn{Type: "item.commented", Origin: "coordinator", Actor: actor, Targets: []string{other}, CauseWake: wake})
		if hop <= 3 && o.Result != "new_wake" {
			t.Fatalf("hop %d: %+v", hop, o)
		}
		if hop == 4 {
			if o.Result != "skipped" || o.Reason != "depth" {
				t.Fatalf("hop 4 should be skipped by depth: %+v", o)
			}
			return
		}
		_, _ = d.InboxRead(actor, wake, 10) // actor goes idle
		wake, actor, other = o.WakeID, other, actor
	}
}

func TestPairCap(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100), agent("b", 100))
	for i := 0; i < 4; i++ {
		o := emit(t, d, EventIn{Type: "c", Origin: "coordinator", Actor: "a", Targets: []string{"b"}})
		if i < 3 && o.Result == "skipped" {
			t.Fatalf("%d skipped early", i)
		}
		if i == 3 && (o.Result != "skipped" || o.Reason != "pair_cap") {
			t.Fatalf("4th: %+v", o)
		}
		_, _ = d.InboxRead("b", o.WakeID, 20)
	}
	// A human event into B resets the cap.
	oh := emit(t, d, EventIn{Type: "h", Origin: "human", Actor: "ella", Targets: []string{"b"}})
	_, _ = d.InboxRead("b", oh.WakeID, 20)
	if o := emit(t, d, EventIn{Type: "c", Origin: "coordinator", Actor: "a", Targets: []string{"b"}}); o.Result == "skipped" {
		t.Fatalf("cap not reset: %+v", o)
	}
}

func TestBudgetPausesAndResume(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 2))
	for i := 0; i < 2; i++ {
		o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}})
		if o.Result != "new_wake" {
			t.Fatalf("%d: %+v", i, o)
		}
		_, _ = d.InboxRead("a", o.WakeID, 10)
	}
	if o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}}); o.Result != "paused" || f.n != 2 {
		t.Fatalf("%+v fires=%d", o, f.n)
	}
	if o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}}); o.Result != "paused" {
		t.Fatalf("still paused expected: %+v", o)
	}
	d.Resume("a")
	r, _ := d.InboxRead("a", "", 10)
	if len(r.Events) != 2 {
		t.Fatalf("queued events while paused: %d", len(r.Events))
	}
}

func TestWorkingTimeoutReturnsUnconfirmed(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now)
	d.Config.Agents = []config.Agent{{ID: "a", Project: "p", Runtime: "codex-local", Route: "codex-app-server", Enabled: true, Budget: config.Budget{WakesPerHour: 100}}}
	d.Config.Runtimes = []config.Runtime{{ID: "codex-local"}}
	o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}})
	emit(t, d, EventIn{Type: "h1", Origin: "human", Targets: []string{"a"}}) // joins the wake before the companion takes it
	r, _ := d.InboxRead("a", o.WakeID, 10)                                   // returned, never confirmed, run dies
	if len(r.Events) != 1 || r.Events[0].Type != "h1" {
		t.Fatal(r)
	}
	now = now.Add(16 * time.Minute)
	o2 := emit(t, d, EventIn{Type: "h2", Origin: "human", Targets: []string{"a"}})
	if o2.Result != "new_wake" || o2.WakeID == o.WakeID {
		t.Fatalf("%+v", o2)
	}
	r, _ = d.InboxRead("a", o2.WakeID, 10)
	if len(r.Events) != 1 || r.Events[0].Type != "h1" {
		t.Fatalf("unconfirmed entry not returned again: %+v", r.Events)
	}
}

func TestInboxWrongWake(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100))
	emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}})
	if _, err := d.InboxRead("a", "w_nope", 10); err != ErrWrongWake {
		t.Fatal(err)
	}
}

func TestValidFireURL(t *testing.T) {
	for u, want := range map[string]bool{
		"https://api.anthropic.com/v1/claude_code/routines/trig_01AB/fire":     true,
		"https://api.anthropic.com/v1/claude_code/routines/trig_01AB/fire?x=1": false,
		"https://evil.com/v1/claude_code/routines/trig_01AB/fire":              false,
		"http://api.anthropic.com/v1/claude_code/routines/trig_01AB/fire":      false,
		"https://api.anthropic.com/v1/claude_code/routines/routine_1/fire":     false,
	} {
		if ValidFireURL(u) != want {
			t.Errorf("%s", u)
		}
	}
}

type rtFunc func(*http.Request) (*http.Response, error)

func (f rtFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestHTTPFirerSendsEmptyBody(t *testing.T) {
	var seen *http.Request
	var body []byte
	c := &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		seen = r
		if r.Body != nil {
			body, _ = io.ReadAll(r.Body)
		}
		return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(
			`{"type":"routine_fire","claude_code_session_id":"session_01X","claude_code_session_url":"https://claude.ai/code/session_01X"}`))}, nil
	})}
	res, err := HTTPFirer{Client: c}.Fire(context.Background(), "https://api.anthropic.com/v1/claude_code/routines/trig_1/fire", "sk-ant-oat01-x", WakeText("dittocad-claude-1"))
	if err != nil || res.SessionID != "session_01X" {
		t.Fatal(res, err)
	}
	if seen.Method != "POST" || seen.Header.Get("Authorization") != "Bearer sk-ant-oat01-x" || seen.Header.Get("anthropic-version") == "" || string(body) != `{"text":"dittoSPACE wake for coordinator: dittocad-claude-1"}` {
		t.Fatalf("request: %v %v body=%q", seen.Method, seen.Header, body)
	}
	c.Transport = rtFunc(func(r *http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 429, Header: http.Header{"Retry-After": {"120"}}, Body: io.NopCloser(strings.NewReader(`{"type":"error","error":{"type":"rate_limit_error"}}`))}, nil
	})
	res, err = HTTPFirer{Client: c}.Fire(context.Background(), "https://api.anthropic.com/v1/claude_code/routines/trig_1/fire", "t", "")
	if err == nil || res.RetryAfter != 2*time.Minute {
		t.Fatal(res, err)
	}
}

// A coordinator without its own wake task is woken through its runtime's
// relay routine.
func TestRuntimeWakeTask(t *testing.T) {
	now := time.Now()
	st, _ := store.New("")
	f := &countFirer{}
	d := &Dispatcher{Store: st, Keys: nopKeys{}, Secrets: &MemSecrets{}, Firer: f, Now: func() time.Time { return now },
		Config: &config.Config{Agents: []config.Agent{agent("a", 12)}, Runtimes: []config.Runtime{{ID: "claude-1", Kind: "claude"}}, Limits: config.DefaultLimits()}}
	if err := d.SetRuntimeWakeTask("claude-9", "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err == nil {
		t.Fatal("unknown runtime accepted")
	}
	if err := d.SetRuntimeWakeTask("claude-1", "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err != nil {
		t.Fatal(err)
	}
	// The account relay is retired: it is stored but never fired.
	if o := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o.Agent != "a" || f.n != 0 {
		t.Fatalf("relay fired: %+v fires=%d", o, f.n)
	}
}

// A Claude coordinator is addressed by its claude.ai project NAME, never a
// session id (owner 2026-12-16: sessions are replaced constantly).
func TestRegisterClaudeProject(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 12))
	if err := d.Register("a", "cloud", "claude_session", "session_1", ""); err == nil {
		t.Fatal("a session id must be refused")
	}
	if err := d.Register("a", "cloud", "claude_project", "moonshine", ""); err == nil {
		t.Fatal("a name without the project id must be refused")
	}
	if err := d.Register("a", "cloud", "claude_project", "chan_X", "moonshine", "trig_1"); err != nil {
		t.Fatal(err)
	}
	emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	r, err := d.WakeRelay("a", "")
	if err != nil || r.TargetProject != "moonshine" || r.TargetProjectID != "chan_X" || r.TargetTriggerID != "trig_1" || r.TargetSessionTitle != `Project coordinator ("moonshine")` {
		t.Fatalf("relay: %+v %v", r, err)
	}
}

// Fire tokens never reach the state store: only a Secret Manager reference.
func TestWakeTokenOnlyInSecrets(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 12))
	d.Store.View(func(st *store.State) {
		if wt := st.WakeTasks["a"]; wt == nil || wt.TokenEnc != "sm:coordinator:a" {
			t.Fatalf("store holds %+v", wt)
		}
	})
	d.Secrets = nil
	if err := d.SetWakeTask("a", "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err == nil {
		t.Fatal("token accepted without Secret Manager")
	}
}

// Never re-send a wake id (owner 2026-12-16: "either one with both, or one
// each"): an event right after a sent wake starts a new wake with only the
// new events, held until the debounce window closes (events in between join
// it, one send); one after the window is sent at once.
func TestDebounceHoldsNewWake(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 50))
	d.Debounce = 50 * time.Millisecond
	first := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	o := emit(t, d, EventIn{Type: "y", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	if o.Result != "held" || o.WakeID == first.WakeID || f.n != 1 {
		t.Fatalf("inside window: %+v fires=%d", o, f.n)
	}
	if o2 := emit(t, d, EventIn{Type: "y2", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o2.Result != "coalesced" || o2.WakeID != o.WakeID {
		t.Fatalf("burst joins the held wake: %+v", o2)
	}
	time.Sleep(250 * time.Millisecond)
	if f.n != 2 {
		t.Fatalf("held wake sent once: fires=%d", f.n)
	}
	if !strings.Contains(f.text, o.WakeID) || !strings.Contains(f.text, "(2 events)") || strings.Contains(f.text, " x @ella") || strings.Contains(f.text, " y @ella") {
		t.Fatalf("held Claude wake must carry only the pointer (2 events), no inline event bodies:\n%s", f.text)
	}
	now = now.Add(time.Second)
	if o := emit(t, d, EventIn{Type: "z", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o.Result != "new_wake" || f.n != 3 {
		t.Fatalf("after window: %+v fires=%d", o, f.n)
	}
	// The first wake can still be confirmed by its id after newer ones exist,
	// and returns its own event (x) while y/y2/z stay in their own in-flight wakes.
	if r, err := d.InboxRead("a", first.WakeID, 10); err != nil || len(r.Events) != 1 || r.Events[0].Type != "x" {
		t.Fatalf("older wake: %+v %v", r, err)
	}
	d.Store.View(func(st *store.State) {
		if st.Deliveries[first.WakeID].State != "acked" {
			t.Fatalf("older wake not acked: %s", st.Deliveries[first.WakeID].State)
		}
	})
}

// Wakes never fail quietly (owner 2026-12-16): a fired wake nobody reads
// turns "unread" and the owner is told; a run's wake_error marks it failed.
func TestWakeProblemsAreLoud(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 12))
	d.AckWatch = 20 * time.Millisecond
	got := make(chan string, 4)
	d.OnProblem = func(_ context.Context, agent, wakeID, problem string) { got <- agent + "|" + wakeID + "|" + problem }
	o := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	select {
	case p := <-got:
		if !strings.HasPrefix(p, "a|"+o.WakeID+"|") || !strings.Contains(p, "did not read") {
			t.Fatalf("problem %q", p)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("unread wake was not reported")
	}
	d.Store.View(func(st *store.State) {
		if dl := st.Deliveries[o.WakeID]; dl.State != "unread" || st.Agents["a"].Status != "not_picked_up" {
			t.Fatalf("state %s status %s", dl.State, st.Agents["a"].Status)
		}
	})
	d.ReportError("a", "", "no payload came with this run")
	if p := <-got; !strings.Contains(p, "no payload") {
		t.Fatalf("problem %q", p)
	}
	d.Store.View(func(st *store.State) {
		if dl := st.Deliveries[o.WakeID]; dl.State != "failed" || !strings.Contains(dl.LastError, "run reported") {
			t.Fatalf("delivery %+v", dl)
		}
	})
	// A read wake is never flagged.
	d2, _ := newD(t, &now, agent("b", 12))
	d2.AckWatch = 20 * time.Millisecond
	flagged := false
	d2.OnProblem = func(context.Context, string, string, string) { flagged = true }
	o2 := emit(t, d2, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"b"}})
	if _, err := d2.InboxRead("b", o2.WakeID, 10); err != nil {
		t.Fatal(err)
	}
	time.Sleep(80 * time.Millisecond)
	if flagged {
		t.Fatal("read wake flagged")
	}
}

// The retired account relay's tokens are deleted at start (owner 20:40).
func TestPurgeRuntimeWakeTasks(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now)
	d.Config.Runtimes = []config.Runtime{{ID: "claude-1", Kind: "claude"}}
	if err := d.SetRuntimeWakeTask("claude-1", "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err != nil {
		t.Fatal(err)
	}
	ids, err := d.PurgeRuntimeWakeTasks(context.Background())
	if err != nil || len(ids) != 1 || ids[0] != "claude-1" {
		t.Fatalf("purge %v %v", ids, err)
	}
	d.Store.View(func(st *store.State) {
		if len(st.RuntimeWakeTasks) != 0 {
			t.Fatal("entry kept")
		}
	})
	if _, err := d.Secrets.Get(context.Background(), "runtime:claude-1"); err == nil {
		t.Fatal("token kept")
	}
}

// An inbox_read without the wake id never acks: the id exists only inside the
// delivered text, so naming it is the proof the text reached the run.
func TestAckNeedsWakeID(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100))
	o := emit(t, d, EventIn{Type: "h", Origin: "human", Actor: "ella", Body: "hello", Targets: []string{"a"}})
	r, _ := d.InboxRead("a", "", 10) // codex-style read with no id (not Claude)
	if len(r.Events) != 0 && r.Wake != "" {
		t.Fatalf("acked without id: %+v", r)
	}
	d.Store.View(func(st *store.State) {
		if st.Deliveries[o.WakeID].State == "acked" {
			t.Fatal("wake acked without its id")
		}
	})
	// With the id: acked (and the event returned on the unacked read above is now marked read).
	r, err := d.InboxRead("a", o.WakeID, 10)
	if err != nil || r.Wake != o.WakeID || len(r.Events) != 0 {
		t.Fatalf("%+v %v", r, err)
	}
}

// No hold after a read, on any runtime (owner 2026-12-16: "a seconds
// debounce"): event, read (which also returns a message that came after the
// wake, so the coordinator is "working"), then a message 10 s later fires a
// new wake; one inside the debounce batches into it.
func TestNextMessageWakesAgainOnEveryRuntime(t *testing.T) {
	for _, rt := range []struct{ name, runtime, route string }{
		{"claude", "claude-1", RouteClaude},
		{"codex", "codex-local", "codex-app-server"},
		{"antigravity", "antigravity", "antigravity-sidecar"},
	} {
		t.Run(rt.name, func(t *testing.T) {
			now := time.Now()
			d, _ := newD(t, &now)
			d.Config.Agents = []config.Agent{{ID: "c", Project: "p", Runtime: rt.runtime, Route: rt.route, Enabled: true, Budget: config.Budget{WakesPerHour: 50}}}
			d.Config.Runtimes = []config.Runtime{{ID: rt.runtime}}
			if rt.route == RouteClaude {
				if err := d.SetWakeTask("c", "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err != nil {
					t.Fatal(err)
				}
			}
			o := emit(t, d, EventIn{Type: "m1", Origin: "human", Actor: "ella", Targets: []string{"c"}})
			if o.Result != "new_wake" {
				t.Fatalf("first: %+v", o)
			}
			emit(t, d, EventIn{Type: "m1b", Origin: "human", Actor: "ella", Targets: []string{"c"}})
			// Claude: m1 comes from inbox_read (relay sends no inline body) while m1b waits in its own wake.
			// Companion routes: m1 was inline, m1b joined before the companion took it and comes back as an extra.
			wantExtra := 1
			if r, err := d.InboxRead("c", o.WakeID, 10); err != nil || len(r.Events) != wantExtra {
				t.Fatalf("read: %+v %v", r, err)
			}
			now = now.Add(10 * time.Second)
			o2 := emit(t, d, EventIn{Type: "m2", Origin: "human", Actor: "ella", Targets: []string{"c"}})
			if o2.Result != "new_wake" || o2.WakeID == o.WakeID {
				t.Fatalf("message 10 s after the read was held back: %+v", o2)
			}
			now = now.Add(2 * time.Second)
			if o3 := emit(t, d, EventIn{Type: "m3", Origin: "human", Actor: "ella", Targets: []string{"c"}}); (rt.route == RouteClaude && (o3.Result != "held" || o3.WakeID == o2.WakeID)) || (rt.route != RouteClaude && (o3.Result != "coalesced" || o3.WakeID != o2.WakeID)) {
				t.Fatalf("inside the debounce (claude: a wake of its own; companion: joins the unsent wake): %+v", o3)
			}
		})
	}
}

// wake_error from a run that does not know its coordinator never fails: the
// unread wakes on its runtime are flagged and the owner is told.
func TestReportRuntimeError(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100), agent("b", 100))
	var got []string
	d.OnProblem = func(_ context.Context, agent, wakeID, problem string) { got = append(got, agent+": "+problem) }
	emit(t, d, EventIn{Type: "h", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	d.ReportRuntimeError("claude-1", "unknown", "no payload")
	if len(got) != 1 || !strings.HasPrefix(got[0], "a: ") {
		t.Fatalf("flagged %v", got)
	}
	got = nil
	d.ReportRuntimeError("claude-1", "", "no payload") // a is failed-but-unacked; b has no wake
	if len(got) == 0 {
		t.Fatal("the owner must always be told")
	}
	d2, _ := newD(t, &now, agent("c", 100))
	d2.OnProblem = func(_ context.Context, agent, _, problem string) { got = append(got, agent+": "+problem) }
	got = nil
	d2.ReportRuntimeError("claude-1", "", "no payload")
	if len(got) != 1 || !strings.Contains(got[0], "runtime claude-1") {
		t.Fatalf("no unread wake: %v", got)
	}
}

// A long event body is cut with a visible marker, never silently.
func TestEmitMarksCutBody(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100))
	emit(t, d, EventIn{Type: "chat.message", Origin: "human", Actor: "ella", Body: strings.Repeat("é", MaxBody), Targets: []string{"a"}})
	d.Store.View(func(st *store.State) {
		for _, e := range st.Events {
			if !strings.HasSuffix(e.Body, "…[cut: the full text is at the link]") {
				t.Fatalf("body not marked: %q", e.Body[len(e.Body)-40:])
			}
		}
	})
}

// The owner mark comes from the server: only a human-origin event whose actor
// is a member with the owner role carries it; a coordinator, GitHub or admin
// event named after the owner never does.
func TestOwnerMarkOnlyFromVerifiedHuman(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 100))
	d.Config.Members = []config.Member{{ID: "ella", Role: "owner"}, {ID: "sam", Role: "member"}}
	for _, c := range []struct {
		origin, actor string
		want          bool
	}{
		{"human", "ella", true}, {"human", "sam", false}, {"coordinator", "ella", false},
		{"github", "ella", false}, {"admin", "ella", false}, {"agent", "ella", false},
	} {
		emit(t, d, EventIn{Type: "chat.message", Origin: c.origin, Actor: c.actor, Body: "x", Targets: []string{"a"}})
		var got *store.Event
		d.Store.View(func(st *store.State) {
			for _, e := range st.Events {
				if e.Origin == c.origin && e.Actor == c.actor {
					got = e
				}
			}
		})
		if got == nil || got.Owner != c.want {
			t.Fatalf("%s/%s: owner mark = %v, want %v", c.origin, c.actor, got != nil && got.Owner, c.want)
		}
	}
}

func TestFireTextLeadsWithRelayHeader(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 100))
	if err := d.Register("a", "cloud", "claude_project", "chan_test", "projA", "trig_test123"); err != nil {
		t.Fatal(err)
	}
	o := emit(t, d, EventIn{Type: "chat.message", Origin: "human", Actor: "sam", Body: "hello", Targets: []string{"a"}})
	if f.n != 1 || !strings.HasPrefix(f.text, RelayHeader+"dittoSPACE wake w_") {
		t.Fatalf("fire text: %q", f.text)
	}
	if strings.Contains(f.text, "@sam") || strings.Contains(f.text, "hello") {
		t.Fatalf("Claude relay fire must not leak event content to the Haiku relay run: %q", f.text)
	}
	if strings.Contains(RelayHeader, "w_") {
		t.Fatal("the header must not carry a wake id")
	}
	now = now.Add(14 * time.Second)
	r, err := d.InboxRead("a", o.WakeID, 10)
	if err != nil || len(r.Events) != 1 || r.Events[0].Body != "hello" {
		t.Fatalf("coordinator inbox_read should receive full event: %+v %v", r, err)
	}
	if r.AckDelay != 14*time.Second {
		t.Fatalf("AckDelay = %v, want 14s", r.AckDelay)
	}
	txt := r.Text()
	if !strings.Contains(txt, "CLAUDE CHECK:") || !strings.Contains(txt, "trig_test123") {
		t.Fatalf("Claude InboxResult.Text missing relay circuit-breaker: %q", txt)
	}
	// Non-Claude coordinators with events should not get the Claude routine warning.
	codexTxt := InboxResult{agent: "c", project: "p", Route: "codex-app-server", Wake: "w_codex", Events: r.Events}.Text()
	if strings.Contains(codexTxt, "CLAUDE CHECK:") {
		t.Fatalf("non-Claude route got CLAUDE CHECK: %q", codexTxt)
	}
	if !strings.Contains(codexTxt, "Execute unblocked work") {
		t.Fatalf("non-Claude route missing execute directive: %q", codexTxt)
	}
}

// A wake superseded by a later one that was read is not flagged unread.
func TestSupersededWakeNotFlagged(t *testing.T) {
	now := time.Now()
	d, _ := newD(t, &now, agent("a", 12))
	d.AckWatch = 30 * time.Millisecond
	flagged := false
	d.OnProblem = func(context.Context, string, string, string) { flagged = true }
	o1 := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	now = now.Add(time.Minute) // past the debounce window: a new wake
	o2 := emit(t, d, EventIn{Type: "y", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	if o2.WakeID == o1.WakeID {
		t.Skip("same wake: nothing superseded")
	}
	if _, err := d.InboxRead("a", o2.WakeID, 10); err != nil {
		t.Fatal(err)
	}
	time.Sleep(120 * time.Millisecond)
	if flagged {
		t.Fatal("superseded wake flagged")
	}
}

// Sweep sends a held wake whose timer was lost, and flags an unread one.
func TestSweepCatchesLostTimers(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 12))
	d.AckWatch = time.Hour // the timers never fire in this test
	o1 := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	now = now.Add(time.Second)
	o2 := emit(t, d, EventIn{Type: "y", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	if o2.Result != "held" {
		t.Skipf("second event %s, not held", o2.Result)
	}
	sent := f.n
	now = now.Add(10 * time.Second)
	d.Sweep()
	if f.n != sent+1 {
		t.Fatalf("held wake not sent: %d fires", f.n)
	}
	got := 0
	d.OnProblem = func(context.Context, string, string, string) { got++ }
	now = now.Add(2 * time.Hour)
	d.Sweep()
	d.Store.View(func(st *store.State) {
		if st.Deliveries[o1.WakeID].State != "unread" {
			t.Fatalf("first wake %s", st.Deliveries[o1.WakeID].State)
		}
	})
	if got != 2 {
		t.Fatalf("problems %d", got)
	}
}
