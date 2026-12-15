// Package gitstore is the single git writer for the dittoSPACE data repo
// (spec §2.3, §7). Items are markdown files with YAML front matter. All writes
// are field-level operations checked against the blob sha the caller read
// (base_sha), merged on the server when they touch different fields, and
// batched into one commit when several are queued.
package gitstore

import (
	"bytes"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

// Item is one parsed item file. The front matter is kept as a yaml.Node so
// that unknown keys, key order and comments from manual edits survive a write
// (spec §2.3: unknown keys are kept and shown as "extra").
type Item struct {
	fm   *yaml.Node // mapping node
	Body string     // markdown above "## Log", without surrounding blank lines
	Log  []LogEntry // newest first
}

// LogEntry is one entry of the append-only "## Log" section. Text is the
// entry exactly as written, including any indented comment block.
type LogEntry struct {
	ID   string // "c4"
	Text string // "- c4 · 2026-12-15T10:02:11Z · erin · approved (👍) comment c2"
}

// Meta is the typed view of the front matter that the index needs.
type Meta struct {
	ID        string                         `yaml:"id" firestore:"id"`
	Kind      string                         `yaml:"kind" firestore:"kind"`
	Project   string                         `yaml:"project" firestore:"project"`
	Title     string                         `yaml:"title" firestore:"title"`
	State     string                         `yaml:"state" firestore:"state"`
	Priority  string                         `yaml:"priority" firestore:"priority"` // legacy top-level key; new items use enum_tags.priority (spec §2.12)
	EnumTags  map[string]any                 `yaml:"enum_tags" firestore:"enum_tags"`
	Tags      []string                       `yaml:"tags" firestore:"tags"`
	Thread    string                         `yaml:"thread" firestore:"thread"`
	Needs     string                         `yaml:"needs" firestore:"needs"`
	Rank      string                         `yaml:"rank" firestore:"rank"`
	Area      string                         `yaml:"area" firestore:"area"`
	Goal      string                         `yaml:"goal" firestore:"goal"`
	Roadmap   string                         `yaml:"roadmap" firestore:"roadmap"`
	DoneWhen  string                         `yaml:"done_when" firestore:"done_when"`
	Assignees []string                       `yaml:"assignees" firestore:"assignees"`
	Reporter  string                         `yaml:"reporter" firestore:"reporter"`
	Links     []Link                         `yaml:"links" firestore:"links"`
	Created   string                         `yaml:"created" firestore:"created"`
	Updated   string                         `yaml:"updated" firestore:"updated"`
	Reactions map[string]map[string][]string `yaml:"reactions" firestore:"reactions"`
}

// Link is one entry of the links list.
type Link struct {
	Type  string `yaml:"type" firestore:"type"`
	URL   string `yaml:"url,omitempty" firestore:"url,omitempty"`
	ID    string `yaml:"id,omitempty" firestore:"id,omitempty"` // item links (depends_on)
	Label string `yaml:"label,omitempty" firestore:"label,omitempty"`
}

// KnownKeys is the fixed front matter schema (spec §2.3). Other keys are "extra".
var KnownKeys = []string{"id", "kind", "project", "title", "state", "priority", "enum_tags", "tags", "thread", "needs", "rank", "area", "goal",
	"roadmap", "done_when", "assignees", "reporter", "links", "created", "updated", "legacy", "reactions"}

// ParseError is returned for a file that cannot be read as an item. The index
// shows it as an "invalid item" row instead of failing (review G8).
type ParseError struct{ Msg string }

func (e *ParseError) Error() string { return "invalid item: " + e.Msg }

var (
	logHeading = regexp.MustCompile(`(?m)^## Log[ \t]*$`)
	logEntryRe = regexp.MustCompile(`^- (c\d+) · `)
)

// ParseItem reads an item file.
func ParseItem(src []byte) (*Item, error) {
	s := strings.ReplaceAll(string(src), "\r\n", "\n")
	if !strings.HasPrefix(s, "---\n") {
		return nil, &ParseError{"missing front matter (file must start with ---)"}
	}
	rest := s[4:]
	end := strings.Index(rest, "\n---\n")
	var fmText, after string
	switch {
	case end >= 0:
		fmText, after = rest[:end+1], rest[end+5:]
	case strings.HasSuffix(rest, "\n---"):
		fmText, after = rest[:len(rest)-3], ""
	default:
		return nil, &ParseError{"front matter is not closed with ---"}
	}
	var doc yaml.Node
	if err := yaml.Unmarshal([]byte(fmText), &doc); err != nil {
		return nil, &ParseError{"front matter: " + err.Error()}
	}
	var fm *yaml.Node
	if doc.Kind == yaml.DocumentNode && len(doc.Content) == 1 && doc.Content[0].Kind == yaml.MappingNode {
		fm = doc.Content[0]
	} else if doc.Kind == 0 {
		fm = &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	} else {
		return nil, &ParseError{"front matter must be a YAML mapping"}
	}
	it := &Item{fm: fm}
	var m Meta
	if err := fm.Decode(&m); err != nil {
		return nil, &ParseError{"front matter: " + err.Error()}
	}
	if m.ID == "" {
		return nil, &ParseError{"front matter has no id"}
	}
	body, logText := after, ""
	if loc := logHeading.FindStringIndex(after); loc != nil {
		body, logText = after[:loc[0]], after[loc[1]:]
	}
	it.Body = strings.Trim(body, "\n")
	it.Log = parseLog(logText)
	return it, nil
}

func parseLog(s string) []LogEntry {
	var out []LogEntry
	for _, line := range strings.Split(s, "\n") {
		if m := logEntryRe.FindStringSubmatch(line); m != nil {
			out = append(out, LogEntry{ID: m[1], Text: line})
			continue
		}
		if len(out) > 0 && (strings.HasPrefix(line, " ") || strings.HasPrefix(line, "\t")) {
			out[len(out)-1].Text += "\n" + line
		}
	}
	return out
}

// Render writes the item back as markdown.
func (it *Item) Render() []byte {
	var b bytes.Buffer
	b.WriteString("---\n")
	enc := yaml.NewEncoder(&b)
	enc.SetIndent(2)
	if len(it.fm.Content) > 0 {
		_ = enc.Encode(it.fm)
	}
	_ = enc.Close()
	b.WriteString("---\n")
	if it.Body != "" {
		b.WriteString(it.Body)
		b.WriteString("\n")
	}
	b.WriteString("\n## Log\n")
	for _, e := range it.Log {
		b.WriteString(e.Text)
		b.WriteString("\n")
	}
	return b.Bytes()
}

// Meta decodes the typed front matter.
func (it *Item) Meta() Meta {
	var m Meta
	_ = it.fm.Decode(&m)
	return m
}

// Extra returns front matter keys outside the fixed schema.
func (it *Item) Extra() []string {
	known := map[string]bool{}
	for _, k := range KnownKeys {
		known[k] = true
	}
	var out []string
	for i := 0; i+1 < len(it.fm.Content); i += 2 {
		if k := it.fm.Content[i].Value; !known[k] {
			out = append(out, k)
		}
	}
	return out
}

// FrontMatter returns the front matter as a plain map (for the index doc).
func (it *Item) FrontMatter() map[string]any {
	out := map[string]any{}
	_ = it.fm.Decode(&out)
	return out
}

// field returns the value node of a front matter key, or nil. A dotted key
// ("enum_tags.priority") looks inside a nested mapping, so the merge rule can
// work per enum key.
func (it *Item) field(key string) *yaml.Node {
	n := it.fm
	for _, part := range strings.Split(key, ".") {
		n = mapGet(n, part)
		if n == nil {
			return nil
		}
	}
	return n
}

func mapGet(m *yaml.Node, key string) *yaml.Node {
	if m == nil || m.Kind != yaml.MappingNode {
		return nil
	}
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1]
		}
	}
	return nil
}

// SetIn sets key inside the mapping front matter key parent (creating it),
// or deletes key when value is nil. An emptied mapping is removed.
func (it *Item) SetIn(parent, key string, value any) error {
	pm := mapGet(it.fm, parent)
	if pm == nil || pm.Kind != yaml.MappingNode {
		if value == nil {
			return nil
		}
		if err := it.Set(parent, map[string]any{}); err != nil {
			return err
		}
		pm = mapGet(it.fm, parent)
		pm.Style = 0
	}
	for i := 0; i+1 < len(pm.Content); i += 2 {
		if pm.Content[i].Value != key {
			continue
		}
		if value == nil {
			pm.Content = append(pm.Content[:i], pm.Content[i+2:]...)
			if len(pm.Content) == 0 {
				it.Delete(parent)
			}
			return nil
		}
		var n yaml.Node
		if err := n.Encode(value); err != nil {
			return err
		}
		pm.Content[i+1] = &n
		return nil
	}
	if value == nil {
		return nil
	}
	var n yaml.Node
	if err := n.Encode(value); err != nil {
		return err
	}
	pm.Content = append(pm.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: key}, &n)
	return nil
}

// Delete removes a top-level front matter key.
func (it *Item) Delete(key string) {
	for i := 0; i+1 < len(it.fm.Content); i += 2 {
		if it.fm.Content[i].Value == key {
			it.fm.Content = append(it.fm.Content[:i], it.fm.Content[i+2:]...)
			return
		}
	}
}

// FieldString returns a canonical string for a front matter value, used to
// tell whether a field changed between two versions of an item.
func (it *Item) FieldString(key string) string {
	n := it.field(key)
	if n == nil {
		return ""
	}
	var v any
	if err := n.Decode(&v); err != nil {
		return "!" + err.Error()
	}
	b, _ := yaml.Marshal(v)
	return string(b)
}

func canonical(v any) string {
	b, _ := yaml.Marshal(v)
	return string(b)
}

// Set sets a front matter key, keeping its position, or appends it.
func (it *Item) Set(key string, value any) error {
	var n yaml.Node
	if err := n.Encode(value); err != nil {
		return err
	}
	if cur := it.field(key); cur != nil {
		n.HeadComment, n.LineComment, n.FootComment = cur.HeadComment, cur.LineComment, cur.FootComment
		*cur = n
		return nil
	}
	it.fm.Content = append(it.fm.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: key}, &n)
	return nil
}

// NextLogID returns the next unused log entry id (ids are never reused).
func (it *Item) NextLogID() string {
	max := -1
	for _, e := range it.Log {
		if n, err := strconv.Atoi(strings.TrimPrefix(e.ID, "c")); err == nil && n > max {
			max = n
		}
	}
	return "c" + strconv.Itoa(max+1)
}

// AppendLog adds an entry at the top (the log is newest first) and returns its id.
// A comment body, if any, is written as an indented quote block.
func (it *Item) AppendLog(at time.Time, actor Actor, what, comment string) string {
	id := it.NextLogID()
	text := fmt.Sprintf("- %s · %s · %s · %s", id, at.UTC().Format(time.RFC3339), actor.LogName(), oneLine(what))
	if comment != "" {
		for _, l := range strings.Split(strings.TrimRight(comment, "\n"), "\n") {
			text += "\n  > " + l
		}
	}
	it.Log = append([]LogEntry{{ID: id, Text: text}}, it.Log...)
	return id
}

func oneLine(s string) string { return strings.Join(strings.Fields(s), " ") }

// NewItem makes a fresh item with the fixed keys in schema order.
func NewItem(m Meta, body string) (*Item, error) {
	if m.ID == "" || m.Project == "" {
		return nil, errors.New("new item needs id and project")
	}
	it := &Item{fm: &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}, Body: strings.Trim(body, "\n")}
	if m.Assignees == nil {
		m.Assignees = []string{}
	}
	for _, kv := range []struct {
		k string
		v any
	}{
		{"id", m.ID}, {"kind", m.Kind}, {"project", m.Project}, {"title", m.Title}, {"state", m.State},
		{"priority", m.Priority}, {"enum_tags", m.EnumTags}, {"tags", m.Tags}, {"thread", m.Thread},
		{"needs", m.Needs}, {"rank", m.Rank}, {"area", m.Area}, {"goal", m.Goal}, {"roadmap", m.Roadmap},
		{"done_when", m.DoneWhen}, {"assignees", m.Assignees}, {"reporter", m.Reporter}, {"links", m.Links},
		{"created", m.Created}, {"updated", m.Updated},
	} {
		if empty(kv.v) && kv.k != "assignees" && kv.k != "title" && kv.k != "state" && kv.k != "kind" {
			continue // optional keys are left out when unset
		}
		if err := it.Set(kv.k, kv.v); err != nil {
			return nil, err
		}
	}
	return it, nil
}

func empty(v any) bool {
	switch x := v.(type) {
	case string:
		return x == ""
	case []string:
		return len(x) == 0
	case []Link:
		return len(x) == 0
	case map[string]any:
		return len(x) == 0
	}
	return v == nil
}
