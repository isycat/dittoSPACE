// Package config loads the dittoSPACE config files (spec §2.4): members,
// runtimes and agents. YAML only, never JSON (plan rule).
//
// In production these come from the data repo via sys/config. The stub reads
// them from a local directory (DS_CONFIG_DIR).
package config

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"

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
	ID       string `yaml:"id"`
	Project  string `yaml:"project"`
	Runtime  string `yaml:"runtime"`
	Where    string `yaml:"where,omitempty"`
	Route    string `yaml:"route"`
	PREvents string `yaml:"pr_events,omitempty"`
	// Address is the primary thread or conversation the coordinator lives in
	// (Codex thread id, Antigravity conversation id). A registered address in
	// the live state wins over it.
	Address       string   `yaml:"address,omitempty"`
	Subscriptions []string `yaml:"subscriptions,omitempty"`
	// Aliases are former ids. Their live state moves to ID at startup, and a
	// call that still uses one is told the new id.
	Aliases []string `yaml:"aliases,omitempty"`
	Budget  Budget   `yaml:"budget"`
	Enabled bool     `yaml:"enabled"`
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
	// EveryoneSubscribes lists projects every coordinator follows as if it were
	// its own (coordinators.yaml everyone_subscribes).
	EveryoneSubscribes []string

	mu sync.RWMutex // guards Agents: coordinators can self-register at run time
}

func DefaultLimits() Limits {
	// Spec Q4/Q5 defaults.
	return Limits{AckTimeoutMin: 10, WorkingTimeoutMin: 15, MaxDepth: 3, PairCapPerHour: 3}
}

// Load reads members.yaml, runtimes.yaml, coordinators.yaml and (optional)
// limits.yaml from dir and validates them.
func Load(dir string) (*Config, error) {
	return LoadFrom(func(name string) ([]byte, error) {
		return os.ReadFile(filepath.Join(dir, name))
	}, true)
}

// ErrMissing is what a LoadFrom reader returns for a file that does not exist.
var ErrMissing = os.ErrNotExist

// LoadFrom reads the config files through read (e.g. from the data repo's
// config/ folder). With required false every file is optional and a missing
// one means an empty list, so a fresh deployment shows empty states, never
// sample entries.
func LoadFrom(read func(name string) ([]byte, error), required bool) (*Config, error) {
	var m struct {
		Members []Member `yaml:"members"`
	}
	var r struct {
		Runtimes []Runtime `yaml:"runtimes"`
	}
	var a struct {
		Agents   []Agent  `yaml:"coordinators"`
		Everyone []string `yaml:"everyone_subscribes"`
	}
	lim := DefaultLimits()
	for _, f := range []struct {
		name string
		v    any
		req  bool
	}{{"members.yaml", &m, required}, {"runtimes.yaml", &r, required}, {"coordinators.yaml", &a, required}, {"limits.yaml", &lim, false}} {
		b, err := read(f.name)
		if errors.Is(err, os.ErrNotExist) && !f.req {
			continue
		}
		if err != nil {
			return nil, fmt.Errorf("%s: %w", f.name, err)
		}
		if err := yaml.Unmarshal(b, f.v); err != nil {
			return nil, fmt.Errorf("%s: %w", f.name, err)
		}
	}
	c := &Config{Members: m.Members, Runtimes: r.Runtimes, Agents: a.Agents, Limits: lim, EveryoneSubscribes: a.Everyone}
	return c, c.Validate()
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
		for _, x := range a.Aliases {
			if k, ok := seen[x]; ok {
				return fmt.Errorf("former id %q of %q is in use (%s)", x, a.ID, k)
			}
			seen[x] = "former id of " + a.ID
		}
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
	c.mu.RLock()
	defer c.mu.RUnlock()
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
	c.mu.RLock()
	defer c.mu.RUnlock()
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

// AgentList is a copy of the coordinators, safe while others register.
func (c *Config) AgentList() []Agent {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return append([]Agent(nil), c.Agents...)
}

// AddAgent adds a self-registered coordinator after the same checks as
// Validate: unique id across members and coordinators, known runtime, and
// one coordinator per Claude project.
func (c *Config) AddAgent(a Agent) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if err := c.checkAgent(a); err != nil {
		return err
	}
	c.Agents = append(append([]Agent(nil), c.Agents...), a)
	return nil
}

// CheckAgent runs AddAgent's checks without adding the coordinator.
func (c *Config) CheckAgent(a Agent) error {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.checkAgent(a)
}

func (c *Config) checkAgent(a Agent) error {
	if _, ok := c.Member(a.ID); ok {
		return fmt.Errorf("id %q is taken by a member", a.ID)
	}
	rt, ok := c.Runtime(a.Runtime)
	if !ok {
		return fmt.Errorf("unknown runtime %q", a.Runtime)
	}
	for _, x := range c.Agents {
		if x.ID == a.ID {
			return fmt.Errorf("id %q is taken", a.ID)
		}
		if slices.Contains(x.Aliases, a.ID) {
			return fmt.Errorf("id %q is a former id of %s", a.ID, x.ID)
		}
		if rt.Kind == "claude" && x.Runtime == a.Runtime && x.Project == a.Project {
			return fmt.Errorf("a Claude project has only one coordinator: %s already coordinates %s", x.ID, a.Project)
		}
	}
	return nil
}

// RenamedTo returns the coordinator that lists old among its former ids.
func (c *Config) RenamedTo(old string) (Agent, bool) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	for _, a := range c.Agents {
		for _, x := range a.Aliases {
			if x == old {
				return a, true
			}
		}
	}
	return Agent{}, false
}

// Follows reports whether coordinator a gets project's events like its own:
// its own project, one it subscribed to, or one everyone subscribes to.
func (c *Config) Follows(a Agent, project string) bool {
	if project == "" {
		return false
	}
	return a.Project == project || slices.Contains(a.Subscriptions, project) || slices.Contains(c.EveryoneSubscribes, project)
}

// FollowsID is Follows by coordinator id (false for an unknown id).
func (c *Config) FollowsID(id, project string) bool {
	a, ok := c.Agent(id)
	return ok && a.Enabled && c.Follows(a, project)
}

// SetSubscription adds (on) or removes a coordinator's extra project and
// returns the updated coordinator.
func (c *Config) SetSubscription(id, project string, on bool) (Agent, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for i, a := range c.Agents {
		if a.ID != id {
			continue
		}
		subs := slices.DeleteFunc(slices.Clone(a.Subscriptions), func(s string) bool { return s == project })
		if on && project != a.Project {
			subs = append(subs, project)
		}
		agents := slices.Clone(c.Agents)
		agents[i].Subscriptions = subs
		c.Agents = agents
		return agents[i], nil
	}
	return Agent{}, fmt.Errorf("unknown coordinator %q", id)
}

// Subscribe sets a coordinator's subscription and saves it with save. A
// project everyone subscribes to can't be dropped for one coordinator.
func Subscribe(ctx context.Context, c *Config, id, project string, on bool, save func(ctx context.Context, id string, subs []string) error) (Agent, error) {
	if !on && slices.Contains(c.EveryoneSubscribes, project) {
		return Agent{}, fmt.Errorf("every coordinator follows %s (everyone_subscribes); only the owner can change that in coordinators.yaml", project)
	}
	before, ok := c.Agent(id)
	if !ok {
		return Agent{}, fmt.Errorf("unknown coordinator %q", id)
	}
	a, err := c.SetSubscription(id, project, on)
	if err != nil {
		return a, err
	}
	if save != nil {
		if err := save(ctx, id, a.Subscriptions); err != nil {
			_, _ = c.SetSubscription(id, project, slices.Contains(before.Subscriptions, project))
			return before, fmt.Errorf("not saved: %w", err)
		}
	}
	return a, nil
}
