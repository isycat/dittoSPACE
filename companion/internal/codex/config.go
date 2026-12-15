package codex

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// TokenEnv is the environment variable that carries the dittoSPACE static
// token into the `codex app-server` child (Q9).
const TokenEnv = "DITTOSPACE_TOKEN"

// SetMCPServer writes (or replaces) the [mcp_servers.dittospace] table in
// Codex's config.toml (normally ~/.codex/config.toml), using
// bearer_token_env_var so the token itself never lands in the file
// [V review E1]. Other tables are kept byte for byte.
func SetMCPServer(path, serverURL string) error {
	b, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	const header = "[mcp_servers.dittospace]"
	var out []string
	skip := false
	for _, line := range strings.Split(strings.TrimRight(string(b), "\n"), "\n") {
		t := strings.TrimSpace(line)
		if strings.HasPrefix(t, "[") {
			skip = t == header || strings.HasPrefix(t, "[mcp_servers.dittospace.")
		}
		if !skip && !(len(out) == 0 && t == "") {
			out = append(out, line)
		}
	}
	for len(out) > 0 && strings.TrimSpace(out[len(out)-1]) == "" {
		out = out[:len(out)-1]
	}
	if len(out) > 0 {
		out = append(out, "")
	}
	out = append(out, header,
		"url = "+strconv.Quote(serverURL),
		"bearer_token_env_var = "+strconv.Quote(TokenEnv))
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp := path + ".dittospace.tmp"
	if err := os.WriteFile(tmp, []byte(strings.Join(out, "\n")+"\n"), 0o600); err != nil {
		return fmt.Errorf("codex config: %w", err)
	}
	return os.Rename(tmp, path)
}
