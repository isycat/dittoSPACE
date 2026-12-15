// Package connect sets up Claude Code, Codex and Antigravity on this PC to
// work with dittoSPACE, in one go: it is integrations/install.sh done
// natively in Go, so "Connect this PC" needs no checkout, shell, Python or
// Node. It finds each app, installs the dittoSPACE skills and instructions,
// points each app's MCP entry at <backend>/mcp/<runtime id>, and starts the
// app's own sign-in where the app has a command for it.
//
// Nothing here writes a token: every app signs in with OAuth and keeps its
// tokens itself (Codex in the OS keyring). Nothing goes to AppData.
package connect

import (
	"bytes"
	"context"
	"crypto/sha256"
	"embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

//go:embed all:assets
var assets embed.FS

// Assets is the integrations tree (assets/integrations, assets/.claude-plugin).
func Assets() fs.FS {
	sub, _ := fs.Sub(assets, "assets")
	return sub
}

// AssetsHash is a short hash of every integration file built into this
// exe. The app re-runs Connect quietly after an update that changed it.
func AssetsHash(src fs.FS) string {
	h := sha256.New()
	_ = fs.WalkDir(src, ".", func(p string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() || p == "README.md" {
			return nil
		}
		b, err := fs.ReadFile(src, p)
		if err == nil {
			fmt.Fprintf(h, "%s\x00%d\x00", p, len(b))
			h.Write(b)
		}
		return nil
	})
	return hex.EncodeToString(h.Sum(nil))[:16]
}

// Env is everything Run needs from the app and the OS.
type Env struct {
	Home    string
	MCPBase string // https://<backend>/mcp
	Assets  fs.FS
	// Data is ~/.dittospace; the Claude marketplace is unpacked under it.
	Data string
	// ClaudeCLI and CodexCLI are the CLIs, "" if not found.
	ClaudeCLI, CodexCLI string
	// ClaudeRuntimes maps a Claude config dir to its runtime id.
	ClaudeRuntimes map[string]string
	CodexRuntime   string
	AGRuntime      string
	// Prepare is applied to every command (hide the console window).
	Prepare func(*exec.Cmd)
	// Background starts a long-running command (a sign-in that waits for
	// the browser); nil runs nothing.
	Background func(*exec.Cmd) error
	// AGSignIn asks the running Antigravity to start the OAuth sign-in for
	// an MCP server and returns the page to open (ErrAppNotRunning when it
	// isn't open). nil skips sign-in (quiet refresh after an update).
	AGSignIn func(server string) (string, error)
	// OpenURL opens a page in the default browser.
	OpenURL func(string) error
}

// Result is one app's outcome, for the toast and the log.
type Result struct {
	App    string // "Claude Code (~/.claude)", "Codex", "Antigravity"
	OK     bool
	Detail string // what to do next, or what failed
}

// Detect fills the Claude config dirs found in home: ~/.claude and every
// ~/.claude-<name> folder, each mapped to claude-1, claude-2, … in that
// order, unless known already maps it.
func DetectClaudeDirs(home string, known map[string]string) map[string]string {
	out := map[string]string{}
	var dirs []string
	ents, _ := os.ReadDir(home)
	for _, e := range ents {
		n := e.Name()
		if e.IsDir() && (n == ".claude" || strings.HasPrefix(n, ".claude-")) {
			dirs = append(dirs, filepath.Join(home, n))
		}
	}
	sort.Slice(dirs, func(i, j int) bool { // ~/.claude first
		return filepath.Base(dirs[i]) == ".claude" || (filepath.Base(dirs[j]) != ".claude" && dirs[i] < dirs[j])
	})
	used := map[string]bool{}
	for d, rt := range known {
		if exists(d) {
			used[rt] = true
			out[d] = rt
		}
	}
	n := 1
	for _, d := range dirs {
		if _, ok := out[d]; ok {
			continue
		}
		for used["claude-"+strconv.Itoa(n)] {
			n++
		}
		out[d] = "claude-" + strconv.Itoa(n)
		used[out[d]] = true
	}
	return out
}

// HasCodex and HasAntigravity report whether the app's folder exists.
func HasCodex(home string) bool       { return exists(filepath.Join(codexHome(home))) }
func HasAntigravity(home string) bool { return exists(filepath.Join(home, ".gemini", "antigravity")) }

func codexHome(home string) string {
	if h := os.Getenv("CODEX_HOME"); h != "" {
		return h
	}
	return filepath.Join(home, ".codex")
}

func exists(p string) bool { _, err := os.Stat(p); return err == nil }

// Run connects every app it finds and returns one result per app.
func Run(ctx context.Context, e Env) []Result {
	var rs []Result
	if !strings.HasPrefix(e.MCPBase, "https://") && !strings.HasPrefix(e.MCPBase, "http://localhost") {
		return []Result{{App: "dittoSPACE", Detail: "this PC is not paired yet"}}
	}
	if _, err := fs.Stat(e.Assets, "integrations/skills"); err != nil {
		return []Result{{App: "dittoSPACE", Detail: "this build has no integration files (build it with scripts/build.sh)"}}
	}
	dirs := make([]string, 0, len(e.ClaudeRuntimes))
	for d := range e.ClaudeRuntimes {
		dirs = append(dirs, d)
	}
	sort.Strings(dirs)
	for _, d := range dirs {
		rs = append(rs, claude(ctx, e, d, e.ClaudeRuntimes[d]))
	}
	if HasCodex(e.Home) || e.CodexCLI != "" {
		rs = append(rs, codex(ctx, e))
	}
	if HasAntigravity(e.Home) {
		rs = append(rs, antigravity(e))
	}
	if len(rs) == 0 {
		rs = append(rs, Result{App: "dittoSPACE", Detail: "found no Claude Code, Codex or Antigravity on this PC"})
	}
	return rs
}

func pretty(home, p string) string {
	if r, err := filepath.Rel(home, p); err == nil && !strings.HasPrefix(r, "..") {
		return "~/" + filepath.ToSlash(r)
	}
	return p
}

// ---------------------------------------------------------------- Claude Code

func claude(ctx context.Context, e Env, dir, rt string) Result {
	r := Result{App: "Claude Code (" + pretty(e.Home, dir) + ")"}
	if e.ClaudeCLI == "" {
		r.Detail = "the claude command was not found"
		return r
	}
	// The marketplace: integrations/ and .claude-plugin/ unpacked into
	// ~/.dittospace/marketplace (refreshed every time).
	mk := filepath.Join(e.Data, "marketplace")
	if err := unpack(e.Assets, ".claude-plugin", filepath.Join(mk, ".claude-plugin")); err != nil {
		r.Detail = err.Error()
		return r
	}
	if err := unpack(e.Assets, "integrations/claude", filepath.Join(mk, "integrations", "claude")); err != nil {
		r.Detail = err.Error()
		return r
	}
	// Stamp the plugin version with a hash of its files, so "plugin update"
	// picks up new commands and skills from this exe with no git involved.
	ver, err := stampPluginVersion(e.Assets, filepath.Join(mk, "integrations", "claude", "dittospace", ".claude-plugin", "plugin.json"),
		filepath.Join(e.Data, "marketplace.stamp"), time.Now())
	if err != nil {
		r.Detail = err.Error()
		return r
	}
	env := os.Environ()
	if filepath.Base(dir) != ".claude" {
		env = append(env, "CLAUDE_CONFIG_DIR="+dir)
	} else {
		env = withoutVar(env, "CLAUDE_CONFIG_DIR")
	}
	cl := func(args ...string) ([]byte, error) {
		c := exec.CommandContext(ctx, e.ClaudeCLI, args...)
		c.Env = env
		if e.Prepare != nil {
			e.Prepare(c)
		}
		return c.CombinedOutput()
	}
	if out, err := cl("plugin", "marketplace", "add", mk); err != nil {
		if out2, err2 := cl("plugin", "marketplace", "update", "dittospace"); err2 != nil {
			r.Detail = "adding the plugin marketplace failed: " + short(out) + " " + short(out2)
			return r
		}
	}
	if out, err := cl("plugin", "install", "dittospace@dittospace"); err != nil {
		r.Detail = "installing the plugin failed: " + short(out)
		return r
	}
	if out, err := cl("plugin", "update", "dittospace@dittospace"); err != nil {
		r.Detail = "updating the plugin to " + ver + " failed: " + short(out)
		return r
	}
	// The plugin carries no MCP server (a bundled one breaks in cloud sessions,
	// which use the account's claude.ai connector). On a PC the server is a
	// user-scope entry with this account's own URL.
	url := e.MCPBase + "/" + rt
	_, _ = cl("mcp", "remove", "--scope", "user", "dittospace")
	if out, err := cl("mcp", "add", "--scope", "user", "--transport", "http", "dittospace", url); err != nil {
		r.Detail = "adding the dittospace MCP server failed: " + short(out)
		return r
	}
	r.OK = true
	r.Detail = "sign in: claude mcp login dittospace, or /mcp in Claude Code (" + rt + ")"
	return r
}

// ---------------------------------------------------------------- Codex

func codex(_ context.Context, e Env) Result {
	r := Result{App: "Codex"}
	home := codexHome(e.Home)
	if err := unpackSkills(e.Assets, filepath.Join(e.Home, ".agents", "skills")); err != nil {
		r.Detail = err.Error()
		return r
	}
	snip, err := fs.ReadFile(e.Assets, "integrations/codex/AGENTS.snippet.md")
	if err == nil {
		err = replaceBlock(filepath.Join(home, "AGENTS.md"), string(snip))
	}
	if err != nil {
		r.Detail = err.Error()
		return r
	}
	if p, err := fs.ReadFile(e.Assets, "integrations/codex/prompts/dittospace-own.md"); err == nil {
		// /prompts:dittospace-own <project> (Codex custom prompt)
		if err := writeAtomic(filepath.Join(home, "prompts", "dittospace-own.md"), p); err != nil {
			r.Detail = err.Error()
			return r
		}
	}
	if err := copyFiles(e.Assets, "integrations/codex/prompts", filepath.Join(home, "prompts")); err != nil {
		r.Detail = err.Error()
		return r
	}
	url := e.MCPBase + "/" + e.CodexRuntime
	if err := codexConfig(filepath.Join(home, "config.toml"), url); err != nil {
		r.Detail = err.Error()
		return r
	}
	r.OK = true
	if e.CodexCLI != "" && e.Background != nil {
		c := exec.Command(e.CodexCLI, "mcp", "login", "dittospace")
		if e.Prepare != nil {
			e.Prepare(c)
		}
		if err := e.Background(c); err == nil {
			r.Detail = "approve the page that opened in your browser"
			return r
		}
	}
	r.Detail = "sign in: codex mcp login dittospace"
	return r
}

// codexConfig sets mcp_oauth_credentials_store = "keyring" and
// [features] secret_auth_storage = false, so Codex writes MCP OAuth tokens
// straight into the OS credential store. (On Windows Codex otherwise keeps
// them in an encrypted file, ~/.codex/secrets/mcp_oauth.age, with only the
// file's key in Credential Manager.) It also sets
// [mcp_servers.dittospace] url = …, with no bearer token. Everything else in
// the file is kept.
func codexConfig(path, url string) error {
	b, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	var out []string
	table, haveStore, haveFeatures := "", false, false
	for _, line := range strings.Split(strings.ReplaceAll(strings.TrimRight(string(b), "\n"), "\r\n", "\n"), "\n") {
		t := strings.TrimSpace(line)
		if strings.HasPrefix(t, "[") {
			table = strings.TrimSpace(strings.Trim(strings.SplitN(t, "#", 2)[0], "[] \t"))
			if table == "features" {
				haveFeatures = true
				out = append(out, line, "secret_auth_storage = false")
				continue
			}
		}
		key := strings.TrimSpace(strings.SplitN(t, "=", 2)[0])
		switch {
		case table == "mcp_servers.dittospace" || strings.HasPrefix(table, "mcp_servers.dittospace."):
			continue
		case table == "" && key == "features.secret_auth_storage",
			table == "features" && key == "secret_auth_storage":
			continue
		case table == "" && key == "mcp_oauth_credentials_store":
			haveStore = true
			line = `mcp_oauth_credentials_store = "keyring"`
		}
		if !(len(out) == 0 && t == "") {
			out = append(out, line)
		}
	}
	if !haveStore {
		out = append([]string{`mcp_oauth_credentials_store = "keyring"`}, out...)
	}
	for len(out) > 0 && strings.TrimSpace(out[len(out)-1]) == "" {
		out = out[:len(out)-1]
	}
	if !haveFeatures {
		out = append(out, "", "[features]", "secret_auth_storage = false")
	}
	out = append(out, "", "[mcp_servers.dittospace]", "url = "+strconv.Quote(url))
	return writeAtomic(path, []byte(strings.Join(out, "\n")+"\n"))
}

// ---------------------------------------------------------------- Antigravity

func antigravity(e Env) Result {
	r := Result{App: "Antigravity"}
	g := filepath.Join(e.Home, ".gemini", "config")
	if err := unpackSkills(e.Assets, filepath.Join(g, "skills")); err != nil {
		r.Detail = err.Error()
		return r
	}
	rule, err := fs.ReadFile(e.Assets, "integrations/antigravity/rules/dittospace.md")
	if err == nil {
		err = writeAtomic(filepath.Join(g, "rules", "dittospace.md"), rule)
	}
	if err != nil {
		r.Detail = err.Error()
		return r
	}
	url := e.MCPBase + "/" + e.AGRuntime
	if err := jsonSet(filepath.Join(g, "mcp_config.json"), url, "mcpServers", "dittospace", "serverUrl"); err != nil {
		r.Detail = err.Error()
		return r
	}
	r.OK = true
	if e.AGSignIn == nil {
		r.Detail = agManual
		return r
	}
	// Ask the running Antigravity to start its sign-in; it may need a few
	// seconds to pick up the server we just added.
	var signErr error
	for i := 0; i < 8; i++ {
		var authURL string
		if authURL, signErr = e.AGSignIn("dittospace"); signErr == nil {
			if e.OpenURL != nil {
				signErr = e.OpenURL(authURL)
			}
			if signErr == nil {
				r.Detail = "approve the page that opened in your browser"
				return r
			}
			break
		}
		if errors.Is(signErr, ErrAppNotRunning) {
			break
		}
		time.Sleep(2 * time.Second)
	}
	if errors.Is(signErr, ErrAppNotRunning) {
		r.Detail = "open Antigravity, then press Connect apps again to sign it in"
	} else {
		r.Detail = "couldn't start Antigravity's sign-in (" + signErr.Error() + "); " + agManual
	}
	return r
}

// agManual is the by-hand sign-in path in Antigravity 2.38 (verified in its UI).
const agManual = "in Antigravity: left sidebar Plugins > Installed > MCP Servers > Authenticate next to dittospace, Approve, then paste the code and Submit"

// ErrAppNotRunning: the app must be open for this step.
var ErrAppNotRunning = errors.New("the app is not running")

// ---------------------------------------------------------------- files

func unpack(src fs.FS, from, to string) error {
	if err := os.RemoveAll(to); err != nil {
		return err
	}
	return fs.WalkDir(src, from, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(filepath.FromSlash(from), filepath.FromSlash(p))
		dst := filepath.Join(to, rel)
		if d.IsDir() {
			return os.MkdirAll(dst, 0o755)
		}
		b, err := fs.ReadFile(src, p)
		if err != nil {
			return err
		}
		return os.WriteFile(dst, b, 0o644)
	})
}

// copyFiles writes each file of from into to, leaving the other files in
// to alone (the user's own Codex prompts live there too).
func copyFiles(src fs.FS, from, to string) error {
	ents, err := fs.ReadDir(src, from)
	if err != nil {
		return err
	}
	for _, e := range ents {
		if e.IsDir() {
			continue
		}
		b, err := fs.ReadFile(src, from+"/"+e.Name())
		if err != nil {
			return err
		}
		if err := writeAtomic(filepath.Join(to, e.Name()), b); err != nil {
			return err
		}
	}
	return nil
}

// stampPluginVersion gives the unpacked plugin a version that changes
// whenever its files change, so "claude plugin update" picks up new
// commands and skills from this exe with no git involved. The version is
// <major>.<minor>.<unix seconds of the change>, which only ever goes up;
// the content hash and version are kept in <pluginJSON>.stamp beside the
// marketplace. Returns the version.
func stampPluginVersion(src fs.FS, pluginJSON, stampFile string, now time.Time) (string, error) {
	h := sha256.New()
	err := fs.WalkDir(src, "integrations/claude", func(p string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		b, err := fs.ReadFile(src, p)
		if err != nil {
			return err
		}
		fmt.Fprintf(h, "%s\x00%d\x00", p, len(b))
		h.Write(b)
		return nil
	})
	if err != nil {
		return "", err
	}
	sum := hex.EncodeToString(h.Sum(nil))
	b, err := os.ReadFile(pluginJSON)
	if err != nil {
		return "", err
	}
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		return "", err
	}
	base, _ := m["version"].(string)
	parts := strings.SplitN(base, ".", 3)
	if len(parts) < 2 {
		parts = []string{"0", "1"}
	}
	v := ""
	if old, err := os.ReadFile(stampFile); err == nil {
		if f := strings.Fields(string(old)); len(f) == 2 && f[0] == sum && strings.HasPrefix(f[1], parts[0]+"."+parts[1]+".") {
			v = f[1]
		}
	}
	if v == "" {
		v = parts[0] + "." + parts[1] + "." + strconv.FormatInt(now.Unix(), 10)
		if err := writeAtomic(stampFile, []byte(sum+" "+v+"\n")); err != nil {
			return "", err
		}
	}
	m["version"] = v
	out, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return "", err
	}
	return v, writeAtomic(pluginJSON, append(out, '\n'))
}

// unpackSkills replaces each dittoSPACE skill folder in dest, leaving the
// user's other skills alone.
func unpackSkills(src fs.FS, dest string) error {
	ents, err := fs.ReadDir(src, "integrations/skills")
	if err != nil {
		return err
	}
	for _, s := range ents {
		if s.IsDir() {
			if err := unpack(src, "integrations/skills/"+s.Name(), filepath.Join(dest, s.Name())); err != nil {
				return err
			}
		}
	}
	return nil
}

// replaceBlock swaps the <!-- dittospace:begin … dittospace:end --> block
// in path for block (appending it the first time).
func replaceBlock(path, block string) error {
	b, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	s := string(b)
	if i := strings.Index(s, "<!-- dittospace:begin"); i >= 0 {
		if j := strings.Index(s[i:], "<!-- dittospace:end -->"); j >= 0 {
			s = s[:i] + s[i+j+len("<!-- dittospace:end -->"):]
		}
	}
	s = strings.TrimRight(s, "\r\n")
	if s != "" {
		s += "\n\n"
	}
	return writeAtomic(path, []byte(s+strings.TrimRight(block, "\r\n")+"\n"))
}

// jsonSet sets file[k1][k2]… = v, creating objects on the way and keeping
// everything else. A file that isn't valid JSON is left alone.
func jsonSet(path, v string, keys ...string) error {
	b, err := os.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	root := map[string]any{}
	if len(bytes.TrimSpace(b)) > 0 {
		if err := json.Unmarshal(b, &root); err != nil {
			return fmt.Errorf("%s is not valid JSON, so it was left alone: %v", path, err)
		}
	}
	o := root
	for _, k := range keys[:len(keys)-1] {
		next, ok := o[k].(map[string]any)
		if !ok {
			next = map[string]any{}
			o[k] = next
		}
		o = next
	}
	o[keys[len(keys)-1]] = v
	out, err := json.MarshalIndent(root, "", "  ")
	if err != nil {
		return err
	}
	return writeAtomic(path, append(out, '\n'))
}

func writeAtomic(path string, b []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	tmp := path + ".dittospace.tmp"
	if err := os.WriteFile(tmp, b, 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

func withoutVar(env []string, name string) []string {
	out := env[:0:0]
	for _, kv := range env {
		if !strings.HasPrefix(strings.ToUpper(kv), strings.ToUpper(name)+"=") {
			out = append(out, kv)
		}
	}
	return out
}

func short(b []byte) string {
	s := strings.TrimSpace(string(b))
	if len(s) > 200 {
		s = s[:200] + "…"
	}
	return s
}

// Summary is one line per app for a toast.
func Summary(rs []Result) string {
	var lines []string
	for _, r := range rs {
		mark := "✓"
		if !r.OK {
			mark = "✗"
		}
		lines = append(lines, mark+" "+r.App+": "+r.Detail)
	}
	return strings.Join(lines, "\n")
}
