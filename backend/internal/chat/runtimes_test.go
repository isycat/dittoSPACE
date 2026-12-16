package chat

import (
	"context"
	"errors"
	"sort"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

func TestRuntimeFamily(t *testing.T) {
	for in, want := range map[string]string{
		"claude": "claude", "claude-1": "claude", "Claude-2": "claude",
		"codex-local": "codex", "codex": "codex", "antigravity": "antigravity",
		"manual": "", "": "", "claudette": "",
	} {
		if got := RuntimeFamily(in); got != want {
			t.Errorf("RuntimeFamily(%q) = %q, want %q", in, got, want)
		}
	}
}

// recWaker records whom each event targets.
type recWaker struct{ events []wake.EventIn }

func (w *recWaker) Emit(_ context.Context, in wake.EventIn) (string, []wake.Outcome, error) {
	w.events = append(w.events, in)
	var o []wake.Outcome
	for _, t := range in.Targets {
		o = append(o, wake.Outcome{Agent: t})
	}
	return "ev", o, nil
}

// runtimeRig: two Claude coordinators (on two accounts), one Codex, one
// Antigravity, one manual; the runtime channels exist.
func runtimeRig(t *testing.T) (*rig, *recWaker, *[]config.Agent) {
	r := newRig(t)
	r.s.Dir.Runtimes = []config.Runtime{{ID: "claude-1", Kind: "claude"}, {ID: "claude-2", Kind: "claude"},
		{ID: "codex-local", Kind: "codex-local"}, {ID: "antigravity", Kind: "antigravity"}, {ID: "desk", Kind: "manual"}}
	live := []config.Agent{
		{ID: "cad-coord", Project: "examplecad", Runtime: "claude-1", Enabled: true},
		{ID: "code-coord", Project: "examplecode", Runtime: "claude-2", Enabled: true},
		{ID: "ag-coord", Project: "examplemesh", Runtime: "antigravity", Enabled: true},
		{ID: "cx-coord", Project: "examplecad", Runtime: "codex-local", Enabled: true},
		{ID: "man-coord", Project: "examplecad", Runtime: "desk", Enabled: true},
	}
	r.s.Dir.Live = func() []config.Agent { return live }
	for _, a := range live {
		r.s.Dir.Agents[a.ID] = a
	}
	w := &recWaker{}
	r.s.Waker = w
	if err := r.s.EnsureRuntimeChannels(r.ctx); err != nil {
		t.Fatal(err)
	}
	return r, w, &live
}

func targets(w *recWaker, typ string) string {
	var out []string
	for _, e := range w.events {
		if e.Type == typ {
			out = append(out, e.Targets...)
		}
	}
	sort.Strings(out)
	return strings.Join(out, ",")
}

// A notify post in each runtime channel wakes exactly that runtime's
// coordinators; a quiet one wakes nobody.
func TestRuntimeChannelWakes(t *testing.T) {
	r, w, _ := runtimeRig(t)
	erin := Member("erin")
	for ch, want := range map[string]string{
		"claude":      "cad-coord,code-coord",
		"codex":       "cx-coord",
		"antigravity": "ag-coord",
	} {
		w.events = nil
		r.post(t, erin, ch, "use Haiku for lookups", 0)
		if got := targets(w, "chat.message"); got != want {
			t.Errorf("#%s woke %q, want %q", ch, got, want)
		}
		w.events = nil
		if _, err := r.s.Post(r.ctx, erin, PostIn{Channel: ch, Text: "fyi", Notify: false}); err != nil {
			t.Fatal(err)
		}
		if len(w.events) != 0 {
			t.Errorf("quiet post in #%s woke %+v", ch, w.events)
		}
	}
	// A coordinator's own post wakes the others, not itself.
	w.events = nil
	r.post(t, Agent("cad-coord", ""), "claude", "noted", 0)
	if got := targets(w, "chat.message"); got != "code-coord" {
		t.Fatalf("coordinator post woke %q", got)
	}
	// @all in a runtime channel reaches that runtime only.
	w.events = nil
	if _, err := r.s.Post(r.ctx, erin, PostIn{Channel: "codex", Text: "@all read this", Notify: false}); err != nil {
		t.Fatal(err)
	}
	if got := targets(w, "chat.mention"); got != "cx-coord" {
		t.Fatalf("@all in #codex woke %q", got)
	}
}

// Membership follows live config: a coordinator registered later is in at
// once; nobody can leave; others cannot join.
func TestRuntimeChannelMembership(t *testing.T) {
	r, w, live := runtimeRig(t)
	*live = append(*live, config.Agent{ID: "new-claude", Project: "host", Runtime: "claude-2", Enabled: true})
	r.s.Dir.Agents["new-claude"] = (*live)[len(*live)-1]
	r.post(t, Member("erin"), "claude", "hello", 0)
	if got := targets(w, "chat.message"); got != "cad-coord,code-coord,new-claude" {
		t.Fatalf("after register woke %q", got)
	}
	for agent, ch := range map[string]string{"new-claude": "claude", "cx-coord": "codex", "ag-coord": "antigravity"} {
		chans, err := r.s.Channels(r.ctx, Agent(agent, ""))
		if err != nil {
			t.Fatal(err)
		}
		in := false
		for _, c := range chans {
			if c.ID == ch {
				in = true
			}
			if c.Runtime != "" && c.ID != ch {
				t.Errorf("%s lists #%s", agent, c.ID)
			}
		}
		if !in {
			t.Errorf("%s does not list #%s", agent, ch)
		}
		if err := r.s.Join(r.ctx, Agent(agent, ""), ch, "", false); !errors.Is(err, ErrForbidden) {
			t.Errorf("%s left #%s: %v", agent, ch, err)
		}
		if err := r.s.Join(r.ctx, Member("erin"), ch, agent, false); !errors.Is(err, ErrForbidden) {
			t.Errorf("erin removed %s from #%s: %v", agent, ch, err)
		}
	}
	if err := r.s.Join(r.ctx, Agent("cx-coord", ""), "claude", "", true); !errors.Is(err, ErrInvalid) {
		t.Fatalf("codex coordinator joined #claude: %v", err)
	}
	// The manual coordinator is in no runtime channel.
	chans, _ := r.s.Channels(r.ctx, Agent("man-coord", ""))
	for _, c := range chans {
		if c.Runtime != "" {
			t.Fatalf("manual coordinator lists #%s", c.ID)
		}
	}
	// Idempotent, and the channels carry their runtime.
	if err := r.s.EnsureRuntimeChannels(r.ctx); err != nil {
		t.Fatal(err)
	}
	for _, rc := range RuntimeChannels {
		c, err := r.s.Channel(r.ctx, Member("erin"), rc.Name)
		if err != nil || c.Runtime != rc.Name || c.Topic == "" {
			t.Fatalf("#%s: %+v %v", rc.Name, c, err)
		}
	}
}
