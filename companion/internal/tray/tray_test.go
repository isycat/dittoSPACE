package tray

import (
	"bytes"
	"encoding/binary"
	"image/png"
	"strings"
	"testing"
	"time"
)

func TestIconsDifferPerState(t *testing.T) {
	seen := map[string]IconState{}
	for _, s := range []IconState{Connected, Offline, Quiet, Paused, Error} {
		b := PNG(s, 32, DarkSurface)
		if _, err := png.Decode(bytes.NewReader(b)); err != nil {
			t.Fatal(err)
		}
		if prev, dup := seen[string(b)]; dup {
			t.Fatalf("state %d looks the same as %d", s, prev)
		}
		seen[string(b)] = s
	}
}

func TestICOHeader(t *testing.T) {
	b := ICO(Quiet, LightSurface)
	var h [3]uint16
	_ = binary.Read(bytes.NewReader(b), binary.LittleEndian, &h)
	if h[0] != 0 || h[1] != 1 || h[2] != 5 {
		t.Fatalf("header %v", h)
	}
}

func TestTooltipAndState(t *testing.T) {
	v := View{Paired: true, Connected: true, QuietOn: true, QuietReason: "steam", LastWake: "10:42 cad-coord"}
	if got := Tooltip(v); got != "dittoSPACE · connected · quiet: steam" {
		t.Fatal(got)
	}
	if State(v) != Quiet {
		t.Fatal("want quiet icon")
	}
	v.Err = strings.Repeat("x", 300)
	if len([]rune(Tooltip(v))) > 60 || State(v) != Error {
		t.Fatal("tooltip too long or wrong state")
	}
	if State(View{}) != Offline {
		t.Fatal("unpaired should look offline")
	}
}

func TestHeaderSkipsEmptyParts(t *testing.T) {
	if h := Header(View{Version: "0.1.0-abc"}); h != "dittoSPACE · not paired · v0.1.0-abc" {
		t.Fatalf("got %q", h)
	}
	if h := Header(View{Paired: true, Connected: true, Device: "babybunny", Version: "1"}); h != "dittoSPACE · connected · babybunny · v1" {
		t.Fatalf("got %q", h)
	}
}

func TestMenuLabels(t *testing.T) {
	v := View{Paired: true, Connected: true, Device: "pc-babybunny", QuietOn: true, QuietReason: "game", QuietDetail: "factorio.exe"}
	if s := StatusLine(v); s != "● Connected · babybunny" {
		t.Errorf("status %q", s)
	}
	if s := QuietLabel(v, time.Now()); s != "On · Factorio" {
		t.Errorf("quiet %q", s)
	}
	v.QuietReason, v.QuietUntil = "manual", time.Now().Add(time.Hour)
	if s := QuietLabel(v, time.Now()); !strings.HasPrefix(s, "On until ") {
		t.Errorf("quiet timed %q", s)
	}
	if s := QuietLabel(View{}, time.Now()); s != "Off" {
		t.Errorf("off %q", s)
	}
	if s := CoordRow(Coordinator{Name: "d3d-coord", Runtime: "Antigravity"}, true); s != "d3d-coord\tAntigravity · paused" {
		t.Errorf("row %q", s)
	}
}
