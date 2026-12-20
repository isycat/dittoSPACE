package app

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/platform"
	"github.com/isycat/dittoSPACE/companion/internal/platform/fake"
	"github.com/isycat/dittoSPACE/companion/internal/update"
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

func TestPairLinkDoesNotPersistBeforeFinishAndUnpairClearsState(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/companion/config" {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"project_id":"p1","api_key":"k1","database":"dittospace"}`))
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()

	fos := fake.New(t.TempDir())
	a, err := Load(fos.Platform(), "test", "/opt/dsc", slog.Default(), "")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a.init(ctx)
	a.ctx = ctx

	// Approving a pair link opens the browser and records in-memory pending
	// pairing, but must NOT persist Backend or allow self-updates until pairing completes.
	fos.ConfirmAnswer = true
	a.pairFromLink("dittospace://pair?backend=" + srv.URL)
	if a.cfg.Backend != "" {
		t.Fatalf("pairFromLink must not persist Backend before finishPairing: got %q", a.cfg.Backend)
	}
	if loaded, err := config.Load(a.CfgPath); err != nil || loaded.Backend != "" {
		t.Fatalf("saved companion.yaml must not have uncompleted backend: %+v %v", loaded, err)
	}
	if a.pending == nil || a.pending.Backend != srv.URL {
		t.Fatalf("pending pairing missing backend: %+v", a.pending)
	}
	if _, err := a.updateClient(ctx); err == nil {
		t.Fatal("unpaired companion must refuse self-update")
	}

	// Simulate paired state, verify PinnedPublicKey overrides TOFU key, then unpair.
	pub, _, _ := ed25519.GenerateKey(nil)
	pinned := base64.StdEncoding.EncodeToString(pub)
	prevPinned := update.PinnedPublicKey
	update.PinnedPublicKey = pinned
	defer func() { update.PinnedPublicKey = prevPinned }()

	a.cfg.Backend = srv.URL
	a.cfg.Device = "pc-test"
	a.cfg.UpdateKey = "not-used-when-pinned"
	a.creds = Creds{RefreshToken: "ref-1", Device: "pc-test"}
	uc, err := a.updateClient(ctx)
	if err != nil || string(uc.Key) != string(pub) {
		t.Fatalf("updateClient must honor build-time PinnedPublicKey: uc=%+v err=%v", uc, err)
	}

	a.unpair()
	if a.cfg.Device != "" || a.cfg.UpdateKey != "" || a.creds.RefreshToken != "" || a.pending != nil {
		t.Fatalf("unpair must clear device, update key, creds, and pending: cfg=%+v creds=%+v pending=%+v", a.cfg, a.creds, a.pending)
	}
	loaded, err := config.Load(a.CfgPath)
	if err != nil || loaded.Device != "" || loaded.UpdateKey != "" {
		t.Fatalf("unpair must persist cleared device/update_key: %+v %v", loaded, err)
	}
	if _, err := a.updateClient(ctx); err == nil {
		t.Fatal("unpaired companion must refuse self-update after unpair")
	}
}

func TestOpenWebURLRejectsUnsafeTargets(t *testing.T) {
	fos := fake.New(t.TempDir())
	a, err := Load(fos.Platform(), "test", "/opt/dsc", slog.Default(), "")
	if err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"file:///C:/Windows/calc.exe", `\\evil\share\x.exe`, "http://evil.example", "ms-msdt:/id X"} {
		if err := a.openWebURL(bad); err == nil {
			t.Fatalf("openWebURL must reject %q", bad)
		}
	}
	if len(fos.Opened) != 0 {
		t.Fatalf("rejected URLs must not reach Desktop.Open: %v", fos.Opened)
	}
	if err := a.openWebURL("https://dittospace.example/chat"); err != nil {
		t.Fatalf("openWebURL must allow https: %v", err)
	}
	if len(fos.Opened) != 1 || !strings.HasPrefix(fos.Opened[0], "https://") {
		t.Fatalf("unexpected opened: %v", fos.Opened)
	}
}
