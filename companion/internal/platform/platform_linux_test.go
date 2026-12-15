//go:build linux

package platform

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestParseSteamRegistry(t *testing.T) {
	vdf := []byte(`"Registry"
{
	"HKCU"
	{
		"Software"
		{
			"Valve"
			{
				"Steam"
				{
					"RunningAppID"		"427520"
				}
			}
		}
	}
}`)
	if got := ParseSteamRegistry(vdf); got != 427520 {
		t.Fatal(got)
	}
	if ParseSteamRegistry([]byte(`"RunningAppID" "0"`)) != 0 || ParseSteamRegistry(nil) != 0 {
		t.Fatal("want 0")
	}
}

func TestWatchFileSeesRewrite(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "registry.vdf")
	_ = os.WriteFile(p, []byte(`"RunningAppID" "0"`), 0o600)
	got := make(chan uint32, 4)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if err := watchFile(ctx, p, func(b []byte) { got <- ParseSteamRegistry(b) }); err != nil {
		t.Fatal(err)
	}
	if v := <-got; v != 0 {
		t.Fatal(v)
	}
	// Steam rewrites via a temp file + rename.
	tmp := p + ".tmp"
	_ = os.WriteFile(tmp, []byte(`"RunningAppID" "570"`), 0o600)
	_ = os.Rename(tmp, p)
	select {
	case v := <-got:
		if v != 570 {
			t.Fatal(v)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no change seen")
	}
}

func TestDesktopFiles(t *testing.T) {
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	t.Setenv("XDG_DATA_HOME", t.TempDir())
	if err := setAutostart("/opt/ditto space/companion", true); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(filepath.Join(os.Getenv("XDG_CONFIG_HOME"), "autostart", "dittospace-companion.desktop"))
	if !strings.Contains(string(b), `Exec="/opt/ditto space/companion"`) {
		t.Fatalf("%s", b)
	}
	if err := setAutostart("x", false); err != nil {
		t.Fatal(err)
	}
	_ = registerURIScheme("/opt/c") // xdg-mime may be missing on CI; the file must exist anyway
	b, _ = os.ReadFile(filepath.Join(os.Getenv("XDG_DATA_HOME"), "applications", "dittospace-companion-url.desktop"))
	if !strings.Contains(string(b), "x-scheme-handler/dittospace") || !strings.Contains(string(b), `"/opt/c" %u`) {
		t.Fatalf("%s", b)
	}
}
