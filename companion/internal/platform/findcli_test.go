package platform

import (
	"os"
	"path/filepath"
	"testing"
)

func touch(t *testing.T, p string) string {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, []byte("x"), 0o755); err != nil {
		t.Fatal(err)
	}
	return p
}

func envOf(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func TestLookupCLIWindows(t *testing.T) {
	cases := []struct {
		name, rel string
		env       map[string]string
	}{
		{"store alias", "la/Microsoft/WindowsApps/codex.exe", nil},
		{"npm global shim", "ad/npm/codex.cmd", nil},
		{"winget link", "la/Microsoft/WinGet/Links/codex.exe", nil},
		{"scoop shim", "home/scoop/shims/codex.exe", nil},
		{"native installer", "home/.local/bin/codex.exe", nil},
		{"program files", "pf/codex/codex.exe", nil},
		{"npm prefix", "custom/codex.cmd", map[string]string{"NPM_CONFIG_PREFIX": "custom"}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			d := t.TempDir()
			env := map[string]string{"LOCALAPPDATA": filepath.Join(d, "la"), "APPDATA": filepath.Join(d, "ad"), "ProgramFiles": filepath.Join(d, "pf")}
			for k, v := range c.env {
				env[k] = filepath.Join(d, v)
			}
			want := touch(t, filepath.Join(d, c.rel))
			if got := lookupCLI("windows", "codex", envOf(env), filepath.Join(d, "home"), ""); got != want {
				t.Fatalf("got %q want %q", got, want)
			}
		})
	}
	// PATH wins over the rest.
	d := t.TempDir()
	touch(t, filepath.Join(d, "la/Microsoft/WindowsApps/codex.exe"))
	want := touch(t, filepath.Join(d, "p1/codex.exe"))
	if got := lookupCLI("windows", "codex", envOf(map[string]string{"LOCALAPPDATA": filepath.Join(d, "la")}), d, filepath.Join(d, "p0")+";"+filepath.Join(d, "p1")); got != want {
		t.Fatalf("PATH: %q", got)
	}
}

func TestLookupCLIUnix(t *testing.T) {
	for _, rel := range []string{
		"home/.local/bin/claude", "home/.claude/local/claude", "home/.npm-global/bin/claude",
		"home/.bun/bin/claude", "home/.volta/bin/claude", "home/.cargo/bin/claude",
		"home/.local/share/flatpak/exports/bin/claude", "home/.nvm/versions/node/v20.11.1/bin/claude",
	} {
		t.Run(rel, func(t *testing.T) {
			d := t.TempDir()
			want := touch(t, filepath.Join(d, rel))
			if got := lookupCLI("linux", "claude", envOf(nil), filepath.Join(d, "home"), ""); got != want {
				t.Fatalf("got %q want %q", got, want)
			}
		})
	}
	// Newest nvm version wins; npm prefix is honoured.
	d := t.TempDir()
	touch(t, filepath.Join(d, "home/.nvm/versions/node/v9.1.0/bin/codex"))
	want := touch(t, filepath.Join(d, "home/.nvm/versions/node/v20.2.0/bin/codex"))
	if got := lookupCLI("linux", "codex", envOf(nil), filepath.Join(d, "home"), ""); got != want {
		t.Fatalf("nvm: %q", got)
	}
	want = touch(t, filepath.Join(d, "pre/bin/codex"))
	if got := lookupCLI("linux", "codex", envOf(map[string]string{"NPM_CONFIG_PREFIX": filepath.Join(d, "pre")}), filepath.Join(d, "home"), ""); got != want {
		t.Fatalf("prefix: %q", got)
	}
	// System locations are on the list.
	cs := cliCandidates("linux", "codex", envOf(nil), "/h", "")
	for _, w := range []string{"/usr/local/bin/codex", "/snap/bin/codex", "/var/lib/flatpak/exports/bin/codex", "/opt/codex/bin/codex", "/opt/homebrew/bin/codex"} {
		found := false
		for _, c := range cs {
			found = found || c == w
		}
		if !found {
			t.Errorf("missing %s", w)
		}
	}
	if lookupCLI("linux", "nothing-here", envOf(nil), t.TempDir(), "") != "" {
		t.Fatal("found a missing tool")
	}
}
