package importer

import (
	"fmt"
	"sort"
)

// Report is imports/<project>/report-<date>.yaml (spec §9 step 2).
type Report struct {
	Project string `yaml:"project"`
	Format  string `yaml:"format"`
	Source  Source `yaml:"source"`
	Rows    int    `yaml:"rows"`
	Items   int    `yaml:"items"`

	ByState      map[string]int    `yaml:"by_state"`
	ByPriority   map[string]int    `yaml:"by_priority"`
	ByModel      map[string]int    `yaml:"by_model"`
	ByDifficulty map[string]int    `yaml:"by_difficulty"`
	IDPrefixes   map[string]int    `yaml:"id_prefixes"`
	Areas        map[string]string `yaml:"areas,omitempty"`

	// BlockError: the YAML block as a whole does not parse (the legacy page
	// shows nothing). Lenient: rows read line by line because of it.
	BlockError string `yaml:"block_error,omitempty"`
	Lenient    []Note `yaml:"lenient_rows,omitempty"`

	NonNumericIDs int               `yaml:"non_numeric_ids"`
	Renumbered    map[string]string `yaml:"renumbered,omitempty"`

	DepLinks       int    `yaml:"depends_on_links"`
	DepsUnresolved []Note `yaml:"deps_unresolved,omitempty"`
	CodeResolved   int    `yaml:"code_links"`
	CodeUnresolved int    `yaml:"code_paths_unresolved"`
	CommitLinks    int    `yaml:"commit_links"`

	// UnmappedEnum: values outside the §2.12 enum sets, kept in legacy.
	UnmappedEnum map[string]map[string]int `yaml:"unmapped_enum_values,omitempty"`
	// Sections: body sections written, by heading, with counts.
	Sections map[string]int `yaml:"body_sections"`

	SkippedHeadings []string `yaml:"skipped_headings,omitempty"`
	Skipped         []Note   `yaml:"skipped_rows,omitempty"`
	Warnings        []Note   `yaml:"warnings,omitempty"`

	RoundTrip RoundTrip `yaml:"round_trip"`
}

type Source struct {
	Repo   string `yaml:"repo"`
	Path   string `yaml:"path"`
	Ref    string `yaml:"ref"`
	Bytes  int    `yaml:"bytes"`
	SHA256 string `yaml:"sha256"`
}

type Note struct {
	ID   string `yaml:"id"`
	Line int    `yaml:"line,omitempty"`
	Msg  string `yaml:"msg"`
}

// RoundTrip is spec §9 step 4: each item file read back into a legacy row
// and compared with the original, key by key, ignoring whitespace and order.
type RoundTrip struct {
	Checked     int    `yaml:"checked"`
	Identical   int    `yaml:"identical"`
	Differences []Diff `yaml:"differences,omitempty"`
}

type Diff struct {
	ID       string `yaml:"id"`
	Key      string `yaml:"key"`
	Original string `yaml:"original"`
	Imported string `yaml:"imported"`
}

func (r *Report) unmapped(key, v string) {
	if r.UnmappedEnum[key] == nil {
		r.UnmappedEnum[key] = map[string]int{}
	}
	r.UnmappedEnum[key][v]++
}

func (r *Report) checkRoundTrip(orig, back Row) {
	r.RoundTrip.Checked++
	diffs := compareRows(orig, back)
	if len(diffs) == 0 {
		r.RoundTrip.Identical++
	}
	r.RoundTrip.Differences = append(r.RoundTrip.Differences, diffs...)
}

func compareRows(a, b Row) []Diff {
	var out []Diff
	if norm(a.ID) != norm(b.ID) {
		out = append(out, Diff{ID: a.ID, Key: "(id)", Original: a.ID, Imported: b.ID})
	}
	if norm(a.Title) != norm(b.Title) {
		out = append(out, Diff{ID: a.ID, Key: "(title)", Original: a.Title, Imported: b.Title})
	}
	ka, kb := multiset(a), multiset(b)
	keys := map[string]bool{}
	for k := range ka {
		keys[k] = true
	}
	for k := range kb {
		keys[k] = true
	}
	var sorted []string
	for k := range keys {
		sorted = append(sorted, k)
	}
	sort.Strings(sorted)
	for _, k := range sorted {
		va, vb := ka[k], kb[k]
		sort.Strings(va)
		sort.Strings(vb)
		if fmt.Sprint(va) != fmt.Sprint(vb) {
			out = append(out, Diff{ID: a.ID, Key: k, Original: clip(fmt.Sprint(va)), Imported: clip(fmt.Sprint(vb))})
		}
	}
	return out
}

func multiset(r Row) map[string][]string {
	m := map[string][]string{}
	for _, f := range r.Fields {
		m[f.Key] = append(m[f.Key], f.normValue())
	}
	return m
}

func clip(s string) string {
	if len(s) > 300 {
		return s[:300] + "…"
	}
	return s
}

func (r *Report) finish() {
	sort.Slice(r.DepsUnresolved, func(i, j int) bool { return r.DepsUnresolved[i].ID < r.DepsUnresolved[j].ID })
}
