package importer

import (
	"regexp"
	"strings"
)

// The "prose" format is a free-text backlog with no ids or fields, as ktox's
// BACKLOG.md ("## <title> (<date>)" sections) and card-studio's TODO.md
// ("- **<title>.** text" bullets) keep it. Each section or bullet is one
// item. Ids are new: <Key>-<n> in file order (spec §9: ids that do not exist
// get <KEY>-<n>). Nothing says whether an entry is still open, so every item
// is imported as backlog (done when its heading says CLOSED) with the
// general tag "triage" for the project's coordinator to sort.

var (
	proseHeading = regexp.MustCompile(`^## (.+?)\s*$`)
	proseBullet  = regexp.MustCompile(`^- \*\*(.+?)\.?\*\*\.? ?(.*)$`)
	proseDate    = regexp.MustCompile(`\((\d{4}-\d{2}(?:-\d{2})?)(?:[^)]*)\)\s*$`)
)

// ParseProse reads a prose backlog. Rows have Fields "_body" (the text) and,
// where the heading ends in a "(date, ...)" note, "_note" (that note).
func ParseProse(src []byte) []Row {
	lines := strings.Split(strings.ReplaceAll(string(src), "\r\n", "\n"), "\n")
	hasHeadings := false
	for _, l := range lines {
		if proseHeading.MatchString(l) {
			hasHeadings = true
			break
		}
	}
	var rows []Row
	var cur *Row
	var body []string
	flush := func() {
		if cur != nil {
			cur.Fields = append(cur.Fields, Field{Key: "_body", Value: strings.TrimSpace(strings.Join(body, "\n"))})
			rows = append(rows, *cur)
		}
		cur, body = nil, nil
	}
	for i, l := range lines {
		if hasHeadings {
			if m := proseHeading.FindStringSubmatch(l); m != nil {
				flush()
				cur = &Row{Line: i + 1, Title: m[1]}
				continue
			}
			if strings.HasPrefix(l, "# ") {
				flush()
				continue
			}
		} else {
			if m := proseBullet.FindStringSubmatch(l); m != nil {
				flush()
				cur = &Row{Line: i + 1, Title: m[1]}
				body = append(body, m[2])
				continue
			}
			if cur != nil && l != "" && !strings.HasPrefix(l, " ") {
				flush()
				continue
			}
			if cur != nil {
				body = append(body, strings.TrimPrefix(l, "  "))
			}
			continue
		}
		if cur != nil {
			body = append(body, l)
		}
	}
	flush()
	for i := range rows {
		if m := proseDate.FindStringSubmatchIndex(rows[i].Title); m != nil {
			rows[i].Fields = append(rows[i].Fields, Field{Key: "_note", Value: rows[i].Title[m[0]:]})
			rows[i].Title = strings.TrimSpace(rows[i].Title[:m[0]])
		}
	}
	return rows
}

func (m *mapper) mapProse(r Row, b *build) {
	b.fm.Tags = append(b.fm.Tags, "triage")
	b.fm.State = "backlog"
	for _, f := range r.Fields {
		switch f.Key {
		case "_body":
			b.desc = f.Value
		case "_note":
			b.legacy("heading_note", f.Value)
			if strings.Contains(f.Value, "CLOSED") {
				b.fm.State = "done"
			}
		}
	}
}

func (m *mapper) reverseProse(r *Row, fm FrontMatter, desc string) {
	if desc != "" {
		r.Fields = append(r.Fields, Field{Key: "_body", Value: desc})
	}
	if v, ok := fm.Legacy["heading_note"].(string); ok {
		r.Fields = append(r.Fields, Field{Key: "_note", Value: v})
	}
}
