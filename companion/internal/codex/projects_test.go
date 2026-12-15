package codex

import (
	"os"
	"path/filepath"
	"testing"
)

func TestProjectDir(t *testing.T) {
	p := filepath.Join(t.TempDir(), "config.toml")
	_ = os.WriteFile(p, []byte(`model = "x"
[projects."D:\\workspace\\dittoCAD"]
trust_level = "trusted"
[projects.'/home/e/ditto3D']
trust_level = "trusted"
`), 0o600)
	for name, want := range map[string]string{"dittocad": `D:\workspace\dittoCAD`, "ditto3D": "/home/e/ditto3D"} {
		if got, err := ProjectDir(p, name); err != nil || got != want {
			t.Fatalf("%s: %q %v", name, got, err)
		}
	}
	if _, err := ProjectDir(p, "nope"); err == nil {
		t.Fatal("unknown project must fail")
	}
}
