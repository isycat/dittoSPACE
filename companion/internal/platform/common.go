package platform

import (
	"os"
	"os/exec"
	"path/filepath"
)

// stdPaths keeps everything of the companion's own in ~/.dittospace
// (%USERPROFILE%\.dittospace on Windows), the same folder the backend tools
// use. Never AppData (owner, 2026-12-15). DITTOSPACE_HOME overrides it
// (tests, a second copy).
type stdPaths struct{}

// DataDir is the companion's own folder: config, credentials, logs.
func DataDir() (string, error) {
	if d := os.Getenv("DITTOSPACE_HOME"); d != "" {
		return d, nil
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(home, ".dittospace"), nil
}

func (stdPaths) ConfigDir() (string, error) { return DataDir() }

func (stdPaths) LogDir() (string, error) {
	d, err := DataDir()
	return filepath.Join(d, "logs"), err
}

// CodexConfig is ~/.codex/config.toml (CODEX_HOME overrides the folder).
func (stdPaths) CodexConfig() (string, error) {
	if h := os.Getenv("CODEX_HOME"); h != "" {
		return filepath.Join(h, "config.toml"), nil
	}
	home, err := os.UserHomeDir()
	return filepath.Join(home, ".codex", "config.toml"), err
}

// GeminiConfigDir is ~/.gemini/config on every OS [V antigravity.google/docs/mcp.md].
func (stdPaths) GeminiConfigDir() (string, error) {
	home, err := os.UserHomeDir()
	return filepath.Join(home, ".gemini", "config"), err
}

// findCLI looks on PATH and in ~/.local/bin.
func findCLI(name string, exts ...string) string {
	if p, err := exec.LookPath(name); err == nil {
		return p
	}
	home, _ := os.UserHomeDir()
	for _, ext := range append([]string{""}, exts...) {
		p := filepath.Join(home, ".local", "bin", name+ext)
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p
		}
	}
	return ""
}
