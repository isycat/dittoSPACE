package gitstore

import (
	"fmt"
	"slices"
	"strings"
	"time"
)

// Actor is who makes a change: a member, or an agent through a runtime.
type Actor struct {
	ID      string // "ella", "cad-coord"
	Agent   bool
	Runtime string // agents only: "claude-1"
	Wake    string // agents only, if the write follows a wake: "w_8f2c"
	Email   string // members only; agents get <id>@agents.dittospace
}

// LogName is the actor as shown in an item log line (spec §2.3).
func (a Actor) LogName() string {
	if !a.Agent {
		return a.ID
	}
	s := a.ID + " (agent via " + a.Runtime
	if a.Wake != "" {
		s += ", wake " + a.Wake
	}
	return s + ")"
}

// Trailer is the commit trailer value for this actor.
func (a Actor) Trailer() string {
	if !a.Agent {
		return "member:" + a.ID
	}
	s := "agent:" + a.ID + " runtime:" + a.Runtime
	if a.Wake != "" {
		s += " wake:" + a.Wake
	}
	return s
}

func (a Actor) commitEmail() string {
	if a.Agent {
		return a.ID + "@agents.dittospace"
	}
	if a.Email != "" {
		return a.Email
	}
	return a.ID + "@members.dittospace"
}

// Op is one field-level change to one item.
//
// Merge rule (spec §4): when the item changed since base_sha, an op is still
// applied unless a field it sets changed too. Ops that set a value (state,
// title, priority, body, ...) list those fields in Sets and get stale_sha when
// any of them changed. Ops that add or remove one element (assign add/remove,
// link add/remove, a reaction, a comment) commute with other changes, so they
// list nothing and always merge. Body is strict: any change to it since
// base_sha is a conflict.
type Op interface {
	Sets() []string // front matter keys, or "body"
	Apply(it *Item, now time.Time, by Actor) error
	Describe() string // short text for the commit message
}

// ErrInvalid is returned for an op that does not make sense for the item.
type ErrInvalid struct{ Msg string }

func (e *ErrInvalid) Error() string { return "invalid: " + e.Msg }

var validStates = []string{"inbox", "backlog", "ready", "in_progress", "blocked", "review", "done", "dropped"}
var validPriorities = []string{"P0", "P1", "P2", "P3", "P4"}

// SetState is task_set_state.
type SetState struct {
	State string
	Note  string
}

func (o SetState) Sets() []string   { return []string{"state"} }
func (o SetState) Describe() string { return "state → " + o.State }
func (o SetState) Apply(it *Item, now time.Time, by Actor) error {
	if !slices.Contains(validStates, o.State) {
		return &ErrInvalid{"unknown state " + o.State}
	}
	old := it.Meta().State
	if old == o.State {
		return nil
	}
	if err := it.Set("state", o.State); err != nil {
		return err
	}
	it.AppendLog(now, by, fmt.Sprintf("state %s → %s", old, o.State), o.Note)
	return nil
}

// SetFields is task_set_fields. Nil pointers are left unchanged.
type SetFields struct {
	Title, Priority, Area, Goal, Roadmap, DoneWhen, Thread, Needs, Rank *string
}

func (o SetFields) pairs() [][2]any {
	var out [][2]any
	for _, p := range []struct {
		k string
		v *string
	}{{"title", o.Title}, {"priority", o.Priority}, {"area", o.Area}, {"goal", o.Goal}, {"roadmap", o.Roadmap}, {"done_when", o.DoneWhen},
		{"thread", o.Thread}, {"needs", o.Needs}, {"rank", o.Rank}} {
		if p.v != nil {
			out = append(out, [2]any{p.k, *p.v})
		}
	}
	return out
}

func (o SetFields) Sets() []string {
	var out []string
	for _, p := range o.pairs() {
		out = append(out, p[0].(string))
	}
	return out
}
func (o SetFields) Describe() string { return "set " + strings.Join(o.Sets(), ", ") }
func (o SetFields) Apply(it *Item, now time.Time, by Actor) error {
	if o.Priority != nil && !slices.Contains(validPriorities, *o.Priority) {
		return &ErrInvalid{"unknown priority " + *o.Priority}
	}
	if o.Title != nil && strings.TrimSpace(*o.Title) == "" {
		return &ErrInvalid{"empty title"}
	}
	var changed []string
	for _, p := range o.pairs() {
		k, v := p[0].(string), p[1].(string)
		if it.FieldString(k) == canonical(v) {
			continue
		}
		if err := it.Set(k, v); err != nil {
			return err
		}
		changed = append(changed, fmt.Sprintf("%s → %s", k, v))
	}
	if len(changed) > 0 {
		it.AppendLog(now, by, strings.Join(changed, ", "), "")
	}
	return nil
}

// Assign is task_assign.
type Assign struct{ Add, Remove []string }

func (o Assign) Sets() []string   { return nil }
func (o Assign) Describe() string { return "assign" }
func (o Assign) Apply(it *Item, now time.Time, by Actor) error {
	cur := it.Meta().Assignees
	next := slices.Clone(cur)
	var did []string
	for _, a := range o.Add {
		if !slices.Contains(next, a) {
			next = append(next, a)
			did = append(did, "assigned "+a)
		}
	}
	for _, r := range o.Remove {
		if i := slices.Index(next, r); i >= 0 {
			next = slices.Delete(next, i, i+1)
			did = append(did, "unassigned "+r)
		}
	}
	if len(did) == 0 {
		return nil
	}
	if next == nil {
		next = []string{}
	}
	if err := it.Set("assignees", next); err != nil {
		return err
	}
	it.AppendLog(now, by, strings.Join(did, ", "), "")
	return nil
}

// SetBody is task_set_body: replaces the text above "## Log". Strict sha.
type SetBody struct{ Body string }

func (o SetBody) Sets() []string   { return []string{"body"} }
func (o SetBody) Describe() string { return "edit description" }
func (o SetBody) Apply(it *Item, now time.Time, by Actor) error {
	b := strings.Trim(o.Body, "\n")
	if strings.Contains("\n"+b, "\n## Log") {
		return &ErrInvalid{`body may not contain a "## Log" heading`}
	}
	if b == it.Body {
		return nil
	}
	it.Body = b
	it.AppendLog(now, by, "edited description", "")
	return nil
}

// Comment is task_comment: a log entry with a body.
type Comment struct{ Text string }

func (o Comment) Sets() []string   { return nil }
func (o Comment) Describe() string { return "comment" }
func (o Comment) Apply(it *Item, now time.Time, by Actor) error {
	if strings.TrimSpace(o.Text) == "" {
		return &ErrInvalid{"empty comment"}
	}
	it.AppendLog(now, by, "comment", o.Text)
	return nil
}

// AddLink is link_add. Permalink checks are the caller's job (they need GitHub).
type AddLink struct{ Link Link }

func (o AddLink) Sets() []string   { return nil }
func (o AddLink) Describe() string { return "link " + o.Link.Type }
func (o AddLink) Apply(it *Item, now time.Time, by Actor) error {
	links := it.Meta().Links
	for _, l := range links {
		if (o.Link.URL != "" && l.URL == o.Link.URL) || (o.Link.ID != "" && l.Type == o.Link.Type && l.ID == o.Link.ID) {
			return nil
		}
	}
	if err := it.Set("links", append(links, o.Link)); err != nil {
		return err
	}
	it.AppendLog(now, by, "linked "+o.Link.Type+" "+o.Link.URL+o.Link.ID, "")
	return nil
}

// RemoveLink is link_remove. URL may also be the id of an item link.
type RemoveLink struct{ URL string }

func (o RemoveLink) Sets() []string   { return nil }
func (o RemoveLink) Describe() string { return "unlink" }
func (o RemoveLink) Apply(it *Item, now time.Time, by Actor) error {
	links := it.Meta().Links
	i := slices.IndexFunc(links, func(l Link) bool { return l.URL == o.URL || (l.URL == "" && l.ID == o.URL) })
	if i < 0 {
		return nil
	}
	if err := it.Set("links", slices.Delete(links, i, i+1)); err != nil {
		return err
	}
	it.AppendLog(now, by, "unlinked "+o.URL, "")
	return nil
}

// React toggles one emoji reaction by the actor on a target ("body" or a log
// entry id). Approval log lines and events are added by the caller (§2.7),
// which knows whether the actor is a member.
type React struct {
	Target string // "body" or "c2"
	Emoji  string // "+1", "eyes", or the emoji itself
	On     bool   // true adds, false removes
}

func (o React) Sets() []string   { return nil }
func (o React) Describe() string { return "reaction " + o.Emoji }
func (o React) Apply(it *Item, now time.Time, by Actor) error {
	if o.Target != "body" && !slices.ContainsFunc(it.Log, func(e LogEntry) bool { return e.ID == o.Target }) {
		return &ErrInvalid{"no target " + o.Target}
	}
	r := it.Meta().Reactions
	if r == nil {
		r = map[string]map[string][]string{}
	}
	if r[o.Target] == nil {
		r[o.Target] = map[string][]string{}
	}
	who := r[o.Target][o.Emoji]
	has := slices.Contains(who, by.ID)
	switch {
	case o.On && !has:
		r[o.Target][o.Emoji] = append(who, by.ID)
	case !o.On && has:
		who = slices.DeleteFunc(slices.Clone(who), func(s string) bool { return s == by.ID })
		if len(who) == 0 {
			delete(r[o.Target], o.Emoji)
		} else {
			r[o.Target][o.Emoji] = who
		}
		if len(r[o.Target]) == 0 {
			delete(r, o.Target)
		}
	default:
		return nil
	}
	return it.Set("reactions", r)
}

// Create makes a new item file. It fails if the path already exists.
type Create struct {
	Meta Meta
	Body string
}

func (o Create) Sets() []string   { return nil }
func (o Create) Describe() string { return "create " + o.Meta.ID }
func (o Create) Apply(it *Item, now time.Time, by Actor) error {
	return nil // handled by the writer, which builds the item from Meta
}

// SetEnum sets or clears enum tags (spec §2.12). Values are checked by the
// caller against config/tags.yaml; a nil value clears the key. Each key is
// its own field for the merge rule ("enum_tags.priority").
type SetEnum struct {
	Set map[string]any // string, or []string for multi keys; nil clears
}

func (o SetEnum) Sets() []string {
	out := make([]string, 0, len(o.Set))
	for k := range o.Set {
		out = append(out, "enum_tags."+k)
	}
	slices.Sort(out)
	return out
}
func (o SetEnum) Describe() string { return "set " + strings.Join(o.Sets(), ", ") }
func (o SetEnum) Apply(it *Item, now time.Time, by Actor) error {
	keys := make([]string, 0, len(o.Set))
	for k := range o.Set {
		keys = append(keys, k)
	}
	slices.Sort(keys)
	var changed []string
	for _, k := range keys {
		v := o.Set[k]
		if it.FieldString("enum_tags."+k) == canonicalOrEmpty(v) {
			continue
		}
		if err := it.SetIn("enum_tags", k, v); err != nil {
			return err
		}
		if v == nil {
			changed = append(changed, k+" cleared")
		} else {
			changed = append(changed, fmt.Sprintf("%s → %s", k, enumText(v)))
		}
	}
	if len(changed) > 0 {
		it.AppendLog(now, by, strings.Join(changed, ", "), "")
	}
	return nil
}

func canonicalOrEmpty(v any) string {
	if v == nil {
		return ""
	}
	return canonical(v)
}

func enumText(v any) string {
	if l, ok := v.([]string); ok {
		return "[" + strings.Join(l, ", ") + "]"
	}
	return fmt.Sprint(v)
}

// SetTags adds and removes general tags. Element op: always merges.
type SetTags struct{ Add, Remove []string }

func (o SetTags) Sets() []string   { return nil }
func (o SetTags) Describe() string { return "tags" }
func (o SetTags) Apply(it *Item, now time.Time, by Actor) error {
	cur := it.Meta().Tags
	next := slices.Clone(cur)
	var did []string
	for _, t := range o.Add {
		if !slices.Contains(next, t) {
			next = append(next, t)
			did = append(did, "+"+t)
		}
	}
	for _, t := range o.Remove {
		if i := slices.Index(next, t); i >= 0 {
			next = slices.Delete(next, i, i+1)
			did = append(did, "-"+t)
		}
	}
	if len(did) == 0 {
		return nil
	}
	if len(next) == 0 {
		it.Delete("tags")
	} else if err := it.Set("tags", next); err != nil {
		return err
	}
	it.AppendLog(now, by, "tags "+strings.Join(did, " "), "")
	return nil
}
