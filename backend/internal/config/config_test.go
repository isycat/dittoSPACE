package config

import (
	"context"
	"errors"
	"os"
	"testing"
)

func TestLoadFromMissingIsEmpty(t *testing.T) {
	c, err := LoadFrom(func(string) ([]byte, error) { return nil, ErrMissing }, false)
	if err != nil || len(c.Members)+len(c.Runtimes)+len(c.Agents) != 0 || c.Limits.MaxDepth == 0 {
		t.Fatalf("%v %+v", err, c)
	}
	if _, err := LoadFrom(func(string) ([]byte, error) { return nil, os.ErrNotExist }, true); err == nil {
		t.Fatal("required files must be required")
	}
}

func TestOneCoordinatorPerClaudeProject(t *testing.T) {
	files := map[string]string{
		"members.yaml":  "members: []",
		"runtimes.yaml": "runtimes: [{id: c1, kind: claude, auth: oauth}, {id: x, kind: codex-local, auth: static}]",
		"coordinators.yaml": `coordinators:
  - {id: a, project: p, runtime: c1, enabled: true}
  - {id: b, project: p, runtime: c1, enabled: true}`,
	}
	read := func(n string) ([]byte, error) {
		if s, ok := files[n]; ok {
			return []byte(s), nil
		}
		return nil, ErrMissing
	}
	if _, err := LoadFrom(read, false); err == nil {
		t.Fatal("two coordinators in one Claude project must be rejected")
	}
	files["coordinators.yaml"] = "coordinators: [{id: a, project: p, runtime: x, enabled: true}, {id: b, project: p, runtime: x, address: t-1, enabled: true}]"
	c, err := LoadFrom(read, false)
	if err != nil || c.Agents[1].Address != "t-1" {
		t.Fatalf("codex may have many: %v", err)
	}
}

func TestAliases(t *testing.T) {
	c := &Config{Runtimes: []Runtime{{ID: "claude-1", Kind: "claude"}},
		Agents: []Agent{{ID: "p-claude-1", Project: "p", Runtime: "claude-1", Aliases: []string{"p-coord"}}}}
	if err := c.Validate(); err != nil {
		t.Fatal(err)
	}
	if a, ok := c.RenamedTo("p-coord"); !ok || a.ID != "p-claude-1" {
		t.Fatalf("renamed: %v %v", a, ok)
	}
	if err := c.CheckAgent(Agent{ID: "p-coord", Project: "q", Runtime: "claude-1"}); err == nil {
		t.Fatal("a former id must not be reused")
	}
	c.Agents = append(c.Agents, Agent{ID: "p-coord", Project: "q", Runtime: "claude-1"})
	if err := c.Validate(); err == nil {
		t.Fatal("former id clash not caught")
	}
}

func TestFollowsAndSubscribe(t *testing.T) {
	c := &Config{Runtimes: []Runtime{{ID: "codex-local", Kind: "codex-local"}}, EveryoneSubscribes: []string{"host"},
		Agents: []Agent{{ID: "cad-codex", Project: "dittocad", Runtime: "codex-local", Enabled: true}}}
	a, _ := c.Agent("cad-codex")
	if !c.Follows(a, "dittocad") || !c.Follows(a, "host") || c.Follows(a, "moonshine") {
		t.Fatal("follows")
	}
	var saved []string
	save := func(_ context.Context, id string, subs []string) error { saved = subs; return nil }
	if a, err := Subscribe(context.Background(), c, "cad-codex", "moonshine", true, save); err != nil || !c.Follows(a, "moonshine") || len(saved) != 1 {
		t.Fatalf("subscribe: %v %v", err, saved)
	}
	if _, err := Subscribe(context.Background(), c, "cad-codex", "host", false, save); err == nil {
		t.Fatal("an everyone project must not be dropped")
	}
	fail := func(context.Context, string, []string) error { return errors.New("down") }
	if _, err := Subscribe(context.Background(), c, "cad-codex", "moonshine", false, fail); err == nil || !c.FollowsID("cad-codex", "moonshine") {
		t.Fatal("a failed save must roll back")
	}
}
