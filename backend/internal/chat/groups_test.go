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
	if g := MentionGroups("hey @Owners, @All-Agents and @all-runtimes, not a@all-coordinators"); strings.Join(g, ",") != "owners,all-coordinators,all-runtimes" {
		t.Fatalf("groups %v", g)
	}
	// Backtick inline code spans and fenced code blocks must NOT trigger mentions.
	quoted := "Use `@owners`, `@all`, or `@all-coordinators`:\n```\n@all @all-runtimes @owners\n```\nping @owners now"
	if g := MentionGroups(quoted); strings.Join(g, ",") != "owners" {
		t.Fatalf("code-span mentions leaked: %v", g)
	}
	// Unclosed stray backtick must not swallow later real mentions on the next line.
	stray := "don`t break\n@owners please check"
	if g := MentionGroups(stray); strings.Join(g, ",") != "owners" {
		t.Fatalf("stray backtick broke mention: %v", g)
	}
}

// Pure unit test (no Firestore emulator required): verifies @owners resolution
// across dedicated projects, shared projects (#host), runtime channels, and
// human/coordinator channel owners, plus that plain messages reach nobody.
func TestOwnersReachResolution(t *testing.T) {
	s := &Service{
		Dir: Directory{
			Members: map[string]bool{"ella": true, "sam": true},
			Agents: map[string]config.Agent{
				"cad-coord":  {ID: "cad-coord", Project: "dittocad", Runtime: "claude-1", Enabled: true},
				"code-coord": {ID: "code-coord", Project: "dittocode", Runtime: "codex-local", Enabled: true},
				"d3d-coord":  {ID: "d3d-coord", Project: "ditto3d", Runtime: "antigravity", Enabled: true},
			},
			Followers: func(project string) []string {
				if project == "host" {
					return []string{"cad-coord", "code-coord", "d3d-coord"}
				}
				if project == "dittocad" {
					return []string{"cad-coord", "code-coord"} // code-coord joined temporarily, does not own dittocad
				}
				return nil
			},
		},
	}

	// Dedicated project channel: @owners wakes project owners + explicit channel owners, NOT temporary joiners.
	cadCh := &Channel{ID: "dittocad", Kind: ChanChannel, Name: "dittocad", Project: "dittocad", Owners: []string{"ella"}}
	if got := strings.Join(s.reach(cadCh, "code-coord", []string{GroupOwners}), ","); got != "cad-coord,ella" {
		t.Fatalf("#dittocad @owners = %q, want cad-coord,ella", got)
	}
	// Sender is excluded even if owner.
	if got := strings.Join(s.reach(cadCh, "ella", []string{GroupOwners}), ","); got != "cad-coord" {
		t.Fatalf("#dittocad @owners from ella = %q, want cad-coord", got)
	}
	// Plain post (no mentions) reaches nobody.
	if got := s.reach(cadCh, "ella", nil); len(got) != 0 {
		t.Fatalf("plain post reached %v", got)
	}

	// Shared project channel (#host, no dedicated project owner): @owners wakes every host user/follower + channel owners.
	hostCh := &Channel{ID: "host", Kind: ChanChannel, Name: "host", Project: "host", Owners: []string{"ella"}}
	if got := strings.Join(s.reach(hostCh, "ella", []string{GroupOwners}), ","); got != "cad-coord,code-coord,d3d-coord" {
		t.Fatalf("#host @owners = %q, want cad-coord,code-coord,d3d-coord", got)
	}

	// Custom channel with multiple human owners (admins): @owners notifies all human owners except sender.
	customCh := &Channel{ID: "ops", Kind: ChanChannel, Name: "ops", Owners: []string{"ella", "sam"}}
	if got := strings.Join(s.reach(customCh, "code-coord", []string{GroupOwners}), ","); got != "ella,sam" {
		t.Fatalf("#ops @owners = %q, want ella,sam", got)
	}
	if got := strings.Join(s.reach(customCh, "ella", []string{GroupOwners}), ","); got != "sam" {
		t.Fatalf("#ops @owners from ella = %q, want sam", got)
	}
}

// @all-coordinators wakes every coordinator; @all-runtimes wakes the
// project's coordinator per runtime and asks the others for a new thread
// (owner 17:03).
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
	ella := Member("ella")

	res := r.post(t, ella, "general", "@all-agents standup please", 0)
	if got := woken(res); strings.Join(got, ",") != "ag-coord,cad-coord,code-coord" {
		t.Fatalf("all-agents woke %v", got)
	}

	res = r.post(t, ella, "dittocad", "@all-runtimes who can take the fillet bug?", 0)
	if got := woken(res); strings.Join(got, ",") != "cad-coord" {
		t.Fatalf("all-runtimes woke %v", got)
	}
	var rts []string
	for _, q := range spawned {
		rts = append(rts, q.Runtime)
		if q.Project != "dittocad" || q.Channel != "dittocad" || !strings.Contains(SpawnPrompt(q), "dittospace own dittocad") {
			t.Fatalf("spawn %+v", q)
		}
	}
	if strings.Join(rts, ",") != "antigravity,codex-local,claude-2" {
		t.Fatalf("spawned on %v", rts)
	}
	page, err := r.s.Read(r.ctx, ella, ReadIn{Channel: "dittocad"})
	if err != nil {
		t.Fatal(err)
	}
	last := page.Messages[len(page.Messages)-1]
	if last.Kind != KindSystem || !strings.Contains(last.Text, "claude-1: woke @cad-coord") || !strings.Contains(last.Text, "claude-2: no coordinator for dittocad, and no wake routine") ||
		!strings.Contains(last.Text, "antigravity: asked to start") {
		t.Fatalf("notice %q", last.Text)
	}

	// Asked again within the hour: no second thread per runtime and project;
	// only the runtime that started nothing (no routine) is tried again.
	spawned = nil
	r.post(t, ella, "dittocad", "@all-runtimes anyone?", 0)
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
	r.post(t, Agent("cad-coord", ""), "dittocad", "@all-runtimes hello", 0)
	if len(spawned) != n {
		t.Fatalf("coordinator @all-runtimes spawned %v", spawned)
	}
}
