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

type countFirer struct{ n int }

func (c *countFirer) Fire(context.Context, string, string, string) (FireResult, error) {
	c.n++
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
		_, _ = d.InboxRead("b", "", 20)
		_, _ = d.InboxRead("b", "", 20)
	}
	// A human event into B resets the cap.
	emit(t, d, EventIn{Type: "h", Origin: "human", Actor: "ella", Targets: []string{"b"}})
	_, _ = d.InboxRead("b", "", 20)
	_, _ = d.InboxRead("b", "", 20)
	if o := emit(t, d, EventIn{Type: "c", Origin: "coordinator", Actor: "a", Targets: []string{"b"}}); o.Result == "skipped" {
		t.Fatalf("cap not reset: %+v", o)
	}
}

func TestBudgetPausesAndResume(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 2))
	for i := 0; i < 2; i++ {
		if o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}}); o.Result != "new_wake" {
			t.Fatalf("%d: %+v", i, o)
		}
		_, _ = d.InboxRead("a", "", 10)
		_, _ = d.InboxRead("a", "", 10)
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
	d, _ := newD(t, &now, agent("a", 100))
	o := emit(t, d, EventIn{Type: "h", Origin: "human", Targets: []string{"a"}})
	r, _ := d.InboxRead("a", o.WakeID, 10) // returned, never confirmed, run dies
	if len(r.Events) != 1 {
		t.Fatal(r)
	}
	now = now.Add(16 * time.Minute)
	o2 := emit(t, d, EventIn{Type: "h2", Origin: "human", Targets: []string{"a"}})
	if o2.Result != "new_wake" || o2.WakeID == o.WakeID {
		t.Fatalf("%+v", o2)
	}
	r, _ = d.InboxRead("a", o2.WakeID, 10)
	if len(r.Events) != 2 {
		t.Fatalf("unconfirmed entry not returned again: %d", len(r.Events))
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
	if o := emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o.Agent != "a" || f.n != 1 {
		t.Fatalf("runtime wake task not used: %+v fires=%d", o, f.n)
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

// No waiting on acks (owner 2026-12-16): an event right after a sent wake
// joins it and fires once more when the debounce window closes; one after
// the window fires again at once.
func TestDebounceRefires(t *testing.T) {
	now := time.Now()
	d, f := newD(t, &now, agent("a", 50))
	d.Debounce = 50 * time.Millisecond
	emit(t, d, EventIn{Type: "x", Origin: "human", Actor: "ella", Targets: []string{"a"}})
	if o := emit(t, d, EventIn{Type: "y", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o.Result != "coalesced" || f.n != 1 {
		t.Fatalf("inside window: %+v fires=%d", o, f.n)
	}
	time.Sleep(200 * time.Millisecond)
	if f.n != 2 {
		t.Fatalf("trailing fire: fires=%d", f.n)
	}
	now = now.Add(time.Second)
	if o := emit(t, d, EventIn{Type: "z", Origin: "human", Actor: "ella", Targets: []string{"a"}}); o.Result != "resent" || f.n != 3 {
		t.Fatalf("after window: %+v fires=%d", o, f.n)
	}
}
