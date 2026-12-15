package app

import (
	"context"
	"log/slog"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/platform/fake"
)

func TestNoticeCards(t *testing.T) {
	fos := fake.New(t.TempDir())
	a, err := Load(fos.Platform(), "test", "/opt/dsc", slog.Default(), "")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a.init(ctx)
	a.start(ctx, nil)
	a.cfg.Backend = "https://ds.example"

	err = a.showNotice(deliveries.Delivery{WakeID: "w_ntf_1", Route: deliveries.RouteNotify, Kind: "mention",
		Coordinator: "cmp-coord", Title: "cmp-coord mentioned you", Body: "👍 for 30 s?", Link: "/chat/general/12"})
	if err != nil {
		t.Fatal(err)
	}
	c := fos.Cards[0]
	if c.Avatar != '🤖' || len(c.Buttons) != 2 || c.Buttons[0].ID != "approve" || c.Buttons[1].ID != "open" {
		t.Fatalf("mention card %+v", c)
	}
	fos.CardClicks[0]("open")
	if len(fos.Opened) != 1 || fos.Opened[0] != "https://ds.example/chat/general/12" {
		t.Fatalf("open: %v", fos.Opened)
	}
	if err := a.showNotice(deliveries.Delivery{Kind: "format_c"}); err == nil {
		t.Fatal("unknown kinds must fail")
	}
	for _, bad := range []string{"https://evil.example/x", "//evil.example/x", "javascript:alert(1)", "x"} {
		if _, ok := a.webLink(bad); ok {
			t.Fatalf("link %q must not open", bad)
		}
	}

	// A game turns quiet on: one card; Turn off overrides the running game.
	fos.FireSteam(570)
	var qc int = -1
	for i, c := range fos.Cards {
		if c.Title == "Quiet mode on" {
			qc = i
		}
	}
	if qc < 0 || !fos.Cards[qc].DropIfHeld {
		t.Fatalf("no quiet card: %+v", fos.Cards)
	}
	fos.CardClicks[qc]("off")
	if a.quiet.State().On {
		t.Fatal("Turn off must turn quiet off while the game runs")
	}
}
