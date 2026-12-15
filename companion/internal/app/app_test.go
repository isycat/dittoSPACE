package app

import (
	"context"
	"log/slog"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/platform/fake"
	"path/filepath"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

func TestWakeSentenceMatchesSpec(t *testing.T) {
	// spec §5.3
	want := "dittoSPACE wake w_8f2c. Quiet mode: off. Call inbox_read with this wake id and repeat until it returns idle."
	if got := WakeSentence("w_8f2c", false); got != want {
		t.Fatalf("got %q", got)
	}
}

func TestCredsRoundTrip(t *testing.T) {
	s := platform.NewPlainFileStore(filepath.Join(t.TempDir(), "cred.bin"))
	in := Creds{RefreshToken: "r", Device: "pc-main", Runtimes: []string{"codex-local"}, Tokens: map[string]string{"codex-local": "dsp_x"}}
	if err := saveCreds(s, in); err != nil {
		t.Fatal(err)
	}
	out, err := loadCreds(s)
	if err != nil || out.Device != "pc-main" || out.Tokens["codex-local"] != "dsp_x" {
		t.Fatalf("%+v %v", out, err)
	}
}

func TestCoreOnFakePlatform(t *testing.T) {
	fos := fake.New(t.TempDir())
	a, err := Load(fos.Platform(), "test", "/opt/dsc", slog.Default(), "")
	if err != nil {
		t.Fatal(err)
	}
	a.cfg.Runtimes = []config.Runtime{{ID: "codex-local", Name: "Codex", Exe: "codex", KeepRunning: true, Heavy: true}}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a.init(ctx)
	a.start(ctx, nil)

	if len(fos.Started) != 1 {
		t.Fatalf("supervisor should start keep-running runtimes: %v", fos.Started)
	}
	fos.FireSteam(570)
	if s := a.quiet.State(); !s.On || s.Reason != "steam" {
		t.Fatalf("steam should turn quiet on: %+v", s)
	}
	if err := a.control(ctx, "quiet_off"); err != nil {
		t.Fatal(err)
	}
	if err := a.control(ctx, "pause"); err != nil || !a.paused {
		t.Fatal("pause control")
	}
	if _, err := a.wakeCodex(ctx, deliveries.Delivery{WakeID: "w_1"}); err == nil || err.Error() != "device_paused" {
		t.Fatalf("paused device must refuse local wakes, got %v", err)
	}
	if err := a.control(ctx, "nonsense"); err == nil {
		t.Fatal("unknown control must fail")
	}
	fos.FireResume() // must not panic when not paired
}
