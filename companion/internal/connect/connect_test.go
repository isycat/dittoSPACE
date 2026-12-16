package connect

import (
	"context"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/fstest"
	"time"
)

func TestDetectClaudeDirs(t *testing.T) {
	home := t.TempDir()
	for _, d := range []string{".claude-alt", ".claude", ".codex", ".claude-work"} {
		_ = os.Mkdir(filepath.Join(home, d), 0o755)
	}
	_ = os.WriteFile(filepath.Join(home, ".claude.json"), nil, 0o644)
	got := DetectClaudeDirs(home, nil)
	want := map[string]string{
		filepath.Join(home, ".claude"):      "claude-1",
		filepath.Join(home, ".claude-alt"):  "claude-2",
		filepath.Join(home, ".claude-work"): "claude-3",
	}
	if len(got) != len(want) {
		t.Fatalf("got %v", got)
	}
	for k, v := range want {
		if got[k] != v {
			t.Fatalf("%s = %q, want %q (all %v)", k, got[k], v, got)
		}
	}
	// Known ids stay put; new dirs take the next free id; gone dirs drop.
	known := map[string]string{filepath.Join(home, ".claude-alt"): "claude-1", filepath.Join(home, ".gone"): "claude-9"}
	got = DetectClaudeDirs(home, known)
	if got[filepath.Join(home, ".claude-alt")] != "claude-1" || got[filepath.Join(home, ".claude")] != "claude-2" ||
		got[filepath.Join(home, ".claude-work")] != "claude-3" || len(got) != 3 {
		t.Fatalf("with known: %v", got)
	}
}

func TestCodexConfig(t *testing.T) {
	p := filepath.Join(t.TempDir(), "config.toml")
	old := "model = \"gpt-5\"\r\nmcp_oauth_credentials_store = \"auto\"\r\n\r\n[features]\r\nsecret_auth_storage = true\r\nfoo = true\r\n\r\n[mcp_servers.dittospace]\r\nurl = \"https://old/mcp\"\r\nbearer_token_env_var = \"DITTOSPACE_TOKEN\"\r\n\r\n[mcp_servers.other]\r\nurl = \"x\"\r\n"
	if err := os.WriteFile(p, []byte(old), 0o644); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 2; i++ { // idempotent
		if err := codexConfig(p, "https://ds.example/mcp/codex-local"); err != nil {
			t.Fatal(err)
		}
	}
	b, _ := os.ReadFile(p)
	s := string(b)
	for _, w := range []string{`mcp_oauth_credentials_store = "keyring"`, `model = "gpt-5"`, "[mcp_servers.other]", "[mcp_servers.dittospace]\nurl = \"https://ds.example/mcp/codex-local\"\n", "[features]\nsecret_auth_storage = false\nfoo = true\n"} {
		if !strings.Contains(s, w) {
			t.Fatalf("missing %q in:\n%s", w, s)
		}
	}
	if strings.Contains(s, "bearer") || strings.Contains(s, "old/mcp") || strings.Count(s, "[mcp_servers.dittospace]") != 1 {
		t.Fatalf("stale entry kept:\n%s", s)
	}
	if strings.Contains(s, "auto") || strings.Contains(s, "= true\nsecret") || strings.Count(s, "secret_auth_storage") != 1 || strings.Count(s, "[features]") != 1 {
		t.Fatalf("store settings not forced:\n%s", s)
	}
	// A fresh file gets both settings, the store key before any table.
	q := filepath.Join(t.TempDir(), "config.toml")
	if err := codexConfig(q, "u"); err != nil {
		t.Fatal(err)
	}
	b, _ = os.ReadFile(q)
	if string(b) != "mcp_oauth_credentials_store = \"keyring\"\n\n[features]\nsecret_auth_storage = false\n\n[mcp_servers.dittospace]\nurl = \"u\"\n" {
		t.Fatalf("%q", b)
	}
}

func TestJSONSetAndBlock(t *testing.T) {
	d := t.TempDir()
	p := filepath.Join(d, "settings.json")
	_ = os.WriteFile(p, []byte(`{"theme":"dark","pluginConfigs":{"x":1}}`), 0o644)
	if err := jsonSet(p, "u", "pluginConfigs", "dittospace@dittospace", "options", "server_url"); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(p)
	if !strings.Contains(string(b), `"theme": "dark"`) || !strings.Contains(string(b), `"server_url": "u"`) || !strings.Contains(string(b), `"x": 1`) {
		t.Fatal(string(b))
	}
	bad := filepath.Join(d, "bad.json")
	_ = os.WriteFile(bad, []byte("{nope"), 0o644)
	if jsonSet(bad, "u", "a") == nil {
		t.Fatal("broken JSON must be left alone")
	}

	a := filepath.Join(d, "AGENTS.md")
	_ = os.WriteFile(a, []byte("mine\n"), 0o644)
	blk := "<!-- dittospace:begin -->\nv1\n<!-- dittospace:end -->\n"
	_ = replaceBlock(a, blk)
	_ = replaceBlock(a, strings.Replace(blk, "v1", "v2", 1))
	b, _ = os.ReadFile(a)
	if string(b) != "mine\n\n<!-- dittospace:begin -->\nv2\n<!-- dittospace:end -->\n" {
		t.Fatalf("%q", b)
	}
}

func TestRunWithoutCLIs(t *testing.T) {
	home := t.TempDir()
	_ = os.MkdirAll(filepath.Join(home, ".gemini", "antigravity"), 0o755)
	_ = os.MkdirAll(filepath.Join(home, ".codex"), 0o755)
	_ = os.MkdirAll(filepath.Join(home, ".claude"), 0o755)
	_ = os.MkdirAll(filepath.Join(home, ".codex", "prompts"), 0o755)
	_ = os.WriteFile(filepath.Join(home, ".codex", "prompts", "dittospace-own.md"), []byte("old"), 0o644)
	_ = os.MkdirAll(filepath.Join(home, ".agents", "skills", "dittospace-own"), 0o755)
	assets := fstest.MapFS{
		"integrations/skills/dittospace/SKILL.md":      {Data: []byte("skill")},
		"integrations/codex/AGENTS.snippet.md":         {Data: []byte("<!-- dittospace:begin -->\nx\n<!-- dittospace:end -->\n")},
		"integrations/antigravity/rules/dittospace.md": {Data: []byte("rule")},
		"integrations/claude/dittospace/.mcp.json":     {Data: []byte("{}")},
		".claude-plugin/marketplace.json":              {Data: []byte("{}")},
	}
	rs := Run(context.Background(), Env{
		Home: home, MCPBase: "https://ds.example/mcp", Assets: assets, Data: filepath.Join(home, ".dittospace"),
		ClaudeRuntimes: DetectClaudeDirs(home, nil), CodexRuntime: "codex-local", AGRuntime: "antigravity",
	})
	if len(rs) != 3 {
		t.Fatalf("%+v", rs)
	}
	if rs[0].OK || !strings.Contains(rs[0].Detail, "claude command was not found") {
		t.Fatalf("claude: %+v", rs[0])
	}
	if !rs[1].OK || !rs[2].OK {
		t.Fatalf("codex/antigravity: %+v", rs)
	}
	b, _ := os.ReadFile(filepath.Join(home, ".gemini", "config", "mcp_config.json"))
	if !strings.Contains(string(b), "https://ds.example/mcp/antigravity") {
		t.Fatal(string(b))
	}
	if _, err := os.Stat(filepath.Join(home, ".agents", "skills", "dittospace", "SKILL.md")); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(home, ".codex", "prompts", "dittospace-own.md")); !os.IsNotExist(err) {
		t.Fatal("old codex prompt not removed", err)
	}
	if _, err := os.Stat(filepath.Join(home, ".agents", "skills", "dittospace-own")); !os.IsNotExist(err) {
		t.Fatal("old skill dir not removed", err)
	}
	if Run(context.Background(), Env{MCPBase: ""})[0].OK {
		t.Fatal("unpaired must fail")
	}
}

func TestStampPluginVersion(t *testing.T) {
	d := t.TempDir()
	src := fstest.MapFS{"integrations/claude/dittospace/commands/own.md": {Data: []byte("a")}}
	p, st := filepath.Join(d, "plugin.json"), filepath.Join(d, "stamp")
	write := func() { _ = os.WriteFile(p, []byte(`{"name":"dittospace","version":"0.1.0"}`), 0o644) }
	t0 := time.Unix(1000, 0)
	write()
	v1, err := stampPluginVersion(src, p, st, t0)
	if err != nil || v1 != "0.1.1000" {
		t.Fatal(v1, err)
	}
	write() // same files, later: same version
	if v, _ := stampPluginVersion(src, p, st, t0.Add(time.Hour)); v != v1 {
		t.Fatal(v)
	}
	src["integrations/claude/dittospace/commands/own.md"] = &fstest.MapFile{Data: []byte("b")}
	write()
	v2, _ := stampPluginVersion(src, p, st, t0.Add(time.Hour))
	b, _ := os.ReadFile(p)
	if v2 != "0.1.4600" || !strings.Contains(string(b), `"version": "0.1.4600"`) || !strings.Contains(string(b), `"name": "dittospace"`) {
		t.Fatal(v2, string(b))
	}
}

// Every skill in the repo's integrations/skills (own, join, leave, ...)
// reaches Codex and Antigravity, so no command needs a manual install.
func TestAllRepoSkillsInstalled(t *testing.T) {
	repo := os.DirFS(filepath.Join("..", "..", ".."))
	ents, err := fs.ReadDir(repo, "integrations/skills")
	if err != nil || len(ents) == 0 {
		t.Skip("repo integrations not found:", err)
	}
	home := t.TempDir()
	for _, dest := range []string{filepath.Join(home, ".agents", "skills"), filepath.Join(home, ".gemini", "config", "skills")} {
		if err := unpackSkills(repo, dest); err != nil {
			t.Fatal(err)
		}
		for _, e := range ents {
			if !e.IsDir() {
				continue
			}
			if _, err := os.Stat(filepath.Join(dest, e.Name(), "SKILL.md")); err != nil {
				t.Fatalf("%s missing in %s", e.Name(), dest)
			}
		}
	}
	if len(ents) != 1 || ents[0].Name() != "dittospace" {
		t.Fatalf("want exactly one skill, dittospace; got %d", len(ents))
	}
	for _, want := range []string{"SKILL.md", "coordinator.md", "items.md", "chat.md", "worker.md"} {
		if _, err := fs.Stat(repo, "integrations/skills/dittospace/"+want); err != nil {
			t.Fatalf("skill %s missing from the repo", want)
		}
	}
}
