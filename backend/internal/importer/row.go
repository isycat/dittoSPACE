// Package importer turns the legacy backlogs the ditto projects keep today
// into dittoSPACE item files (spec §2.12, §9).
//
// Two formats exist:
//   - "cad": exampleCAD docs/backlog.md, one "### <ID> · <title>" heading per
//     task, a field line "D<n> · <model> · P<n> · <status> · cheap: yes|no ·
//     risk: <tags>" and bold-key bullets.
//   - "yaml": exampleCODE and examplemesh docs/backlog.md, one fenced YAML block
//     holding a list of rows.
//
// Each format is first read into Rows (the legacy record, key by key, as
// written), then mapped to items. The mapping is checked by rendering each
// item file, reading it back and turning it into a Row again: any field that
// does not come back the same is reported (spec §9 step 4).
package importer

import (
	"strings"
)

// Field is one legacy key and its value as written. List is set for YAML
// sequences (exampleCODE/examplemesh `deps: [A, B]`).
type Field struct {
	Key   string
	Value string
	List  []string
	IsSeq bool
}

// Row is one legacy task.
type Row struct {
	Line   int // 1-based line in the source file
	ID     string
	Title  string
	Area   string
	Fields []Field
	// Lenient is set when the row's YAML did not parse and was read line by
	// line instead (see yamlblock.go). StrictErr is the parser's message.
	Lenient   bool
	StrictErr string
	Warnings  []string
}

func (r *Row) get(key string) (Field, bool) {
	for _, f := range r.Fields {
		if f.Key == key {
			return f, true
		}
	}
	return Field{}, false
}

func (r *Row) str(key string) string {
	f, _ := r.get(key)
	return f.Value
}

// norm folds whitespace, so that line wrapping and indentation do not count
// as a difference.
func norm(s string) string { return strings.Join(strings.Fields(s), " ") }

func (f Field) normValue() string {
	if f.IsSeq {
		return "[" + norm(strings.Join(f.List, ", ")) + "]"
	}
	return norm(f.Value)
}
