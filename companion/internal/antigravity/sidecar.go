// Package antigravity is the Antigravity route (spec §5.4, proof 5).
//
// The tray companion delivers Antigravity wakes itself. It runs
//
//	agentapi send-message <conversation_id> "new notifications, check dittoSPACE inbox immediately"
//
// (line authored by the owner, plan.md). Antigravity does not start the
// companion (owner, 2026-12-15): there is no sidecar mode.
//
// MCP access: Antigravity signs in to the dittoSPACE MCP server with its own
// OAuth 2.0 + PKCE support (the backend offers DCR and CIMD), so no dittoSPACE
// token is written into any file. The companion only adds the server entry
// {serverUrl} to ~/.gemini/config/mcp_config.json.
// [V] https://antigravity.google/docs/mcp.md (fetched 2026-12-15): remote
// servers in mcp_config.json under mcpServers with serverUrl; "Antigravity
// automatically handles OAuth 2.0 with Proof Key for Code Exchange (PKCE)"
// when the server supports CIMD or Dynamic Client Registration; Antigravity
// keeps its access tokens in ~/.gemini/antigravity/mcp_oauth_tokens.json
// (accepted by the owner for now, 12:19).
//
// [I] Where agentapi lives on Windows, and whether send-message reaches a
// closed conversation: proof 5.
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

// SetMCPServer adds or replaces the dittoSPACE entry in Antigravity's
// global mcp_config.json, with no headers (OAuth), keeping every other key.
func SetMCPServer(path, serverURL string) error {
	return editJSON(path, func(m map[string]any) {
		servers, _ := m["mcpServers"].(map[string]any)
		if servers == nil {
			servers = map[string]any{}
		}
		servers["dittospace"] = map[string]any{"serverUrl": serverURL}
		m["mcpServers"] = servers
	})
}

// RemoveMCPServer drops the entry (unpair).
func RemoveMCPServer(path string) error {
	return editJSON(path, func(m map[string]any) {
		if servers, ok := m["mcpServers"].(map[string]any); ok {
			delete(servers, "dittospace")
		}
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
