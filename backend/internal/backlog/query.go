package backlog

import (
	"fmt"
	"slices"
	"strings"
)

// Query is a parsed filter, from the search syntax of spec §2.12 and the
// palette: `priority:P0..P1 model:opus risk:kernel tag:fillet -tag:buggy`,
// plus state:, kind:, area:, thread:, assignee: (me), project:, prefix:,
// is:open|closed|unassigned|invalid|waiting, sort:rank|updated|id and
// free words. Free words match id, title, area, thread, tags and the body.
type Query struct {
	Terms []Term
	Text  []string // free words, all must match (case-insensitive)
	Sort  string   // "" (priority then rank), "updated", "id"
}

// Term is one key:value filter. Values are alternatives (OR). A term with
// Not set excludes matches.
type Term struct {
	Key    string
	Values []string
	Not    bool
}

var plainKeys = []string{"state", "kind", "area", "thread", "assignee", "project", "prefix", "tag", "is", "id", "reporter", "roadmap"}

// ParseQuery parses the search syntax. Enum keys are checked against the
// schema for the project ("" = built-in), and ranges `a..b` are expanded in
// the enum's order. me is replaced by the caller's id.
func ParseQuery(q string, schema *Schema, project, me string) (Query, error) {
	var out Query
	for _, tok := range tokenize(q) {
		not := false
		if strings.HasPrefix(tok, "-") && len(tok) > 1 {
			not, tok = true, tok[1:]
		}
		k, v, ok := strings.Cut(tok, ":")
		if !ok || k == "" {
			if not {
				return out, fmt.Errorf("invalid filter %q: a minus needs key:value", "-"+tok)
			}
			out.Text = append(out.Text, strings.ToLower(tok))
			continue
		}
		k = strings.ToLower(k)
		if v == "" {
			return out, fmt.Errorf("invalid filter %q: empty value", tok)
		}
		if k == "sort" {
			if !slices.Contains([]string{"rank", "priority", "updated", "id"}, v) {
				return out, fmt.Errorf("invalid sort %q (rank, updated, id)", v)
			}
			if v == "rank" || v == "priority" {
				v = ""
			}
			out.Sort = v
			continue
		}
		vals := strings.Split(v, ",")
		if k == "priority" || !slices.Contains(plainKeys, k) {
			e, ok := schema.Enum(project, k)
			if !ok {
				var keys []string
				for _, e := range schema.For(project) {
					keys = append(keys, e.Key)
				}
				return out, &BadEnumError{Key: k, Allowed: append(slices.Clone(plainKeys), keys...)}
			}
			var exp []string
			for _, x := range vals {
				if a, b, isRange := strings.Cut(x, ".."); isRange {
					ia, ib := e.Order(a), e.Order(b)
					if a == "" {
						ia = 0
					}
					if b == "" {
						ib = len(e.Values) - 1
					}
					if ia < 0 || ib < 0 {
						bad := a
						if ia >= 0 {
							bad = b
						}
						return out, &BadEnumError{Key: k, Value: bad, Allowed: e.Values}
					}
					if ia > ib {
						ia, ib = ib, ia
					}
					exp = append(exp, e.Values[ia:ib+1]...)
					continue
				}
				if e.Order(x) < 0 {
					return out, &BadEnumError{Key: k, Value: x, Allowed: e.Values}
				}
				exp = append(exp, x)
			}
			vals = exp
		}
		if k == "assignee" {
			for i, x := range vals {
				if x == "me" {
					vals[i] = me
				}
			}
		}
		if k == "is" {
			for _, x := range vals {
				if !slices.Contains([]string{"open", "closed", "unassigned", "invalid", "waiting"}, x) {
					return out, fmt.Errorf("invalid filter is:%s (open, closed, unassigned, invalid, waiting)", x)
				}
			}
		}
		out.Terms = append(out.Terms, Term{Key: k, Values: vals, Not: not})
	}
	return out, nil
}

// tokenize splits on spaces, keeping "quoted phrases" (and key:"a b") whole.
func tokenize(q string) []string {
	var out []string
	var cur strings.Builder
	inQ := false
	for _, r := range q {
		switch {
		case r == '"':
			inQ = !inQ
		case (r == ' ' || r == '\t' || r == '\n') && !inQ:
			if cur.Len() > 0 {
				out = append(out, cur.String())
				cur.Reset()
			}
		default:
			cur.WriteRune(r)
		}
	}
	if cur.Len() > 0 {
		out = append(out, cur.String())
	}
	return out
}

// Match reports whether an entry passes every term. done tells whether an
// item id is done, for is:waiting (an open depends_on).
func (q Query) Match(e *Entry, done func(project, id string) bool) bool {
	for _, t := range q.Terms {
		if t.matches(e, done) == t.Not {
			return false
		}
	}
	if len(q.Text) > 0 {
		hay := strings.ToLower(strings.Join(append([]string{e.ID, e.Meta.Title, e.Meta.Area, e.Meta.Thread, e.Body}, e.Meta.Tags...), "\n"))
		for _, w := range q.Text {
			if !strings.Contains(hay, w) {
				return false
			}
		}
	}
	return true
}

func (t Term) matches(e *Entry, done func(project, id string) bool) bool {
	m := e.Meta
	any := func(have ...string) bool {
		for _, h := range have {
			if slices.Contains(t.Values, h) {
				return true
			}
		}
		return false
	}
	switch t.Key {
	case "state":
		return any(m.State)
	case "kind":
		return any(m.Kind)
	case "thread":
		return any(m.Thread)
	case "reporter":
		return any(m.Reporter)
	case "project":
		return any(e.Project)
	case "id":
		return any(e.ID)
	case "prefix":
		p, _, _ := splitID(e.ID)
		return any(p)
	case "assignee":
		return any(m.Assignees...)
	case "tag":
		return any(m.Tags...)
	case "roadmap":
		rm := strings.TrimSpace(m.Roadmap)
		for _, v := range t.Values {
			if v == rm || (v == "none" && rm == "") {
				return true
			}
		}
		return false
	case "area":
		for _, v := range t.Values {
			if m.Area == v || strings.HasPrefix(m.Area, v+"/") {
				return true
			}
		}
		return false
	case "is":
		for _, v := range t.Values {
			switch v {
			case "open":
				if e.Open() {
					return true
				}
			case "closed":
				if !e.Open() {
					return true
				}
			case "unassigned":
				if len(m.Assignees) == 0 {
					return true
				}
			case "invalid":
				if e.Invalid != "" {
					return true
				}
			case "waiting":
				if len(e.WaitingOn(done)) > 0 {
					return true
				}
			}
		}
		return false
	}
	return any(e.EnumValues(t.Key)...)
}
