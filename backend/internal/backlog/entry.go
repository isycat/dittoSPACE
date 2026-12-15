package backlog

import (
	"regexp"
	"slices"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Entry is one item as the backlog holds it in memory.
type Entry struct {
	Project string
	ID      string
	SHA     string // blob sha: the base_sha for the next write
	Meta    gitstore.Meta
	Body    string
	Invalid string // parse error for an "invalid item" row (review G8)
	item    *gitstore.Item
}

// Key is "project/ID", unique across projects.
func (e *Entry) Key() string { return e.Project + "/" + e.ID }

// Open reports whether the item is not done or dropped.
func (e *Entry) Open() bool { return e.Meta.State != "done" && e.Meta.State != "dropped" }

// Priority is enum_tags.priority, or the legacy top-level key.
func (e *Entry) Priority() string {
	if v := e.EnumValues("priority"); len(v) > 0 {
		return v[0]
	}
	return e.Meta.Priority
}

// EnumValues returns an enum tag's values (one for single keys).
func (e *Entry) EnumValues(key string) []string {
	switch v := e.Meta.EnumTags[key].(type) {
	case string:
		return []string{v}
	case []any:
		var out []string
		for _, x := range v {
			if s, ok := x.(string); ok {
				out = append(out, s)
			}
		}
		return out
	case []string:
		return v
	}
	if key == "priority" && e.Meta.Priority != "" {
		return []string{e.Meta.Priority}
	}
	return nil
}

// DependsOn lists the ids this item depends on.
func (e *Entry) DependsOn() []string {
	var out []string
	for _, l := range e.Meta.Links {
		if l.Type == "depends_on" && l.ID != "" {
			out = append(out, l.ID)
		}
	}
	return out
}

// WaitingOn lists dependencies that are not done.
func (e *Entry) WaitingOn(done func(project, id string) bool) []string {
	var out []string
	for _, d := range e.DependsOn() {
		if done == nil || !done(e.Project, d) {
			out = append(out, d)
		}
	}
	return out
}

// LogLine is one parsed "## Log" entry.
type LogLine struct {
	ID        string              `json:"id"`
	At        string              `json:"at"`
	Actor     string              `json:"actor"` // as written: "cad-coord (agent via claude-1, wake w_8f2c)"
	ActorID   string              `json:"actor_id"`
	Agent     bool                `json:"coordinator"`
	What      string              `json:"what"`
	Body      string              `json:"-"` // comment text, untrusted
	Reactions map[string][]string `json:"reactions"`
}

var quoteRe = regexp.MustCompile(`(?m)^[ \t]+> ?`)

// ParseLogLine splits "- c2 · time · actor · what\n  > body".
func ParseLogLine(l gitstore.LogEntry) LogLine {
	first, rest, _ := strings.Cut(l.Text, "\n")
	parts := strings.SplitN(strings.TrimPrefix(first, "- "), " · ", 4)
	out := LogLine{ID: l.ID}
	if len(parts) == 4 {
		out.At, out.Actor, out.What = parts[1], parts[2], parts[3]
	}
	out.ActorID, _, _ = strings.Cut(out.Actor, " ")
	out.Agent = strings.Contains(out.Actor, "(agent via ")
	if rest != "" {
		out.Body = quoteRe.ReplaceAllString(rest, "")
	}
	return out
}

// Log returns the parsed log, newest first, with each entry's reactions.
func (e *Entry) Log() []LogLine {
	if e.item == nil {
		return nil
	}
	out := make([]LogLine, 0, len(e.item.Log))
	for _, l := range e.item.Log {
		ll := ParseLogLine(l)
		ll.Reactions = nonNilMap(e.Meta.Reactions[l.ID])
		out = append(out, ll)
	}
	return out
}

func nonNilMap(m map[string][]string) map[string][]string {
	if m == nil {
		return map[string][]string{}
	}
	return m
}

// Approval is a member's 👍 or 👎 on the body or a log entry (spec §2.7).
type Approval struct {
	Target string `json:"target"` // "body" or "c2"
	By     string `json:"by"`
	Emoji  string `json:"emoji"` // "+1" or "-1"
	At     string `json:"at,omitempty"`
}

// Approvals derives approvals from reactions, keeping only members'.
func (e *Entry) Approvals(isMember func(string) bool) []Approval {
	out := []Approval{}
	targets := make([]string, 0, len(e.Meta.Reactions))
	for t := range e.Meta.Reactions {
		targets = append(targets, t)
	}
	slices.Sort(targets)
	log := e.Log()
	for _, t := range targets {
		for _, emoji := range []string{"+1", "-1"} {
			for _, by := range e.Meta.Reactions[t][emoji] {
				if !isMember(by) {
					continue
				}
				a := Approval{Target: t, By: by, Emoji: emoji}
				verb := approvalWhat(emoji, t, true)
				for _, l := range log { // newest first: the latest matching line
					if l.ActorID == by && l.What == verb {
						a.At = l.At
						break
					}
				}
				out = append(out, a)
			}
		}
	}
	return out
}

func approvalWhat(emoji, target string, on bool) string {
	on2 := "the description"
	if target != "body" {
		on2 = "comment " + target
	}
	switch {
	case !on && emoji == "+1":
		return "withdrew approval (👍) on " + on2
	case !on:
		return "withdrew decline (👎) on " + on2
	case emoji == "+1":
		return "approved (👍) " + on2
	default:
		return "declined (👎) " + on2
	}
}
