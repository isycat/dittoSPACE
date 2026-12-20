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
// [V] proof 5, 2026-12-15: send-message woke the owner's existing ditto3D
// conversation (idle -> running in ~2 s, it replied by itself). The line
// reaches the agent as a high-priority system message, so it stays fixed
// text: the agent fetches everything else over MCP.
// [I] Sending while the agent is busy; new-conversation in a chosen project.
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
	"strings"
	"time"
)

// WakeLine is the owner's fixed line (plan.md). Since 2026-12-16 (owner: "the
// fewer steps the better") the backend's digest of the events follows it,
// fenced and marked as untrusted data.
const WakeLine = "new notifications, check dittoSPACE inbox immediately"

var convID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9-]{0,63}$`)

// Sender runs agentapi.
type Sender struct {
	// AgentAPI is the agentapi executable; empty means Antigravity's own
	// ~/.gemini/antigravity/bin/agentapi(.bat).
	AgentAPI string
	// Home is the user's home folder (for Antigravity's own folders).
	Home string
	// Alive reports whether a pid runs (platform layer); nil skips the check.
	Alive   func(pid int) bool
	Timeout time.Duration
}

// Send delivers the wake line to one conversation. The id comes from the
// delivery (the agent registered it), so it is validated; exec passes it as
// one argument with no shell.
func (s Sender) Send(ctx context.Context, conversationID, message string) error {
	if !convID.MatchString(conversationID) {
		return fmt.Errorf("antigravity: bad conversation id %q", conversationID)
	}
	daemonDir, exe := Dirs(s.Home)
	if s.AgentAPI != "" {
		exe = s.AgentAPI
	}
	hub, err := FindHub(daemonDir, s.Alive)
	if err != nil {
		return err
	}
	to := s.Timeout
	if to == 0 {
		to = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, to)
	defer cancel()
	exe, pre := Resolve(exe)
	if isBatch(exe) {
		return fmt.Errorf("antigravity: %s is a batch file I couldn't read through; refusing to pass message text through cmd.exe", exe)
	}
	cmd := exec.CommandContext(ctx, exe, append(pre, "send-message", "--", conversationID, withDefault(message))...)
	cmd.Env = append(os.Environ(), hub.Env()...) // this process only
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("antigravity: agentapi send-message: %w: %s", err, truncate(out, 300))
	}
	return nil
}

var uuidRe = regexp.MustCompile(`[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}`)

// NewConversation starts a new conversation (a new coordinator's primary
// thread) with prompt as its first message and returns its id.
// project is the Antigravity project; agentapi has no project flag, so it
// goes in ANTIGRAVITY_PROJECT_ID, which the binary reads [I: untested; if
// ignored, the conversation opens in the app's current project].
func (s Sender) NewConversation(ctx context.Context, project, title, prompt string) (string, error) {
	daemonDir, exe := Dirs(s.Home)
	if s.AgentAPI != "" {
		exe = s.AgentAPI
	}
	hub, err := FindHub(daemonDir, s.Alive)
	if err != nil {
		return "", err
	}
	to := s.Timeout
	if to == 0 {
		to = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, to)
	defer cancel()
	exe, pre := Resolve(exe)
	if isBatch(exe) {
		return "", fmt.Errorf("antigravity: %s is a batch file I couldn't read through; refusing to pass text through cmd.exe", exe)
	}
	args := append(pre, "new-conversation")
	if title != "" {
		args = append(args, "--title="+title)
	}
	args = append(args, "--", prompt)
	cmd := exec.CommandContext(ctx, exe, args...)
	cmd.Env = append(os.Environ(), hub.Env()...)
	if project != "" {
		cmd.Env = append(cmd.Env, "ANTIGRAVITY_PROJECT_ID="+project)
	}
	out, err := cmd.CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("antigravity: agentapi new-conversation: %w: %s", err, truncate(out, 300))
	}
	id := uuidRe.FindString(string(out))
	if id == "" {
		return "", fmt.Errorf("antigravity: new-conversation printed no conversation id: %s", truncate(out, 300))
	}
	return id, nil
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

// withDefault is the message to send: the backend's wake text, or the fixed
// line when there is none.
func withDefault(message string) string {
	if message == "" {
		return WakeLine
	}
	return message
}

// batLine matches Antigravity's agentapi.bat launcher line:
//
//	"C:\...\language_server.exe" agentapi %*
var batLine = regexp.MustCompile(`(?i)^\s*"?([^"]+?\.exe)"?\s+(.*?)\s*%\*\s*$`)

// Resolve turns a Windows .bat/.cmd launcher into the program it runs and
// the arguments it puts first, so the message is passed to that program
// directly. Through a batch file, cmd.exe cuts an argument at its first line
// break and interprets characters such as & | < > in it: other people's text
// must never go through it. Anything else is returned unchanged.
func Resolve(exe string) (string, []string) {
	if !isBatch(exe) {
		return exe, nil
	}
	b, err := os.ReadFile(exe)
	if err != nil {
		return exe, nil
	}
	return parseBat(string(b), filepath.Dir(exe), exe)
}

func parseBat(src, dir, orig string) (string, []string) {
	for _, line := range strings.Split(strings.ReplaceAll(src, "\r", ""), "\n") {
		m := batLine.FindStringSubmatch(line)
		if m == nil {
			continue
		}
		prog := strings.NewReplacer("%~dp0", dir+string(filepath.Separator), "%~dp0\\", dir+string(filepath.Separator)).Replace(m[1])
		return prog, strings.Fields(m[2])
	}
	return orig, nil
}

func isBatch(exe string) bool {
	ext := strings.ToLower(filepath.Ext(exe))
	return ext == ".bat" || ext == ".cmd"
}
