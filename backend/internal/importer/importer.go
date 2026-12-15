package importer

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Options says what to import and how to name things.
type Options struct {
	Project  string    // dittoSPACE project key, e.g. "examplecad"
	Format   string    // "cad", "yaml" or "" (detect)
	Repo     string    // "example/exampleCAD", for links
	Ref      string    // commit the backlog was read at (links point at it)
	Path     string    // path of the backlog in Repo, default docs/backlog.md
	Tree     []string  // every file path in Repo at Ref, to resolve code links
	Now      time.Time // created/updated and log time
	Actor    string    // who imports, default "erin"
	Renumber bool      // spec §9 R23: give non-numeric ids new <PREFIX>-<n> numbers
}

// Output is one item file.
type Output struct {
	ID   string
	Path string // items/<project>/<ID>.md
	Data []byte
}

// Result is a dry run: item files and the report. Nothing is written.
type Result struct {
	Items  []Output
	Report Report
}

// Detect guesses the format from the file.
func Detect(src []byte) string {
	if bytes.Contains(src, []byte("```yaml\n- id:")) || bytes.Contains(src, []byte("```yaml\r\n- id:")) {
		return "yaml"
	}
	return "cad"
}

var (
	numericID = regexp.MustCompile(`^([A-Z][A-Z0-9]*)-(\d+)$`)
	safeID    = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9-]*$`)
	idToken   = regexp.MustCompile(`[A-Z][A-Z0-9]*(?:-[A-Za-z0-9]+)+`)
	shaToken  = regexp.MustCompile(`\b[0-9a-f]{7,40}\b`)
	pathToken = regexp.MustCompile(`[A-Za-z0-9_.\-/]*[A-Za-z0-9_\-]\.[A-Za-z][A-Za-z0-9]{0,9}\b|[A-Za-z0-9_.\-]+(?:/[A-Za-z0-9_.\-]+)+`)
	firstWord = regexp.MustCompile(`^([a-z][a-z-]*[a-z])`)
)

type statusMap struct {
	State, Waiting, Delivery string
	Verify                   bool
}

// Statuses maps a legacy status word to a state (spec §9 table). The full
// raw status is always kept in legacy.status.
var Statuses = map[string]statusMap{
	"open":          {State: "backlog"},
	"todo":          {State: "backlog"},
	"queued":        {State: "ready"},
	"in-progress":   {State: "in_progress"},
	"check":         {State: "review", Verify: true},
	"owner":         {State: "blocked", Waiting: "owner"},
	"blocked":       {State: "blocked"},
	"blocked-owner": {State: "blocked", Waiting: "owner"},
	"done":          {State: "done"},
	"dropped":       {State: "dropped"},
	"pushed":        {State: "review", Delivery: "pushed"},
	"landed":        {State: "review", Delivery: "landed"},
	"built":         {State: "review", Delivery: "built"},
}

// Import maps one backlog. It never fails on a bad row: the row is imported
// as far as it can be and the report says what happened.
func Import(src []byte, o Options) (*Result, error) {
	if o.Path == "" {
		o.Path = "docs/backlog.md"
	}
	if o.Actor == "" {
		o.Actor = "erin"
	}
	if o.Format == "" {
		o.Format = Detect(src)
	}
	sum := sha256.Sum256(src)
	rep := Report{
		Project: o.Project, Format: o.Format,
		Source:  Source{Repo: o.Repo, Path: o.Path, Ref: o.Ref, Bytes: len(src), SHA256: hex.EncodeToString(sum[:])},
		ByState: map[string]int{}, ByPriority: map[string]int{}, ByModel: map[string]int{}, ByDifficulty: map[string]int{},
		IDPrefixes: map[string]int{}, Sections: map[string]int{}, UnmappedEnum: map[string]map[string]int{},
	}
	var rows []Row
	switch o.Format {
	case "cad":
		var areas map[string]string
		rows, rep.SkippedHeadings, areas = ParseCAD(src)
		rep.Areas = areas
	case "yaml":
		var be *BlockError
		var err error
		rows, be, err = ParseYAMLBlock(src)
		if err != nil {
			return nil, err
		}
		if be != nil {
			rep.BlockError = fmt.Sprintf("line %d: %s", be.Line, be.Msg)
		}
	default:
		return nil, fmt.Errorf("unknown format %q", o.Format)
	}
	rep.Rows = len(rows)

	m := &mapper{o: o, rep: &rep, ids: map[string]string{}}
	m.tree = newTree(o.Tree)
	// Ids first: duplicates, renumbering, and the set deps are resolved in.
	maxN := map[string]int{}
	for _, r := range rows {
		if mm := numericID.FindStringSubmatch(r.ID); mm != nil {
			n, _ := strconv.Atoi(mm[2])
			maxN[mm[1]] = max(maxN[mm[1]], n)
		}
	}
	seen := map[string]bool{}
	var keep []Row
	for _, r := range rows {
		if r.ID == "" || !safeID.MatchString(r.ID) {
			rep.Skipped = append(rep.Skipped, Note{ID: r.ID, Line: r.Line, Msg: "id missing or not usable as a file name; row not imported"})
			continue
		}
		if seen[r.ID] {
			rep.Skipped = append(rep.Skipped, Note{ID: r.ID, Line: r.Line, Msg: "duplicate id; the first row with this id was imported, this one was not"})
			continue
		}
		seen[r.ID] = true
		newID := r.ID
		if !numericID.MatchString(r.ID) {
			rep.NonNumericIDs++
			if o.Renumber {
				p := strings.ToUpper(strings.SplitN(r.ID, "-", 2)[0])
				maxN[p]++
				newID = fmt.Sprintf("%s-%d", p, maxN[p])
				if rep.Renumbered == nil {
					rep.Renumbered = map[string]string{}
				}
				rep.Renumbered[r.ID] = newID
			}
		}
		m.ids[r.ID] = newID
		keep = append(keep, r)
	}

	res := &Result{}
	m.ranks = evenRanks(len(keep))
	for i, r := range keep {
		out, back := m.mapRow(r, i)
		res.Items = append(res.Items, out)
		rep.checkRoundTrip(r, back)
	}
	rep.Items = len(res.Items)
	rep.finish()
	res.Report = rep
	return res, nil
}

type mapper struct {
	o     Options
	rep   *Report
	ids   map[string]string // legacy id → dittoSPACE id
	tree  *tree
	ranks []string // evenRanks, file order
}

type section struct{ Heading, Text string }

type build struct {
	fm       FrontMatter
	desc     string
	sections []section
	logs     []string // what, oldest first
	plain    []string
	verify   bool
}

func (b *build) legacy(k string, v any) {
	if b.fm.Legacy == nil {
		b.fm.Legacy = map[string]any{}
	}
	b.fm.Legacy[k] = v
}

// reservedSuffix marks a legacy key whose name is a heading the item format
// owns ("Log"), so the section does not end the body early.
const reservedSuffix = " (imported)"

func (b *build) section(h, t string) {
	if h == "Log" || strings.HasSuffix(h, reservedSuffix) {
		h += reservedSuffix
	}
	b.sections = append(b.sections, section{h, t})
}

func (m *mapper) mapRow(r Row, i int) (Output, Row) {
	o := m.o
	b := &build{}
	id := m.ids[r.ID]
	b.fm = FrontMatter{
		ID: id, Kind: "task", Project: o.Project, Title: strings.TrimSpace(r.Title), Area: r.Area,
		Rank: m.ranks[i], Assignees: []string{}, Reporter: o.Actor,
		Created: o.Now.UTC().Format(time.RFC3339), Updated: o.Now.UTC().Format(time.RFC3339),
	}
	if id != r.ID {
		b.legacy("id", r.ID)
	}
	if mm := regexp.MustCompile(`^([A-Za-z][A-Za-z0-9]*)`).FindStringSubmatch(id); mm != nil {
		m.rep.IDPrefixes[mm[1]]++
	}
	warn := func(msg string) { m.rep.Warnings = append(m.rep.Warnings, Note{ID: r.ID, Line: r.Line, Msg: msg}) }
	for _, w := range r.Warnings {
		warn(w)
	}
	if r.Lenient {
		m.rep.Lenient = append(m.rep.Lenient, Note{ID: r.ID, Line: r.Line, Msg: r.StrictErr})
	}
	if o.Format == "cad" {
		m.mapCAD(r, b, warn)
	} else {
		m.mapYAML(r, b, warn)
	}
	if b.fm.Title == "" {
		warn("row has no title")
	}
	if b.verify {
		b.fm.Tags = append(b.fm.Tags, "verify")
	}
	if len(b.plain) > 0 {
		b.legacy("plain_lines", b.plain)
	}

	// Body.
	var body strings.Builder
	if b.desc != "" {
		body.WriteString(strings.TrimSpace(b.desc))
		body.WriteString("\n")
	}
	for _, s := range b.sections {
		m.rep.Sections[s.Heading]++
		if body.Len() > 0 {
			body.WriteString("\n")
		}
		fmt.Fprintf(&body, "## %s\n\n%s\n", s.Heading, strings.TrimSpace(s.Text))
	}
	data := m.render(b, body.String(), r)
	it, err := gitstore.ParseItem(data)
	if err != nil {
		warn("written item does not load: " + err.Error())
	}
	back := m.reverse(data, it)

	st := b.fm.State
	m.rep.ByState[st]++
	m.rep.ByPriority[orNone(b.fm.EnumTags.Priority)]++
	m.rep.ByModel[orNone(b.fm.EnumTags.Model)]++
	m.rep.ByDifficulty[orNone(b.fm.EnumTags.Difficulty)]++
	return Output{ID: id, Path: "items/" + o.Project + "/" + id + ".md", Data: data}, back
}

func orNone(s string) string {
	if s == "" {
		return "(none)"
	}
	return s
}

func (m *mapper) render(b *build, body string, r Row) []byte {
	var buf bytes.Buffer
	buf.WriteString("---\n")
	enc := yaml.NewEncoder(&buf)
	enc.SetIndent(2)
	_ = enc.Encode(b.fm)
	_ = enc.Close()
	buf.WriteString("---\n")
	buf.WriteString(body)
	buf.WriteString("\n## Log\n")
	at := m.o.Now.UTC().Format(time.RFC3339)
	ref := m.o.Ref
	if len(ref) > 12 {
		ref = ref[:12]
	}
	logs := append([]string{fmt.Sprintf("imported from %s %s@%s line %d", m.o.Repo, m.o.Path, ref, r.Line)}, b.logs...)
	for n := len(logs) - 1; n >= 0; n-- {
		fmt.Fprintf(&buf, "- c%d · %s · %s · %s\n", n, at, m.o.Actor, strings.Join(strings.Fields(logs[n]), " "))
	}
	return buf.Bytes()
}

// status applies a legacy status. The raw text always goes to legacy.status.
func (m *mapper) status(b *build, raw string, warn func(string)) {
	b.legacy("status", raw)
	w := statusWord(raw)
	sm, ok := Statuses[w]
	if !ok {
		b.fm.State = "backlog"
		warn(fmt.Sprintf("unknown status %q; imported as backlog", raw))
		m.rep.unmapped("status", raw)
		return
	}
	b.fm.State = sm.State
	b.fm.EnumTags.Waiting = sm.Waiting
	b.fm.EnumTags.Delivery = sm.Delivery
	b.verify = sm.Verify
	if strings.TrimSpace(raw) != w {
		b.logs = append(b.logs, "imported status: "+raw)
	}
}

func (m *mapper) enum(key, raw string, b *build, set func(string)) {
	if inEnum(key, raw) {
		set(raw)
		return
	}
	b.legacy(key, raw)
	m.rep.unmapped(key, raw)
}

// commits links every commit hash in text. A hash needs a digit and a letter
// unless the field holds commits only (digitsOK), where YAML may have read
// 1234567 as a number.
func (m *mapper) commits(text string, b *build, digitsOK bool) {
	for _, sha := range shaToken.FindAllString(text, -1) {
		if !strings.ContainsAny(sha, "0123456789") || (!digitsOK && !strings.ContainsAny(sha, "abcdef")) {
			continue
		}
		dup := false
		for _, l := range b.fm.Links {
			if l.Type == "commit" && strings.HasSuffix(l.URL, "/"+sha) {
				dup = true
			}
		}
		if dup {
			continue
		}
		b.fm.Links = append(b.fm.Links, Link{Type: "commit", URL: "https://github.com/" + m.o.Repo + "/commit/" + sha, Label: sha})
		b.logs = append(b.logs, "landed "+sha)
		m.rep.CommitLinks++
	}
}

func (m *mapper) codeLinks(text string, b *build) {
	n := 0
	for _, l := range b.fm.Links {
		if l.Type == "code" {
			n++
		}
	}
	for _, tok := range pathToken.FindAllString(text, -1) {
		tok = strings.Trim(tok, "./")
		if tok == "" || n >= 12 {
			continue
		}
		p, ok := m.tree.resolve(tok)
		if !ok {
			m.rep.CodeUnresolved++
			continue
		}
		dup := false
		for _, l := range b.fm.Links {
			if l.Type == "code" && l.Label == p {
				dup = true
			}
		}
		if dup {
			continue
		}
		b.fm.Links = append(b.fm.Links, Link{Type: "code", URL: "https://github.com/" + m.o.Repo + "/blob/" + m.o.Ref + "/" + p, Label: p})
		m.rep.CodeResolved++
		n++
	}
}

func (m *mapper) deps(f Field, b *build, rowID string) {
	if f.IsSeq {
		b.legacy("deps", f.List)
	} else {
		b.legacy("deps", f.Value)
	}
	text := f.Value
	if f.IsSeq {
		text = strings.Join(f.List, ", ")
	}
	if norm(text) == "" || strings.EqualFold(norm(text), "none") {
		return
	}
	for _, tok := range idToken.FindAllString(text, -1) {
		id, ok := m.ids[tok]
		if !ok {
			m.rep.DepsUnresolved = append(m.rep.DepsUnresolved, Note{ID: rowID, Msg: tok})
			continue
		}
		dup := false
		for _, l := range b.fm.Links {
			if l.Type == "depends_on" && l.ID == id {
				dup = true
			}
		}
		if !dup {
			b.fm.Links = append(b.fm.Links, Link{Type: "depends_on", ID: id})
			m.rep.DepLinks++
		}
	}
}

// ---- YAML rows (exampleCODE, examplemesh) ----

func capFirst(s string) string {
	if s == "" {
		return s
	}
	return strings.ToUpper(s[:1]) + s[1:]
}

func lowFirst(s string) string {
	if s == "" {
		return s
	}
	return strings.ToLower(s[:1]) + s[1:]
}

func (m *mapper) mapYAML(r Row, b *build, warn func(string)) {
	for _, f := range r.Fields {
		v := f.Value
		switch f.Key {
		case "id", "title", "area":
			continue
		case "status":
			m.status(b, v, warn)
			continue
		case "owner":
			if b.fm.Thread == "" && b.fm.Legacy["owner"] == nil {
				if strings.EqualFold(norm(v), "unassigned") || norm(v) == "" {
					b.legacy("owner", v)
				} else {
					b.fm.Thread = v
				}
				continue
			}
		case "priority":
			if b.fm.EnumTags.Priority == "" {
				m.enum("priority", v, b, func(s string) { b.fm.EnumTags.Priority = s })
				continue
			}
		case "difficulty":
			if b.fm.EnumTags.Difficulty == "" {
				if regexp.MustCompile(`^[1-5]$`).MatchString(v) {
					b.fm.EnumTags.Difficulty = "D" + v
				} else {
					b.legacy("difficulty", v)
					m.rep.unmapped("difficulty", v)
				}
				continue
			}
		case "model":
			if b.fm.EnumTags.Model == "" {
				m.model(v, b, strings.ToLower)
				continue
			}
		case "deps":
			if b.fm.Legacy["deps"] == nil {
				m.deps(f, b, r.ID)
				continue
			}
		case "accept":
			if b.fm.DoneWhen == "" {
				b.fm.DoneWhen = v
				continue
			}
		case "roadmap":
			if b.fm.Roadmap == "" {
				b.fm.Roadmap = v
				continue
			}
		case "needs", "blocked":
			if b.fm.Needs == "" {
				b.fm.Needs = v
				if f.Key == "blocked" {
					b.legacy("needs_key", "blocked")
				}
				continue
			}
		case "kind":
			if b.fm.Legacy["kind_set"] == nil && contains(Kinds, v) {
				b.fm.Kind = v
				b.legacy("kind_set", true)
				continue
			}
		case "waiting":
			if b.fm.EnumTags.Waiting == "" && inEnum("waiting", v) {
				b.fm.EnumTags.Waiting = v
				b.legacy("waiting_set", true)
				continue
			}
		case "files":
			m.codeLinks(v, b)
		case "commit", "landed":
			m.commits(v, b, f.Key == "commit")
		}
		if f.IsSeq {
			b.section(capFirst(f.Key), "- "+strings.Join(f.List, "\n- "))
			b.legacy("list_"+f.Key, true)
			continue
		}
		b.section(capFirst(f.Key), v)
	}
	if b.fm.State == "" {
		b.fm.State = "backlog"
		warn("no status; imported as backlog")
	}
}

func (m *mapper) model(v string, b *build, fold func(string) string) {
	l := strings.ToLower(v)
	if !inEnum("model", l) {
		b.legacy("model", v)
		m.rep.unmapped("model", v)
		return
	}
	b.fm.EnumTags.Model = l
	if fold(l) != v {
		b.legacy("model", v)
	}
}

func contains(xs []string, v string) bool {
	for _, x := range xs {
		if x == v {
			return true
		}
	}
	return false
}

// ---- exampleCAD rows ----

func titleCase(s string) string { return capFirst(s) }

func (m *mapper) mapCAD(r Row, b *build, warn func(string)) {
	if r.Area == "br" {
		b.fm.Kind = "bug"
	}
	for _, f := range r.Fields {
		v := f.Value
		switch f.Key {
		case "_D":
			m.enum("difficulty", v, b, func(s string) { b.fm.EnumTags.Difficulty = s })
			continue
		case "_model":
			m.model(v, b, titleCase)
			continue
		case "_P":
			m.enum("priority", v, b, func(s string) { b.fm.EnumTags.Priority = s })
			continue
		case "_status":
			m.status(b, v, warn)
			continue
		case "_cheap":
			m.enum("cheap", v, b, func(s string) { b.fm.EnumTags.Cheap = s })
			continue
		case "_risk":
			var known []string
			for _, t := range strings.Split(v, ",") {
				t = strings.TrimSpace(t)
				if inEnum("risk", t) {
					known = append(known, t)
				} else if t != "" {
					m.rep.unmapped("risk", t)
				}
			}
			b.fm.EnumTags.Risk = known
			if strings.Join(known, ", ") != v {
				b.legacy("risk", v)
			}
			continue
		case "_fieldline":
			b.legacy("fieldline", v)
			b.fm.State = "backlog"
			continue
		case "Roadmap":
			if b.fm.Roadmap == "" {
				b.fm.Roadmap = norm(v)
				continue
			}
		case "Thread":
			if b.fm.Thread == "" {
				t := strings.TrimSpace(v)
				if q := regexp.MustCompile(`^"([^"]*)"$`).FindStringSubmatch(t); q != nil {
					b.fm.Thread = q[1]
				} else {
					b.fm.Thread = t
					b.legacy("thread_unquoted", true)
				}
				continue
			}
		case "Done when":
			if b.fm.DoneWhen == "" {
				b.fm.DoneWhen = norm(v)
				continue
			}
		case "Goal":
			if b.desc == "" {
				b.desc = v
				continue
			}
		case "_text":
			b.section("Imported notes", v)
			continue
		case "Where":
			m.codeLinks(v, b)
		}
		if strings.HasPrefix(f.Key, "_line:") {
			k := strings.TrimPrefix(f.Key, "_line:")
			b.plain = append(b.plain, k)
			b.section(k, v)
			continue
		}
		if strings.HasPrefix(f.Key, "Landed") || strings.HasPrefix(f.Key, "Closed") || (strings.HasPrefix(f.Key, "Done") && f.Key != "Done when") {
			m.commits(v, b, false)
		}
		b.section(f.Key, v)
	}
	if b.fm.State == "" {
		b.fm.State = "backlog"
		warn("no status; imported as backlog")
	}
}

// ---- reverse: item file back to a legacy row ----

var headingRe = regexp.MustCompile(`(?m)^## (.+)$`)

func (m *mapper) reverse(data []byte, it *gitstore.Item) Row {
	var r Row
	if it == nil {
		return r
	}
	var fm FrontMatter
	raw, _ := yaml.Marshal(it.FrontMatter())
	_ = yaml.Unmarshal(raw, &fm)
	lg := func(k string) (any, bool) { v, ok := fm.Legacy[k]; return v, ok }
	lgs := func(k string) string { v, _ := fm.Legacy[k].(string); return v }
	add := func(k, v string) { r.Fields = append(r.Fields, Field{Key: k, Value: v}) }

	r.ID = fm.ID
	if v := lgs("id"); v != "" {
		r.ID = v
	}
	r.Title, r.Area = fm.Title, fm.Area

	// Body sections.
	body := it.Body
	locs := headingRe.FindAllStringSubmatchIndex(body, -1)
	desc := body
	var secs []section
	if len(locs) > 0 {
		desc = body[:locs[0][0]]
		for n, l := range locs {
			end := len(body)
			if n+1 < len(locs) {
				end = locs[n+1][0]
			}
			h := body[l[2]:l[3]]
			if strings.HasSuffix(h, reservedSuffix) {
				h = strings.TrimSuffix(h, reservedSuffix)
			}
			secs = append(secs, section{h, strings.TrimSpace(body[l[1]:end])})
		}
	}
	desc = strings.TrimSpace(desc)

	if m.o.Format == "cad" {
		if v, ok := lg("fieldline"); ok {
			add("_fieldline", fmt.Sprint(v))
		} else {
			d := fm.EnumTags.Difficulty
			if v := lgs("difficulty"); v != "" {
				d = v
			}
			mo := titleCase(fm.EnumTags.Model)
			if v := lgs("model"); v != "" {
				mo = v
			}
			p := fm.EnumTags.Priority
			if v := lgs("priority"); v != "" {
				p = v
			}
			ch := fm.EnumTags.Cheap
			if v := lgs("cheap"); v != "" {
				ch = v
			}
			rk := strings.Join(fm.EnumTags.Risk, ", ")
			if v, ok := lg("risk"); ok {
				rk = fmt.Sprint(v)
			}
			add("_D", d)
			add("_model", mo)
			add("_P", p)
			add("_status", lgs("status"))
			add("_cheap", ch)
			add("_risk", rk)
		}
		if fm.Roadmap != "" {
			add("Roadmap", fm.Roadmap)
		}
		if fm.Thread != "" {
			if _, ok := lg("thread_unquoted"); ok {
				add("Thread", fm.Thread)
			} else {
				add("Thread", `"`+fm.Thread+`"`)
			}
		}
		if fm.DoneWhen != "" {
			add("Done when", fm.DoneWhen)
		}
		if desc != "" {
			add("Goal", desc)
		}
		plain := map[string]bool{}
		if v, ok := fm.Legacy["plain_lines"].([]any); ok {
			for _, x := range v {
				plain[fmt.Sprint(x)] = true
			}
		}
		for _, s := range secs {
			switch {
			case s.Heading == "Imported notes":
				add("_text", s.Text)
			case plain[s.Heading]:
				add("_line:"+s.Heading, s.Text)
			default:
				add(s.Heading, s.Text)
			}
		}
		return r
	}

	add("id", r.ID)
	add("title", fm.Title)
	if fm.Area != "" {
		add("area", fm.Area)
	}
	if v, ok := lg("status"); ok {
		add("status", fmt.Sprint(v))
	}
	if fm.Thread != "" {
		add("owner", fm.Thread)
	} else if v, ok := lg("owner"); ok {
		add("owner", fmt.Sprint(v))
	}
	if v := lgs("priority"); v != "" {
		add("priority", v)
	} else if fm.EnumTags.Priority != "" {
		add("priority", fm.EnumTags.Priority)
	}
	if v := lgs("difficulty"); v != "" {
		add("difficulty", v)
	} else if fm.EnumTags.Difficulty != "" {
		add("difficulty", strings.TrimPrefix(fm.EnumTags.Difficulty, "D"))
	}
	if v := lgs("model"); v != "" {
		add("model", v)
	} else if fm.EnumTags.Model != "" {
		add("model", fm.EnumTags.Model)
	}
	if v, ok := lg("deps"); ok {
		if l, isList := v.([]any); isList {
			var s []string
			for _, x := range l {
				s = append(s, fmt.Sprint(x))
			}
			r.Fields = append(r.Fields, Field{Key: "deps", IsSeq: true, List: s})
		} else {
			add("deps", fmt.Sprint(v))
		}
	}
	if fm.DoneWhen != "" {
		add("accept", fm.DoneWhen)
	}
	if fm.Roadmap != "" {
		add("roadmap", fm.Roadmap)
	}
	if fm.Needs != "" {
		k := "needs"
		if v := lgs("needs_key"); v != "" {
			k = v
		}
		add(k, fm.Needs)
	}
	if _, ok := lg("kind_set"); ok {
		add("kind", fm.Kind)
	}
	if _, ok := lg("waiting_set"); ok {
		add("waiting", fm.EnumTags.Waiting)
	}
	if desc != "" {
		add("_desc", desc)
	}
	for _, s := range secs {
		k := lowFirst(s.Heading)
		if _, ok := lg("list_" + k); ok {
			var items []string
			for _, l := range strings.Split(s.Text, "\n") {
				items = append(items, strings.TrimPrefix(strings.TrimSpace(l), "- "))
			}
			r.Fields = append(r.Fields, Field{Key: k, IsSeq: true, List: items})
			continue
		}
		add(k, s.Text)
	}
	return r
}

// ---- code path resolution ----

type tree struct {
	all  map[string]bool
	list []string
	base map[string][]string
}

func newTree(paths []string) *tree {
	t := &tree{all: map[string]bool{}, base: map[string][]string{}}
	for _, p := range paths {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		t.all[p] = true
		t.list = append(t.list, p)
		b := p[strings.LastIndex(p, "/")+1:]
		t.base[b] = append(t.base[b], p)
	}
	sort.Strings(t.list)
	return t
}

// resolve finds the one repo path a token names: the exact path, a unique
// path ending in "/<token>", or a unique file of that base name.
func (t *tree) resolve(tok string) (string, bool) {
	if len(t.list) == 0 {
		return "", false
	}
	if t.all[tok] {
		return tok, true
	}
	if strings.Contains(tok, "/") {
		var hit string
		for _, p := range t.list {
			if strings.HasSuffix(p, "/"+tok) {
				if hit != "" {
					return "", false
				}
				hit = p
			}
		}
		return hit, hit != ""
	}
	if c := t.base[tok]; len(c) == 1 {
		return c[0], true
	}
	return "", false
}

// statusWord picks the status out of a legacy status: the text before any
// "(" or ",", lower case, spaces as hyphens ("in progress" → "in-progress");
// else its first word ("built (511e43e, ...)" → "built").
func statusWord(raw string) string {
	s := strings.ToLower(strings.TrimSpace(raw))
	if i := strings.IndexAny(s, "(,:;"); i >= 0 {
		s = s[:i]
	}
	s = strings.Join(strings.Fields(s), "-")
	if _, ok := Statuses[s]; ok {
		return s
	}
	return firstWord.FindString(strings.ToLower(strings.TrimSpace(raw)))
}

// evenRanks gives n ranks in file order in the backlog engine's rank alphabet
// (0-9a-z, compared as plain strings), all the same width and evenly spaced,
// so a later drag can put an item between any two with a short rank.
// (backlog.InitialRanks steps towards "z" and reaches 100 characters by the
// 600th item.)
func evenRanks(n int) []string {
	const digits = "0123456789abcdefghijklmnopqrstuvwxyz"
	width, space := 1, 36
	for space < 8*(n+1) {
		width++
		space *= 36
	}
	out := make([]string, n)
	for i := range out {
		v := (i + 1) * space / (n + 1)
		b := make([]byte, width)
		for k := width - 1; k >= 0; k-- {
			b[k] = digits[v%36]
			v /= 36
		}
		out[i] = string(b)
	}
	return out
}
