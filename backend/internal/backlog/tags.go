package backlog

import (
	"fmt"
	"regexp"
	"slices"
	"strings"

	"gopkg.in/yaml.v3"
)

// Enum is one enum tag key from config/tags.yaml (spec §2.12).
type Enum struct {
	Key     string   `yaml:"-" json:"key"`
	Multi   bool     `yaml:"multi,omitempty" json:"multi"`
	Values  []string `yaml:"values" json:"values"` // ordered: index = sort order
	Default string   `yaml:"default,omitempty" json:"default,omitempty"`
	Colours []string `yaml:"colours,omitempty" json:"colours,omitempty"`
}

// Order is the position of a value, or -1.
func (e Enum) Order(v string) int { return slices.Index(e.Values, v) }

// Schema is the parsed config/tags.yaml: built-in enums plus per-project
// overrides that replace or add keys.
type Schema struct {
	Enums    map[string]Enum            `yaml:"enums"`
	Projects map[string]map[string]Enum `yaml:"projects"`
	order    []string
}

// DefaultTagsYAML is the built-in tags.yaml used when the data repo has none.
const DefaultTagsYAML = `enums:
  priority:   {values: [P0, P1, P2, P3, P4], default: P2}
  model:      {values: [haiku, sonnet, opus, fable, codex, gemini]}
  difficulty: {values: [D1, D2, D3, D4, D5]}
  delivery:   {values: [pushed, landed, built, installed]}
  cheap:      {values: ["yes", "no"]}
  risk:       {multi: true, values: [kernel, format, model, ui, pc, owner, none, app, host]}
  waiting:    {values: [owner, thread, external]}
`

// ParseSchema reads tags.yaml. Key order in the file is kept for display.
func ParseSchema(b []byte) (*Schema, error) {
	var s Schema
	if err := yaml.Unmarshal(b, &s); err != nil {
		return nil, fmt.Errorf("tags.yaml: %w", err)
	}
	var doc yaml.Node
	_ = yaml.Unmarshal(b, &doc)
	if len(doc.Content) == 1 {
		if en := mapNode(doc.Content[0], "enums"); en != nil {
			for i := 0; i+1 < len(en.Content); i += 2 {
				s.order = append(s.order, en.Content[i].Value)
			}
		}
	}
	if s.Enums == nil {
		s.Enums = map[string]Enum{}
	}
	for k, e := range s.Enums {
		e.Key = k
		if len(e.Values) == 0 {
			return nil, fmt.Errorf("tags.yaml: enum %s has no values", k)
		}
		if e.Default != "" && e.Order(e.Default) < 0 {
			return nil, fmt.Errorf("tags.yaml: enum %s default %q is not one of its values", k, e.Default)
		}
		s.Enums[k] = e
	}
	for p, m := range s.Projects {
		for k, e := range m {
			e.Key = k
			m[k] = e
		}
		s.Projects[p] = m
	}
	return &s, nil
}

func mapNode(m *yaml.Node, key string) *yaml.Node {
	if m.Kind != yaml.MappingNode {
		return nil
	}
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1]
		}
	}
	return nil
}

// DefaultSchema is the built-in schema.
func DefaultSchema() *Schema {
	s, err := ParseSchema([]byte(DefaultTagsYAML))
	if err != nil {
		panic(err)
	}
	return s
}

// For returns the enums in effect for a project, in display order.
func (s *Schema) For(project string) []Enum {
	m := map[string]Enum{}
	for k, e := range s.Enums {
		m[k] = e
	}
	for k, e := range s.Projects[project] {
		if base, ok := m[k]; ok && len(e.Values) == 0 {
			e.Values, e.Multi = base.Values, base.Multi
		}
		m[k] = e
	}
	var out []Enum
	seen := map[string]bool{}
	for _, k := range s.order {
		if e, ok := m[k]; ok {
			out = append(out, e)
			seen[k] = true
		}
	}
	var rest []string
	for k := range m {
		if !seen[k] {
			rest = append(rest, k)
		}
	}
	slices.Sort(rest)
	for _, k := range rest {
		out = append(out, m[k])
	}
	return out
}

// Enum returns one key's definition for a project.
func (s *Schema) Enum(project, key string) (Enum, bool) {
	for _, e := range s.For(project) {
		if e.Key == key {
			return e, true
		}
	}
	return Enum{}, false
}

// BadEnumError is bad_enum: an unknown key or value, with what is allowed.
type BadEnumError struct {
	Key     string
	Value   string
	Allowed []string
}

func (e *BadEnumError) Error() string {
	if e.Value == "" {
		return fmt.Sprintf("bad_enum: unknown enum key %q (keys: %s)", e.Key, strings.Join(e.Allowed, ", "))
	}
	return fmt.Sprintf("bad_enum: %s has no value %q (allowed: %s)", e.Key, e.Value, strings.Join(e.Allowed, ", "))
}

// Check validates one enum assignment and returns the value to store:
// a string, a []string for multi keys, or nil to clear.
func (s *Schema) Check(project, key string, v any) (any, error) {
	e, ok := s.Enum(project, key)
	if !ok {
		var keys []string
		for _, e := range s.For(project) {
			keys = append(keys, e.Key)
		}
		return nil, &BadEnumError{Key: key, Allowed: keys}
	}
	var vals []string
	switch x := v.(type) {
	case nil:
		return nil, nil
	case string:
		vals = []string{x}
	case []string:
		vals = x
	case []any:
		for _, a := range x {
			str, ok := a.(string)
			if !ok {
				return nil, &BadEnumError{Key: key, Value: fmt.Sprint(a), Allowed: e.Values}
			}
			vals = append(vals, str)
		}
	default:
		return nil, &BadEnumError{Key: key, Value: fmt.Sprint(v), Allowed: e.Values}
	}
	for _, val := range vals {
		if e.Order(val) < 0 {
			return nil, &BadEnumError{Key: key, Value: val, Allowed: e.Values}
		}
	}
	if !e.Multi {
		if len(vals) != 1 {
			return nil, &BadEnumError{Key: key, Value: strings.Join(vals, ","), Allowed: e.Values}
		}
		return vals[0], nil
	}
	if len(vals) == 0 {
		return nil, nil
	}
	// Keep schema order and drop duplicates, so equal sets compare equal.
	out := slices.Clone(vals)
	slices.SortFunc(out, func(a, b string) int { return e.Order(a) - e.Order(b) })
	return slices.Compact(out), nil
}

var tagRe = regexp.MustCompile(`^[a-z0-9][a-z0-9._/-]{0,39}$`)

// MaxTags is the per-item cap on general tags.
const MaxTags = 20

// CheckTag validates a general tag (spec §2.12): lower-case, ≤ 40 chars.
func CheckTag(t string) error {
	if !tagRe.MatchString(t) {
		return fmt.Errorf("invalid tag %q: use lower-case letters, digits and . _ / - (max 40, starting with a letter or digit)", t)
	}
	return nil
}
