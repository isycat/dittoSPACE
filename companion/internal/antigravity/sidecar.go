// Package antigravity is the Antigravity route (spec §5.4, proof 5).
//
// Antigravity starts the companion exe in sidecar mode
// (dittospace-companion.exe --antigravity-sidecar). The sidecar listens to
// this device's deliveries with route antigravity-sidecar and, for each one,
// runs:
//
//	agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"
//
// (line authored by the owner, plan.md).
//
// [V] https://antigravity.google/docs/sidecars.md (fetched 2026-12-15):
//   - a global sidecar lives in ~/.gemini/config/sidecars/<id>/sidecar.json
//     with fields command, args, restart_policy (always default), env,
//     description, display_name;
//   - it is enabled under "sidecars" in ~/.gemini/config/config.json with
//     "enabled": true; Antigravity launches it and restarts it on crash;
//   - `agentapi send-message <conversation_id> <prompt>` sends to an existing
//     conversation.
//
// [I] The exact nesting of the config.json entry (we write
// {"sidecars": {"<id>": {"enabled": true}}}), where agentapi is installed on
// Windows, and whether sidecars run on Windows at all: the page does not say.
// All three are checked in proof 5.
package antigravity

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"time"
)

// WakeLine is the owner's fixed line (plan.md). No event text is ever added.
const WakeLine = "new notifications, check dittoSPACE inbox immediately"

// SidecarID is the directory name and so the sidecar's id.
const SidecarID = "dittospace"

var convID = regexp.MustCompile(`^[A-Za-z0-9_\-:.]{1,128}$`)

// Sender runs agentapi.
type Sender struct {
	// AgentAPI is the agentapi executable; empty means "agentapi" on PATH.
	AgentAPI string
	Timeout  time.Duration
}

// Send delivers the wake line to one conversation. The id comes from the
// delivery (the agent registered it), so it is validated; exec passes it as
// one argument with no shell.
func (s Sender) Send(ctx context.Context, conversationID string) error {
	if !convID.MatchString(conversationID) {
		return fmt.Errorf("antigravity: bad conversation id %q", conversationID)
	}
	exe := s.AgentAPI
	if exe == "" {
		exe = "agentapi"
	}
	to := s.Timeout
	if to == 0 {
		to = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, to)
	defer cancel()
	out, err := exec.CommandContext(ctx, exe, "send-message", conversationID, WakeLine).CombinedOutput()
	if err != nil {
		return fmt.Errorf("antigravity: agentapi send-message: %w: %s", err, truncate(out, 300))
	}
	return nil
}

func truncate(b []byte, n int) string {
	if len(b) > n {
		b = b[:n]
	}
	return string(b)
}

// GeminiConfigDir is ~/.gemini/config.
func GeminiConfigDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(home, ".gemini", "config"), nil
}

// Install writes the sidecar definition and enables it, keeping every other
// key in config.json as it was.
func Install(configDir, companionExe string) error {
	dir := filepath.Join(configDir, "sidecars", SidecarID)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	def := map[string]any{
		"command":        companionExe,
		"args":           []string{"--antigravity-sidecar"},
		"restart_policy": "always",
		"display_name":   "dittoSPACE",
		"description":    "Delivers dittoSPACE wakes to Antigravity conversations.",
	}
	if err := writeJSON(filepath.Join(dir, "sidecar.json"), def); err != nil {
		return err
	}
	return editJSON(filepath.Join(configDir, "config.json"), func(m map[string]any) {
		sc, _ := m["sidecars"].(map[string]any)
		if sc == nil {
			sc = map[string]any{}
		}
		entry, _ := sc[SidecarID].(map[string]any)
		if entry == nil {
			entry = map[string]any{}
		}
		entry["enabled"] = true
		sc[SidecarID] = entry
		m["sidecars"] = sc
	})
}

// Uninstall disables the sidecar (unpair) and leaves the files.
func Uninstall(configDir string) error {
	return editJSON(filepath.Join(configDir, "config.json"), func(m map[string]any) {
		if sc, ok := m["sidecars"].(map[string]any); ok {
			if e, ok := sc[SidecarID].(map[string]any); ok {
				e["enabled"] = false
			}
		}
	})
}

// SetMCPHeader writes the dittoSPACE server with its bearer header into an
// Antigravity mcp_config.json (headers support [V review E1]). The file
// path is passed in because its location on Windows is [I].
func SetMCPHeader(path, serverURL, token string) error {
	return editJSON(path, func(m map[string]any) {
		servers, _ := m["mcpServers"].(map[string]any)
		if servers == nil {
			servers = map[string]any{}
		}
		servers["dittospace"] = map[string]any{
			"serverUrl": serverURL,
			"headers":   map[string]string{"Authorization": "Bearer " + token},
		}
		m["mcpServers"] = servers
	})
}

func editJSON(path string, f func(map[string]any)) error {
	m := map[string]any{}
	b, err := os.ReadFile(path)
	switch {
	case errors.Is(err, os.ErrNotExist):
	case err != nil:
		return err
	default:
		if len(b) > 0 {
			if err := json.Unmarshal(b, &m); err != nil {
				return fmt.Errorf("%s is not valid JSON; not touching it: %w", path, err)
			}
		}
	}
	f(m)
	return writeJSON(path, m)
}

func writeJSON(path string, v any) error {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp := path + ".dittospace.tmp"
	if err := os.WriteFile(tmp, append(b, '\n'), 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}
