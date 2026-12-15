package config

import (
	"path/filepath"
	"testing"
	"time"
)

func TestLoadMissingGivesDefault(t *testing.T) {
	c, err := Load(filepath.Join(t.TempDir(), "none.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	if !c.Quiet.AutoSteam || c.Quiet.Cooldown != 10*time.Minute {
		t.Fatalf("unexpected default: %+v", c.Quiet)
	}
}

func TestSaveLoadRoundTrip(t *testing.T) {
	p := filepath.Join(t.TempDir(), "sub", "companion.yaml")
	in := Default()
	in.Backend = "https://example.run.app"
	in.Runtimes = []Runtime{{ID: "codex-local", Name: "Codex", Exe: `C:\Codex\Codex.exe`, KeepRunning: true, Heavy: true}}
	in.Quiet.Games = []string{"factorio.exe"}
	if err := Save(p, in); err != nil {
		t.Fatal(err)
	}
	out, err := Load(p)
	if err != nil {
		t.Fatal(err)
	}
	if out.Backend != in.Backend || len(out.Runtimes) != 1 || out.Runtimes[0].Exe != in.Runtimes[0].Exe || out.Quiet.Games[0] != "factorio.exe" {
		t.Fatalf("round trip lost data: %+v", out)
	}
}

func TestValidateDuplicateRuntime(t *testing.T) {
	c := Default()
	c.Runtimes = []Runtime{{ID: "a", Exe: "x"}, {ID: "a", Exe: "y"}}
	if c.Validate() == nil {
		t.Fatal("want error for duplicate runtime")
	}
}
