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
