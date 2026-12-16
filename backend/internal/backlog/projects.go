package backlog

import (
	"fmt"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

// Prefix is one id prefix a project uses (spec §2.12: KB-27, PERF-44).
type Prefix struct {
	Prefix string `yaml:"prefix" json:"prefix"`
	Name   string `yaml:"name,omitempty" json:"name,omitempty"`
}

// Project is one entry of config/projects.yaml (spec §2.4). Only the fields
// the backlog needs are read; the rest stay in the file.
type Project struct {
	Key          string   `yaml:"key" json:"key"`
	ID           string   `yaml:"id" json:"id"`
	Name         string   `yaml:"name" json:"name"`
	Repos        []string `yaml:"repos,omitempty" json:"repos"`
	Followable   bool     `yaml:"followable,omitempty" json:"followable"`
	Participants []string `yaml:"participants,omitempty" json:"participants"`
	IDPrefixes   []Prefix `yaml:"id_prefixes,omitempty" json:"id_prefixes"`
	Hidden       bool     `yaml:"hidden,omitempty" json:"hidden"` // test projects: kept, but left out of pickers
	// Shared: no core owner (e.g. host, the example-host framework). Nobody
	// registers as its coordinator; its broadcast wakes reach only coordinators
	// active on it, and whoever is active is responsible for it (owner).
	Shared bool `yaml:"shared,omitempty" json:"shared"`
	// Icon is set by the project's coordinator (project_set_icon): an emoji,
	// or the path of an image under config/ (icons/<id>.png). Empty: the web
	// app shows the name's first letter.
	Icon string `yaml:"icon,omitempty" json:"icon,omitempty"`
	// IconImage is the image icon as a data: URL, loaded with the config.
	IconImage string `yaml:"-" json:"-"`
	// RoadmapSections is the order of the roadmap's sections (DS-1). Sections
	// not listed follow in the order of their first entry.
	RoadmapSections []string `yaml:"roadmap_sections,omitempty" json:"roadmap_sections,omitempty"`
}

// Prefixes returns the project's id prefixes; the first is the default.
// Without id_prefixes the project key is the only prefix.
func (p Project) Prefixes() []string {
	var out []string
	for _, x := range p.IDPrefixes {
		out = append(out, x.Prefix)
	}
	if len(out) == 0 {
		out = []string{p.Key}
	}
	return out
}

var (
	projectIDRe = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,39}$`)
	prefixRe    = regexp.MustCompile(`^[A-Z][A-Z0-9]{0,11}$`)
)

// ParseProjects reads projects.yaml.
func ParseProjects(b []byte) ([]Project, error) {
	var f struct {
		Projects []Project `yaml:"projects"`
	}
	if err := yaml.Unmarshal(b, &f); err != nil {
		return nil, fmt.Errorf("projects.yaml: %w", err)
	}
	seen := map[string]bool{}
	for _, p := range f.Projects {
		if !projectIDRe.MatchString(p.ID) {
			return nil, fmt.Errorf("projects.yaml: bad project id %q", p.ID)
		}
		if seen[p.ID] {
			return nil, fmt.Errorf("projects.yaml: duplicate project %q", p.ID)
		}
		seen[p.ID] = true
		for _, x := range p.Prefixes() {
			if !prefixRe.MatchString(x) {
				return nil, fmt.Errorf("projects.yaml: project %s: bad id prefix %q (A-Z then A-Z0-9, max 12)", p.ID, x)
			}
		}
	}
	return f.Projects, nil
}

// splitID splits "KB-27" into ("KB", 27). ok is false for other shapes.
func splitID(id string) (prefix string, n int, ok bool) {
	i := strings.LastIndexByte(id, '-')
	if i <= 0 {
		return "", 0, false
	}
	if _, err := fmt.Sscanf(id[i+1:], "%d", &n); err != nil || fmt.Sprint(n) != id[i+1:] {
		return "", 0, false
	}
	return id[:i], n, true
}

// ResolveProject finds a project by id, key, name or the slug of a name,
// ignoring case ("exampleCAD", "CAD" and "examplecad" all find examplecad).
func ResolveProject(ps []Project, s string) (Project, bool) {
	s = strings.TrimSpace(s)
	slug := Slug(s)
	for _, p := range ps {
		if p.ID == s || strings.EqualFold(p.Key, s) || strings.EqualFold(p.Name, s) || (slug != "" && p.ID == slug) {
			return p, true
		}
	}
	return Project{}, false
}

// Slug makes a project id from a name: lower case, a-z 0-9 and single
// dashes, at most 40 characters.
func Slug(name string) string {
	var b strings.Builder
	dash := false
	for _, r := range strings.ToLower(name) {
		switch {
		case r >= 'a' && r <= 'z' || r >= '0' && r <= '9':
			if dash && b.Len() > 0 {
				b.WriteByte('-')
			}
			dash = false
			b.WriteRune(r)
		default:
			dash = true
		}
	}
	s := b.String()
	if len(s) > 40 {
		s = strings.TrimRight(s[:40], "-")
	}
	return s
}

// NewProject makes a project for a name typed by a coordinator: the name as
// typed, its slug as id, and the id's letters in upper case as the item id
// key (made unique with a digit). Nothing else is filled in.
func NewProject(name string, existing []Project) (Project, error) {
	name = strings.TrimSpace(name)
	id := Slug(name)
	if !projectIDRe.MatchString(id) || len([]rune(name)) > 60 {
		return Project{}, fmt.Errorf("project name %q: use 1-60 characters with letters or digits", name)
	}
	if _, ok := ResolveProject(existing, name); ok {
		return Project{}, fmt.Errorf("project %q exists", name)
	}
	base := strings.ToUpper(strings.ReplaceAll(id, "-", ""))
	if base == "" || base[0] < 'A' || base[0] > 'Z' {
		base = "P" + base
	}
	if len(base) > 10 {
		base = base[:10]
	}
	taken := map[string]bool{}
	for _, p := range existing {
		for _, x := range p.Prefixes() {
			taken[x] = true
		}
	}
	key := base
	for n := 2; taken[key]; n++ {
		key = fmt.Sprintf("%s%d", base, n)
	}
	return Project{Key: key, ID: id, Name: name}, nil
}

// MaxProjects caps the projects in the data repo; past it, register no
// longer creates new ones.
const MaxProjects = 100

// CloseProject finds an existing project whose id, key or name is a near miss
// for name (a typo such as "dittcad" for exampleCAD), so a new project isn't
// made by mistake.
func CloseProject(ps []Project, name string) (Project, bool) {
	s := Slug(name)
	if len(s) < 3 {
		return Project{}, false
	}
	best, bestD := Project{}, -1
	for _, p := range ps {
		for _, c := range []string{Slug(p.ID), Slug(p.Name), strings.ToLower(p.Key)} {
			if c == "" {
				continue
			}
			d := editDistance(s, c)
			max := 1
			if len(s) >= 8 {
				max = 2
			}
			if d <= max && (bestD < 0 || d < bestD) {
				best, bestD = p, d
			}
		}
	}
	return best, bestD >= 0
}

func editDistance(a, b string) int {
	prev := make([]int, len(b)+1)
	cur := make([]int, len(b)+1)
	for j := range prev {
		prev[j] = j
	}
	for i := 1; i <= len(a); i++ {
		cur[0] = i
		for j := 1; j <= len(b); j++ {
			cost := 1
			if a[i-1] == b[j-1] {
				cost = 0
			}
			cur[j] = min(prev[j]+1, cur[j-1]+1, prev[j-1]+cost)
		}
		prev, cur = cur, prev
	}
	return prev[len(b)]
}
