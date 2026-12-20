package codex

import (
	"os"
	"path/filepath"
	"testing"
)

func TestProjectDir(t *testing.T) {
	unlistedDir := t.TempDir()
	p := filepath.Join(t.TempDir(), "config.toml")
	_ = os.WriteFile(p, []byte(`model = "x"
[projects."D:\\projects\\dittoCAD"]
trust_level = "trusted"
[projects.'/home/e/ditto3D']
trust_level = "trusted"
[projects.'/home/e/untrustedProj']
trust_level = "untrusted"
`), 0o600)
	for name, want := range map[string]string{
		"dittocad":              `D:\projects\dittoCAD`,
		"ditto3D":               "/home/e/ditto3D",
		`d:\projects\dittocad\`: `D:\projects\dittoCAD`,
		"/home/e/ditto3D/":      "/home/e/ditto3D",
	} {
		if got, err := ProjectDir(p, name); err != nil || got != want {
			t.Fatalf("%s: %q %v", name, got, err)
		}
	}
	if _, err := ProjectDir(p, "nope"); err == nil {
		t.Fatal("unknown project must fail")
	}
	if _, err := ProjectDir(p, unlistedDir); err == nil {
		t.Fatalf("arbitrary existing directory %q not in config.toml must be refused", unlistedDir)
	}
	if _, err := ProjectDir(p, "untrustedProj"); err == nil {
		t.Fatal("explicitly untrusted project must be refused")
	}
	if _, err := ProjectDir(p, "/home/e/untrustedProj"); err == nil {
		t.Fatal("explicitly untrusted project path must be refused")
	}
}
