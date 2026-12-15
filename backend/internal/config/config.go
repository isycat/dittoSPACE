// Package config loads the dittoSPACE config files (spec §2.4): members,
// runtimes and agents. YAML only, never JSON (plan rule).
//
// In production these come from the data repo via sys/config. The stub reads
// them from a local directory (DS_CONFIG_DIR).
package config

import (
	"fmt"
	"os"
	"path/filepath"

	"gopkg.in/yaml.v3"
)

type Member struct {
	ID       string `yaml:"id"`
	Name     string `yaml:"name"`
	Role     string `yaml:"role"` // owner | member
	Google   string `yaml:"google,omitempty"`
	GitHubID int64  `yaml:"github_id,omitempty"`
	GitHub   string `yaml:"github,omitempty"`
}

type Budget struct {
	WakesPerHour  int `yaml:"wakes_per_hour,omitempty"`
	WakesPerDay   int `yaml:"wakes_per_day,omitempty"`
	WritesPerHour int `yaml:"writes_per_hour,omitempty"`
	WritesPerDay  int `yaml:"writes_per_day,omitempty"`
}

type Runtime struct {
	ID     string `yaml:"id"`
	Kind   string `yaml:"kind"` // claude | codex-local | antigravity | manual
	Label  string `yaml:"label"`
	Auth   string `yaml:"auth"` // oauth | static | both (Codex: OAuth sign-in or a static token)
	Device string `yaml:"device,omitempty"`
	Budget Budget `yaml:"budget"`
}

type Agent struct {
	ID            string   `yaml:"id"`
	Project       string   `yaml:"project"`
	Runtime       string   `yaml:"runtime"`
	Where         string   `yaml:"where,omitempty"`
	Route         string   `yaml:"route"`
	PREvents      string   `yaml:"pr_events,omitempty"`
	Subscriptions []string `yaml:"subscriptions,omitempty"`
	Budget        Budget   `yaml:"budget"`
	Enabled       bool     `yaml:"enabled"`
}

type Limits struct {
	AckTimeoutMin     int `yaml:"ack_timeout_min"`
	WorkingTimeoutMin int `yaml:"working_timeout_min"`
	MaxDepth          int `yaml:"max_depth"`
	PairCapPerHour    int `yaml:"pair_cap_per_hour"`
}

// Config is the compiled config, read-only after Load.
type Config struct {
	Members  []Member
	Runtimes []Runtime
	Agents   []Agent
	Limits   Limits
}

func DefaultLimits() Limits {
	// Spec Q4/Q5 defaults.
	return Limits{AckTimeoutMin: 10, WorkingTimeoutMin: 15, MaxDepth: 3, PairCapPerHour: 3}
}

// Load reads members.yaml, runtimes.yaml, coordinators.yaml and (optional)
// limits.yaml from dir and validates them.
func Load(dir string) (*Config, error) {
	var m struct {
		Members []Member `yaml:"members"`
	}
	var r struct {
		Runtimes []Runtime `yaml:"runtimes"`
	}
	var a struct {
		Agents []Agent `yaml:"coordinators"`
	}
	if err := readYAML(filepath.Join(dir, "members.yaml"), &m, true); err != nil {
		return nil, err
	}
	if err := readYAML(filepath.Join(dir, "runtimes.yaml"), &r, true); err != nil {
		return nil, err
	}
	if err := readYAML(filepath.Join(dir, "coordinators.yaml"), &a, true); err != nil {
		return nil, err
	}
	lim := DefaultLimits()
	if err := readYAML(filepath.Join(dir, "limits.yaml"), &lim, false); err != nil {
		return nil, err
	}
	c := &Config{Members: m.Members, Runtimes: r.Runtimes, Agents: a.Agents, Limits: lim}
	return c, c.Validate()
}

func readYAML(path string, v any, required bool) error {
	b, err := os.ReadFile(path)
	if os.IsNotExist(err) && !required {
		return nil
	}
	if err != nil {
		return err
	}
	if err := yaml.Unmarshal(b, v); err != nil {
		return fmt.Errorf("%s: %w", path, err)
	}
	return nil
}

// Validate enforces one id namespace for members and agents (spec §2.8)
// and that every agent names a known runtime.
func (c *Config) Validate() error {
	seen := map[string]string{}
	for _, m := range c.Members {
		if m.ID == "" {
			return fmt.Errorf("member with empty id")
		}
		if k, ok := seen[m.ID]; ok {
			return fmt.Errorf("id %q used twice (%s and member)", m.ID, k)
		}
		seen[m.ID] = "member"
	}
	rt := map[string]bool{}
	for _, r := range c.Runtimes {
		if r.ID == "" || rt[r.ID] {
			return fmt.Errorf("runtime id %q empty or duplicate", r.ID)
		}
		rt[r.ID] = true
	}
	for _, a := range c.Agents {
		if a.ID == "" {
			return fmt.Errorf("agent with empty id")
		}
		if k, ok := seen[a.ID]; ok {
			return fmt.Errorf("id %q used twice (%s and agent)", a.ID, k)
		}
		seen[a.ID] = "coordinator"
		if !rt[a.Runtime] {
			return fmt.Errorf("coordinator %q: unknown runtime %q", a.ID, a.Runtime)
		}
	}
	// A Claude project has exactly one coordinator; Codex and Antigravity
	// projects may have many (owner, 2026-12-15).
	one := map[string]string{}
	for _, a := range c.Agents {
		if r, _ := c.Runtime(a.Runtime); r.Kind == "claude" {
			k := a.Runtime + "/" + a.Project
			if o, ok := one[k]; ok {
				return fmt.Errorf("coordinators %q and %q: a Claude project has only one coordinator (runtime %s, project %s)", o, a.ID, a.Runtime, a.Project)
			}
			one[k] = a.ID
		}
	}
	return nil
}

func (c *Config) Agent(id string) (Agent, bool) {
	for _, a := range c.Agents {
		if a.ID == id {
			return a, true
		}
	}
	return Agent{}, false
}

func (c *Config) Runtime(id string) (Runtime, bool) {
	for _, r := range c.Runtimes {
		if r.ID == id {
			return r, true
		}
	}
	return Runtime{}, false
}

func (c *Config) Member(id string) (Member, bool) {
	for _, m := range c.Members {
		if m.ID == id {
			return m, true
		}
	}
	return Member{}, false
}

// AgentsOn lists the agents bound to one runtime.
func (c *Config) AgentsOn(runtime string) []Agent {
	var out []Agent
	for _, a := range c.Agents {
		if a.Runtime == runtime {
			out = append(out, a)
		}
	}
	return out
}

// OAuth reports whether the runtime may sign in with OAuth.
func (r Runtime) OAuth() bool { return r.Auth == "oauth" || r.Auth == "both" }

// Static reports whether the runtime may use a static token.
func (r Runtime) Static() bool { return r.Auth == "static" || r.Auth == "both" }
