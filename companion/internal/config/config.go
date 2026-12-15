// Package config loads and saves companion.yaml (spec §6.6).
//
// The file lives in the user config folder (platform.Paths.ConfigDir). It holds
// only local settings: backend URL, Firebase web config, runtimes to supervise,
// heavy flags and the quiet-mode game list. Credentials never go here (see
// platform.SecretStore).
package config

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"gopkg.in/yaml.v3"
)

// Runtime is one app the supervisor may keep running (spec §6.3).
type Runtime struct {
	// ID is the runtime id used by the backend: claude-1, claude-2,
	// codex-local, antigravity.
	ID string `yaml:"id"`
	// Name is shown in the tray menu.
	Name string `yaml:"name"`
	// Exe, Args and Dir are copied from the app's .lnk shortcut at install
	// time, so the app starts exactly as its shortcut does.
	Exe  string   `yaml:"exe"`
	Args []string `yaml:"args,omitempty"`
	Dir  string   `yaml:"dir,omitempty"`
	// Match identifies an already running instance by a substring of its
	// command line (Claude instances are told apart by command line, R20).
	Match string `yaml:"match,omitempty"`
	// KeepRunning relaunches the app when it exits.
	KeepRunning bool `yaml:"keep_running"`
	// Heavy apps are not relaunched while quiet mode is on.
	Heavy bool `yaml:"heavy"`
}

// Quiet holds quiet-mode settings (spec §6.4).
type Quiet struct {
	AutoSteam   bool          `yaml:"auto_steam"`
	NoGameWatch bool          `yaml:"no_game_watch,omitempty"` // "When my listed games run" off
	Games       []string      `yaml:"games,omitempty"`         // exe names, e.g. factorio.exe
	Cooldown    time.Duration `yaml:"cooldown"`
	AFKAfter    time.Duration `yaml:"afk_after"`
}

// Firebase is the public web config of the Firebase project. None of these
// values are secrets (they are shipped in every web bundle).
type Firebase struct {
	ProjectID string `yaml:"project_id"`
	Database  string `yaml:"database,omitempty"` // Firestore database id, from /companion/config
	APIKey    string `yaml:"api_key"`
	// AuthEmulator and FirestoreEmulator are host:port values used only in
	// tests and local development.
	AuthEmulator      string `yaml:"auth_emulator,omitempty"`
	FirestoreEmulator string `yaml:"firestore_emulator,omitempty"`
}

// Codex configures the codex-app-server route (spec §5.4).
type Codex struct {
	Exe            string `yaml:"exe,omitempty"`             // default "codex" on PATH
	Cwd            string `yaml:"cwd,omitempty"`             // workspace for bridge-owned threads
	ApprovalPolicy string `yaml:"approval_policy,omitempty"` // passed to thread/start (Q9)
	ConfigPath     string `yaml:"config_path,omitempty"`     // default ~/.codex/config.toml
}

// Antigravity configures the Antigravity route (spec §5.4).
type Antigravity struct {
	AgentAPI string `yaml:"agentapi,omitempty"` // default ~/.gemini/antigravity/bin/agentapi(.bat)
}

// Config is the whole companion.yaml.
type Config struct {
	Backend     string      `yaml:"backend"` // e.g. https://dittospace-xyz.run.app
	Device      string      `yaml:"device,omitempty"`
	Firebase    Firebase    `yaml:"firebase"`
	Runtimes    []Runtime   `yaml:"runtimes,omitempty"`
	Quiet       Quiet       `yaml:"quiet"`
	Codex       Codex       `yaml:"codex,omitempty"`
	Antigravity Antigravity `yaml:"antigravity,omitempty"`
	// ClaudeDirs maps each Claude Code config dir found on this PC to its
	// dittoSPACE runtime id (claude-1, claude-2, …), kept stable once given.
	ClaudeDirs map[string]string `yaml:"claude_dirs,omitempty"`
	// CLI overrides where an app's command-line tool is (claude, codex),
	// for installs the lookup doesn't find.
	CLI map[string]string `yaml:"cli,omitempty"`
	// AppliedAssets is the connect.AssetsHash last set up in the apps.
	AppliedAssets string `yaml:"applied_assets,omitempty"`
	// UpdateKey is the release signing key, pinned the first time the
	// server offers one; a different key later is refused.
	UpdateKey string `yaml:"update_key,omitempty"`
}

// Default returns the settings used when no file exists yet.
func Default() Config {
	return Config{
		Quiet: Quiet{AutoSteam: true, Cooldown: 10 * time.Minute, AFKAfter: 30 * time.Minute},
	}
}

// Load reads path. A missing file yields Default() and no error.
func Load(path string) (Config, error) {
	c := Default()
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return c, nil
	}
	if err != nil {
		return c, err
	}
	if err := yaml.Unmarshal(b, &c); err != nil {
		return c, fmt.Errorf("%s: %w", path, err)
	}
	return c, c.Validate()
}

// Save writes the config atomically (temp file + rename).
func Save(path string, c Config) error {
	b, err := yaml.Marshal(c)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// Validate checks values that would otherwise fail later and quietly.
func (c Config) Validate() error {
	seen := map[string]bool{}
	for _, r := range c.Runtimes {
		if r.ID == "" || r.Exe == "" {
			return fmt.Errorf("runtime %q: id and exe are required", r.Name)
		}
		if seen[r.ID] {
			return fmt.Errorf("runtime %q listed twice", r.ID)
		}
		seen[r.ID] = true
	}
	if c.Quiet.Cooldown < 0 || c.Quiet.AFKAfter < 0 {
		return errors.New("quiet: durations must not be negative")
	}
	return nil
}
