package chat

import (
	"context"
	"slices"
	"sort"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

func woken(res *PostResult) []string {
	var out []string
	for _, o := range res.Wakes {
		out = append(out, o.Agent)
	}
	sort.Strings(out)
	return out
}

func TestMentionGroups(t *testing.T) {
	if g := MentionGroups("hey @All-Agents and @all-runtimes, not a@all-coordinators"); strings.Join(g, ",") != "all-coordinators,all-runtimes" {
		t.Fatalf("groups %v", g)
	}
}

// @all-coordinators wakes every coordinator; @all-runtimes wakes the
// project's coordinator per runtime and asks the others for a new thread
//).
func TestGroupMentions(t *testing.T) {
	r := newRig(t)
	r.s.Dir.Runtimes = []config.Runtime{{ID: "claude-1", Kind: "claude"}, {ID: "antigravity", Kind: "antigravity"}, {ID: "codex-local", Kind: "codex-local"}, {ID: "claude-2", Kind: "claude"}}
	var spawned []SpawnRequest
	r.s.Spawn = func(_ context.Context, q SpawnRequest) (string, error) {
		spawned = append(spawned, q)
		if q.Runtime == "claude-2" {
			return "", wake.ErrNoRuntimeTask
		}
		return "w_st_x", nil
	}
	erin := Member("erin")

	res := r.post(t, erin, "general", "@all-agents standup please", 0)
	if got := woken(res); strings.Join(got, ",") != "ag-coord,cad-coord,code-coord" {
		t.Fatalf("all-agents woke %v", got)
	}

	res = r.post(t, erin, "examplecad", "@all-runtimes who can take the fillet bug?", 0)
	if got := woken(res); strings.Join(got, ",") != "cad-coord" {
		t.Fatalf("all-runtimes woke %v", got)
	}
	var rts []string
	for _, q := range spawned {
		rts = append(rts, q.Runtime)
		if q.Project != "examplecad" || q.Channel != "examplecad" || !strings.Contains(SpawnPrompt(q), "dittospace own examplecad") {
			t.Fatalf("spawn %+v", q)
		}
	}
	if strings.Join(rts, ",") != "antigravity,codex-local,claude-2" {
		t.Fatalf("spawned on %v", rts)
	}
	page, err := r.s.Read(r.ctx, erin, ReadIn{Channel: "examplecad"})
	if err != nil {
		t.Fatal(err)
	}
	last := page.Messages[len(page.Messages)-1]
	if last.Kind != KindSystem || !strings.Contains(last.Text, "claude-1: woke @cad-coord") || !strings.Contains(last.Text, "claude-2: no coordinator for examplecad, and no wake routine") ||
		!strings.Contains(last.Text, "antigravity: asked to start") {
		t.Fatalf("notice %q", last.Text)
	}

	// Asked again within the hour: no second thread per runtime and project;
	// only the runtime that started nothing (no routine) is tried again.
	spawned = nil
	r.post(t, erin, "examplecad", "@all-runtimes anyone?", 0)
	if len(spawned) != 1 || spawned[0].Runtime != "claude-2" {
		t.Fatalf("spawned again %v", spawned)
	}

	// A coordinator may use @all-coordinators (never itself); its
	// @all-runtimes starts nothing.
	res = r.post(t, Agent("cad-coord", ""), "general", "@all-coordinators hello", 0)
	if got := woken(res); !slices.Contains(got, "code-coord") || !slices.Contains(got, "ag-coord") || slices.Contains(got, "cad-coord") {
		t.Fatalf("coordinator @all-coordinators woke %v", got)
	}
	n := len(spawned)
	r.post(t, Agent("cad-coord", ""), "examplecad", "@all-runtimes hello", 0)
	if len(spawned) != n {
		t.Fatalf("coordinator @all-runtimes spawned %v", spawned)
	}
}
