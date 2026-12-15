package importer

// FrontMatter is the item front matter the importer writes, in spec §2.3
// key order. Keys beyond gitstore.KnownKeys (enum_tags, tags, thread, needs,
// rank) are spec §2.12 fields that the git writer does not list yet.
type FrontMatter struct {
	ID        string         `yaml:"id"`
	Kind      string         `yaml:"kind"`
	Project   string         `yaml:"project"`
	Title     string         `yaml:"title"`
	State     string         `yaml:"state"`
	Priority  string         `yaml:"priority,omitempty"`
	Area      string         `yaml:"area,omitempty"`
	EnumTags  EnumTags       `yaml:"enum_tags,omitempty"`
	Tags      []string       `yaml:"tags,omitempty"`
	Thread    string         `yaml:"thread,omitempty"`
	Roadmap   string         `yaml:"roadmap,omitempty"`
	DoneWhen  string         `yaml:"done_when,omitempty"`
	Needs     string         `yaml:"needs,omitempty"`
	Rank      string         `yaml:"rank"`
	Assignees []string       `yaml:"assignees"`
	Reporter  string         `yaml:"reporter,omitempty"`
	Links     []Link         `yaml:"links,omitempty"`
	Created   string         `yaml:"created"`
	Updated   string         `yaml:"updated"`
	Legacy    map[string]any `yaml:"legacy,omitempty"`
}

// EnumTags are the §2.12 built-in enum keys.
type EnumTags struct {
	Priority   string   `yaml:"priority,omitempty"`
	Model      string   `yaml:"model,omitempty"`
	Difficulty string   `yaml:"difficulty,omitempty"`
	Delivery   string   `yaml:"delivery,omitempty"`
	Cheap      string   `yaml:"cheap,omitempty"`
	Risk       []string `yaml:"risk,omitempty,flow"`
	Waiting    string   `yaml:"waiting,omitempty"`
}

func (e EnumTags) IsZero() bool {
	return e.Priority == "" && e.Model == "" && e.Difficulty == "" && e.Delivery == "" &&
		e.Cheap == "" && len(e.Risk) == 0 && e.Waiting == ""
}

// Link is an item link: url links (code, commit) or item links (depends_on).
type Link struct {
	Type  string `yaml:"type"`
	ID    string `yaml:"id,omitempty"`
	URL   string `yaml:"url,omitempty"`
	Label string `yaml:"label,omitempty"`
}

// Enum values, as spec §2.12's built-in config/tags.yaml. An imported value
// outside these sets is not written as a tag; it is kept in legacy and
// reported.
var Enums = map[string][]string{
	"priority":   {"P0", "P1", "P2", "P3", "P4"},
	"model":      {"haiku", "sonnet", "opus", "fable", "codex", "gemini"},
	"difficulty": {"D1", "D2", "D3", "D4", "D5"},
	"delivery":   {"pushed", "landed", "built", "installed"},
	"cheap":      {"yes", "no"},
	"risk":       {"kernel", "format", "model", "ui", "pc", "owner", "none", "app", "host"},
	"waiting":    {"owner", "thread", "external"},
}

// Kinds are the item kinds (spec §2.3).
var Kinds = []string{"task", "bug", "feature", "spec"}

func inEnum(key, v string) bool {
	for _, a := range Enums[key] {
		if a == v {
			return true
		}
	}
	return false
}
