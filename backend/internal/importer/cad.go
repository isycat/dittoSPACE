package importer

import (
	"fmt"
	"regexp"
	"strings"
)

var (
	cadArea      = regexp.MustCompile(`^## ([A-Z][A-Z0-9]*): (.+)$`)
	cadTask      = regexp.MustCompile(`^### ([A-Za-z][A-Za-z0-9-]*) · (.+)$`)
	cadFieldLine = regexp.MustCompile(`^(D\d) · ([A-Za-z]+) · (P\d) · ([a-z-]+) · cheap: (yes|no) · risk: (.*)$`)
	cadBullet    = regexp.MustCompile(`^- \*\*(.+?):?\*\*:? ?(.*)$`)
	cadPlainKey  = regexp.MustCompile(`^([A-Z][A-Za-z ]{1,30}): (.*)$`)
)

// Keys of the field line, in order. They are Row field keys for "cad" rows.
var cadLineKeys = []string{"_D", "_model", "_P", "_status", "_cheap", "_risk"}

// ParseCAD reads a exampleCAD-style backlog. Tasks are the "### <ID> · <title>"
// headings under a "## <PREFIX>: <name>" area heading; other sections
// (how to read, priority, top 10, needs the owner, counts) are not tasks and
// are returned as skipped headings for the report.
func ParseCAD(src []byte) (rows []Row, skipped []string, areaNames map[string]string) {
	lines := strings.Split(strings.ReplaceAll(string(src), "\r\n", "\n"), "\n")
	areaNames = map[string]string{}
	area, sectionName := "", ""
	var cur *Row
	var curField *Field // field taking continuation lines
	flush := func() {
		if cur != nil {
			rows = append(rows, *cur)
		}
		cur, curField = nil, nil
	}
	for i := 0; i < len(lines); i++ {
		l := lines[i]
		if strings.HasPrefix(l, "## ") {
			flush()
			if m := cadArea.FindStringSubmatch(l); m != nil {
				area = strings.ToLower(m[1])
				areaNames[area] = m[2]
			} else {
				area = ""
				sectionName = strings.TrimPrefix(l, "## ")
				skipped = append(skipped, sectionName)
			}
			continue
		}
		if strings.HasPrefix(l, "### ") {
			flush()
			m := cadTask.FindStringSubmatch(l)
			if m == nil || (area == "" && (i+1 >= len(lines) || !cadFieldLine.MatchString(lines[i+1]))) {
				skipped = append(skipped, strings.TrimPrefix(l, "### "))
				continue
			}
			cur = &Row{Line: i + 1, ID: m[1], Title: m[2], Area: area}
			if area == "" {
				cur.Area = strings.ToLower(strings.SplitN(m[1], "-", 2)[0])
				cur.Warnings = append(cur.Warnings, fmt.Sprintf("task is under %q, not an area section; area set from its id prefix", sectionName))
			}
			// The field line follows the heading.
			if i+1 < len(lines) {
				fl := lines[i+1]
				if fm := cadFieldLine.FindStringSubmatch(fl); fm != nil {
					for k, key := range cadLineKeys {
						cur.Fields = append(cur.Fields, Field{Key: key, Value: fm[k+1]})
					}
					i++
				} else if strings.TrimSpace(fl) != "" && !strings.HasPrefix(fl, "- **") {
					cur.Fields = append(cur.Fields, Field{Key: "_fieldline", Value: fl})
					cur.Warnings = append(cur.Warnings, "field line does not match the D·model·P·status·cheap·risk pattern; kept verbatim")
					i++
				} else {
					cur.Warnings = append(cur.Warnings, "no field line")
				}
			}
			continue
		}
		if cur == nil {
			continue
		}
		switch {
		case strings.TrimSpace(l) == "" || l == "---":
			curField = nil
		case strings.HasPrefix(l, "- **"):
			m := cadBullet.FindStringSubmatch(l)
			if m == nil {
				cur.Fields = append(cur.Fields, Field{Key: "_text", Value: l})
				curField = &cur.Fields[len(cur.Fields)-1]
				continue
			}
			cur.Fields = append(cur.Fields, Field{Key: m[1], Value: m[2]})
			curField = &cur.Fields[len(cur.Fields)-1]
		case strings.HasPrefix(l, "  ") && curField != nil:
			curField.Value += "\n" + strings.TrimPrefix(l, "  ")
		default:
			if m := cadPlainKey.FindStringSubmatch(l); m != nil {
				cur.Fields = append(cur.Fields, Field{Key: "_line:" + m[1], Value: m[2]})
			} else {
				cur.Fields = append(cur.Fields, Field{Key: "_text", Value: l})
			}
			curField = &cur.Fields[len(cur.Fields)-1]
		}
	}
	flush()
	// Plain lines continue without indentation (the Complexity line wraps at
	// column 120): fold following _text lines into the preceding plain field.
	for ri := range rows {
		var out []Field
		for _, f := range rows[ri].Fields {
			if f.Key == "_text" && len(out) > 0 && strings.HasPrefix(out[len(out)-1].Key, "_line:") {
				out[len(out)-1].Value += "\n" + f.Value
				continue
			}
			out = append(out, f)
		}
		rows[ri].Fields = out
		for _, f := range out {
			if f.Key == "_text" {
				rows[ri].Warnings = append(rows[ri].Warnings, fmt.Sprintf("loose text kept under Imported notes: %.60q", f.Value))
			}
		}
	}
	return rows, skipped, areaNames
}
