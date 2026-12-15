package importer

import (
	"fmt"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

var (
	rowStart = regexp.MustCompile(`(?m)^- `)
	keyLine  = regexp.MustCompile(`^(?:- |  )([A-Za-z_][A-Za-z0-9_-]*):(?: (.*))?$`)
)

// BlockError says the YAML block as a whole does not parse, which is what
// hides every row from the legacy page today (exampleCODE, spec §2.12).
type BlockError struct {
	Line int // line in the source file
	Msg  string
}

// ParseYAMLBlock reads a exampleCODE/examplemesh-style backlog: the first
// ```yaml fence after "## Tasks" (or the first ```yaml fence) holding a list
// of mappings. The block is first parsed as a whole; if that fails, each row
// is parsed alone, and a row that still fails is read line by line
// (lenientRow) and flagged, so one bad row never hides the others.
func ParseYAMLBlock(src []byte) (rows []Row, blockErr *BlockError, err error) {
	s := strings.ReplaceAll(string(src), "\r\n", "\n")
	start := strings.Index(s, "## Tasks")
	if start < 0 {
		start = 0
	}
	open := strings.Index(s[start:], "```yaml\n")
	if open < 0 {
		return nil, nil, fmt.Errorf("no ```yaml block found")
	}
	open += start + len("```yaml\n")
	closeAt := strings.Index(s[open:], "\n```")
	if closeAt < 0 {
		return nil, nil, fmt.Errorf("```yaml block is not closed")
	}
	block := s[open : open+closeAt+1]
	firstLine := strings.Count(s[:open], "\n") + 1

	var whole yaml.Node
	if e := yaml.Unmarshal([]byte(block), &whole); e != nil {
		blockErr = &BlockError{Msg: e.Error()}
		if m := regexp.MustCompile(`line (\d+)`).FindStringSubmatch(e.Error()); m != nil {
			var n int
			fmt.Sscan(m[1], &n)
			blockErr.Line = firstLine + n - 1
		}
	}

	idx := rowStart.FindAllStringIndex(block, -1)
	for n, ix := range idx {
		end := len(block)
		if n+1 < len(idx) {
			end = idx[n+1][0]
		}
		text := block[ix[0]:end]
		line := firstLine + strings.Count(block[:ix[0]], "\n")
		var doc yaml.Node
		var row Row
		if e := yaml.Unmarshal([]byte(text), &doc); e == nil && doc.Kind == yaml.DocumentNode &&
			doc.Content[0].Kind == yaml.SequenceNode && len(doc.Content[0].Content) == 1 &&
			doc.Content[0].Content[0].Kind == yaml.MappingNode {
			row = rowFromNode(doc.Content[0].Content[0])
		} else {
			row = lenientRow(text)
			row.Lenient = true
			if e != nil {
				row.StrictErr = e.Error()
			} else {
				row.StrictErr = "row is not a single mapping"
			}
		}
		row.Line = line
		if row.Lenient {
			if m := regexp.MustCompile(`line (\d+)`).FindStringSubmatch(row.StrictErr); m != nil {
				var n int
				fmt.Sscan(m[1], &n)
				row.StrictErr = fmt.Sprintf("file line %d: %s", line+n-1, row.StrictErr)
			}
		}
		row.ID, row.Title, row.Area = row.str("id"), row.str("title"), row.str("area")
		rows = append(rows, row)
	}
	return rows, blockErr, nil
}

func rowFromNode(m *yaml.Node) Row {
	var r Row
	seen := map[string]bool{}
	for i := 0; i+1 < len(m.Content); i += 2 {
		k, v := m.Content[i].Value, m.Content[i+1]
		if seen[k] {
			r.Warnings = append(r.Warnings, fmt.Sprintf("key %q appears twice; the second value is kept as a body section", k))
		}
		seen[k] = true
		f := Field{Key: k}
		switch v.Kind {
		case yaml.SequenceNode:
			f.IsSeq = true
			for _, c := range v.Content {
				f.List = append(f.List, c.Value)
			}
		case yaml.ScalarNode:
			f.Value = v.Value // literal text, so commit 1234567 stays a string
		default:
			b, _ := yaml.Marshal(v)
			f.Value = strings.TrimSpace(string(b))
		}
		r.Fields = append(r.Fields, f)
	}
	return r
}

// lenientRow reads a row that YAML refuses, line by line: "  key: value"
// starts a field, deeper-indented lines continue it (folded with a space, as
// YAML folds them), "  - x" lines under an empty value make a list. Quoted
// values lose their outer quotes and ” becomes '. A repeated key keeps the
// first value and warns.
func lenientRow(text string) Row {
	var r Row
	seen := map[string]int{}
	var cur *Field
	for _, l := range strings.Split(strings.TrimRight(text, "\n"), "\n") {
		if m := keyLine.FindStringSubmatch(l); m != nil {
			if j, dup := seen[m[1]]; dup {
				prev := r.Fields[j].Value
				if norm(unquote(m[2])) != norm(prev) {
					r.Warnings = append(r.Warnings, fmt.Sprintf("key %q repeated with a different value; first kept, second: %q", m[1], unquote(m[2])))
				} else {
					r.Warnings = append(r.Warnings, fmt.Sprintf("key %q repeated with the same value; one kept", m[1]))
				}
				cur = nil
				continue
			}
			seen[m[1]] = len(r.Fields)
			r.Fields = append(r.Fields, Field{Key: m[1], Value: m[2]})
			cur = &r.Fields[len(r.Fields)-1]
			continue
		}
		if cur == nil {
			continue
		}
		t := strings.TrimSpace(l)
		if strings.HasPrefix(l, "  - ") && cur.Value == "" {
			cur.IsSeq = true
			cur.List = append(cur.List, unquote(strings.TrimPrefix(t, "- ")))
			continue
		}
		if t != "" {
			cur.Value += " " + t
		}
	}
	for i := range r.Fields {
		if !r.Fields[i].IsSeq {
			r.Fields[i].Value = unquote(strings.TrimSpace(r.Fields[i].Value))
		}
	}
	return r
}

func unquote(v string) string {
	v = strings.TrimSpace(v)
	if len(v) >= 1 && v[0] == '\'' {
		v = strings.TrimSuffix(v[1:], "'")
		return strings.ReplaceAll(v, "''", "'")
	}
	if len(v) >= 1 && v[0] == '"' {
		v = strings.TrimSuffix(v[1:], `"`)
		return strings.NewReplacer(`\"`, `"`, `\\`, `\`).Replace(v)
	}
	return v
}
