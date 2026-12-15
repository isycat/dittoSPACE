package tray

import (
	"bytes"
	"encoding/binary"
	"image/png"
	"strings"
	"testing"
)

func TestIconsDifferPerState(t *testing.T) {
	seen := map[string]IconState{}
	for _, s := range []IconState{Connected, Offline, Quiet, Paused, Error} {
		b := PNG(s, 32)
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
	b := ICO(Quiet)
	var h [3]uint16
	_ = binary.Read(bytes.NewReader(b), binary.LittleEndian, &h)
	if h[0] != 0 || h[1] != 1 || h[2] != 3 {
		t.Fatalf("header %v", h)
	}
}

func TestTooltipAndState(t *testing.T) {
	v := View{Paired: true, Connected: true, QuietOn: true, QuietReason: "steam", LastWake: "10:42 cad-coord"}
	if got := Tooltip(v); got != "dittoSPACE · connected · quiet: steam · last wake 10:42 cad-coord" {
		t.Fatal(got)
	}
	if State(v) != Quiet {
		t.Fatal("want quiet icon")
	}
	v.Err = strings.Repeat("x", 300)
	if len(Tooltip(v)) > 127 || State(v) != Error {
		t.Fatal("tooltip too long or wrong state")
	}
	if State(View{}) != Offline {
		t.Fatal("unpaired should look offline")
	}
}
