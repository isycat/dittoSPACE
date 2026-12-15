package gitstore

import (
	"errors"
	"strings"
	"testing"
	"time"
)

const specItem = `---
id: CAD-142
kind: bug                 # task | bug | feature | spec   (R12)
project: examplecad
title: Fillet fails on edges shared by coplanar faces
state: in_progress
priority: P1
area: kernel/fillet
roadmap: "0.9"
assignees: [erin, cad-coord]
reporter: erin
links:
  - {type: issue,  url: "https://github.com/example-org/CAD/issues/311"}
created: 2026-11-30T09:12:00Z
updated: 2026-12-15T09:58:00Z
mood: sunny
reactions:
  body: {"+1": [erin], eyes: [cad-coord]}
---
Filleting an edge whose two faces are coplanar after a boolean throws
` + "`ErrDegenerateRollingBall`" + `.

## Log
- c2 · 2026-12-15T09:50:37Z · cad-coord (agent via claude-1, wake w_8f2c) · comment
  > Plan: detect coplanar pairs before the rolling-ball pass and merge them. OK to go?
- c1 · 2026-12-15T09:41:10Z · erin · assigned 🤖 cad-coord
- c0 · 2026-11-30T09:12:00Z · erin · created
`

func TestParseSpecExample(t *testing.T) {
	it, err := ParseItem([]byte(specItem))
	if err != nil {
		t.Fatal(err)
	}
	m := it.Meta()
	if m.ID != "CAD-142" || m.State != "in_progress" || m.Roadmap != "0.9" || len(m.Assignees) != 2 {
		t.Fatalf("meta: %+v", m)
	}
	if m.Reactions["body"]["+1"][0] != "erin" {
		t.Fatalf("reactions: %+v", m.Reactions)
	}
	if got := it.Extra(); len(got) != 1 || got[0] != "mood" {
		t.Fatalf("extra: %v", got)
	}
	if len(it.Log) != 3 || it.Log[0].ID != "c2" || !strings.Contains(it.Log[0].Text, "> Plan") {
		t.Fatalf("log: %+v", it.Log)
	}
	if it.NextLogID() != "c3" {
		t.Fatal(it.NextLogID())
	}
}

func TestRoundTripKeepsUnknownKeysAndComments(t *testing.T) {
	it, _ := ParseItem([]byte(specItem))
	if err := (SetState{State: "review"}).Apply(it, time.Date(2026, 12, 15, 12, 0, 0, 0, time.UTC), Actor{ID: "erin"}); err != nil {
		t.Fatal(err)
	}
	out := string(it.Render())
	for _, want := range []string{"mood: sunny", "# task | bug | feature | spec", "state: review", "## Log\n- c3 · 2026-12-15T12:00:00Z · erin · state in_progress → review\n- c2"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in:\n%s", want, out)
		}
	}
	again, err := ParseItem([]byte(out))
	if err != nil {
		t.Fatal(err)
	}
	if string(again.Render()) != out {
		t.Fatal("render is not stable")
	}
}

func TestInvalidYAMLIsAParseError(t *testing.T) {
	for _, src := range []string{"no front matter", "---\nid: [unclosed\n---\nbody", "---\ntitle: x\n---\n", "---\nid: X-1\n"} {
		_, err := ParseItem([]byte(src))
		var pe *ParseError
		if !errors.As(err, &pe) {
			t.Errorf("%q: want ParseError, got %v", src, err)
		}
	}
}

func TestReactToggle(t *testing.T) {
	it, _ := ParseItem([]byte(specItem))
	now := time.Now()
	_ = React{Target: "c2", Emoji: "+1", On: true}.Apply(it, now, Actor{ID: "erin"})
	_ = React{Target: "body", Emoji: "eyes", On: false}.Apply(it, now, Actor{ID: "cad-coord", Agent: true})
	r := it.Meta().Reactions
	if len(r["c2"]["+1"]) != 1 || r["body"]["eyes"] != nil {
		t.Fatalf("%+v", r)
	}
	if err := (React{Target: "c99", Emoji: "+1", On: true}).Apply(it, now, Actor{ID: "erin"}); err == nil {
		t.Fatal("want error for missing target")
	}
}
