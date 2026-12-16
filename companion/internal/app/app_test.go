package app

import (
	"context"
	"errors"
	"log/slog"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/platform/fake"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

func TestWakeMessage(t *testing.T) {
	d := deliveries.Delivery{WakeID: "w_8f2c", Coordinator: "c1"}
	if got, want := WakeMessage(d), "dittoSPACE wake w_8f2c for c1. Call inbox_read with this wake id to confirm it."; got != want {
		t.Fatalf("got %q", got)
	}
	d.Digest = "dittoSPACE wake w_8f2c for c1. text"
	if WakeMessage(d) != d.Digest {
		t.Fatal("the backend's text is sent as is")
	}
}

func TestCredsRoundTrip(t *testing.T) {
	s := fake.New(t.TempDir()).Platform().Secrets
	in := Creds{RefreshToken: "r", Device: "pc-main", Runtimes: []string{"codex-local"}, Tokens: map[string]string{"codex-local": "dsp_x"}}
	if err := saveCreds(s, in); err != nil {
		t.Fatal(err)
	}
	out, err := loadCreds(s)
	if err != nil || out.Device != "pc-main" || out.Tokens["codex-local"] != "dsp_x" || out.Runtimes[0] != "codex-local" {
		t.Fatalf("%+v %v", out, err)
	}
	if err := deleteCreds(s); err != nil {
		t.Fatal(err)
	}
	if _, err := loadCreds(s); !errors.Is(err, platform.ErrNoSecret) {
		t.Fatalf("still paired after delete: %v", err)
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

func TestPairLinkAsksBeforeNewBackend(t *testing.T) {
	fos := fake.New(t.TempDir())
	a, err := Load(fos.Platform(), "test", "/opt/dsc", slog.Default(), "")
	if err != nil {
		t.Fatal(err)
	}
	if a.cfg.Backend != "" {
		t.Fatalf("no backend may be built in, got %q", a.cfg.Backend)
	}
	a.ctx = context.Background()
	link := "dittospace://pair?backend=https://ds.example"

	fos.ConfirmAnswer = false
	a.pairFromLink(link)
	if len(fos.Asked) != 1 || a.cfg.Backend != "" {
		t.Fatalf("declined link must not set backend: asked=%v backend=%q", fos.Asked, a.cfg.Backend)
	}

	a.cfg.Device = "dev_1" // paired elsewhere: a link must not switch it
	a.cfg.Backend = "https://mine.example"
	a.pairFromLink(link)
	if len(fos.Asked) != 1 || a.cfg.Backend != "https://mine.example" {
		t.Fatalf("paired companion switched backend: %q", a.cfg.Backend)
	}
}
