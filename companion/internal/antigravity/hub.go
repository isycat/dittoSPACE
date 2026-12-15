package antigravity

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"sort"
)

// Hub is the running Antigravity language server, from the descriptor the
// desktop app writes to ~/.gemini/antigravity/daemon/hub_<port>.json.
// agentapi needs its address and CSRF token in the environment.
// [V] proof 5 on the owner's PC, 2026-12-15: hub_50387.json held httpPort
// 50387 and the pid; agentapi send-message worked with
// ANTIGRAVITY_LS_ADDRESS=127.0.0.1:<httpPort> and ANTIGRAVITY_CSRF_TOKEN.
// The address and token change on every Antigravity restart, so the hub is
// looked up again before each send.
type Hub struct {
	CSRFToken string `json:"csrfToken"`
	HTTPPort  int    `json:"httpPort"`
	PID       int    `json:"pid"`
}

// Env is the environment agentapi needs, for its own process only.
func (h Hub) Env() []string {
	return []string{
		fmt.Sprintf("ANTIGRAVITY_LS_ADDRESS=127.0.0.1:%d", h.HTTPPort),
		"ANTIGRAVITY_CSRF_TOKEN=" + h.CSRFToken,
	}
}

// ErrNotRunning means no live Antigravity language server was found.
var ErrNotRunning = errors.New("antigravity: the Antigravity app is not running")

// FindHub returns the newest descriptor in dir whose process is alive.
// alive reports whether a pid is running (platform layer).
func FindHub(dir string, alive func(pid int) bool) (Hub, error) {
	files, _ := filepath.Glob(filepath.Join(dir, "hub_*.json"))
	type cand struct {
		h   Hub
		mod int64
	}
	var cs []cand
	for _, f := range files {
		st, err := os.Stat(f)
		if err != nil || st.Size() > 64<<10 {
			continue
		}
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		var h Hub
		if json.Unmarshal(b, &h) != nil || h.HTTPPort <= 0 || h.HTTPPort > 65535 || h.CSRFToken == "" || h.PID <= 0 {
			continue
		}
		if alive != nil && !alive(h.PID) {
			continue
		}
		cs = append(cs, cand{h, st.ModTime().UnixNano()})
	}
	if len(cs) == 0 {
		return Hub{}, ErrNotRunning
	}
	sort.Slice(cs, func(i, j int) bool { return cs[i].mod > cs[j].mod })
	return cs[0].h, nil
}

// Dirs are Antigravity's own folders under the user's home.
func Dirs(home string) (daemon, agentapi string) {
	base := filepath.Join(home, ".gemini", "antigravity")
	name := "agentapi"
	if runtime.GOOS == "windows" {
		name = "agentapi.bat"
	}
	return filepath.Join(base, "daemon"), filepath.Join(base, "bin", name)
}
