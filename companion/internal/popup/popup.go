// Package popup draws the companion's tray popup: the dark rounded panel
// from docs/mockups/companion.html (.wmenu), with its flyout submenus.
// It is platform-free: it turns a Menu into pixels and hit areas. The
// platform layer puts the pixels in a borderless window and feeds back the
// mouse (platform/popup_windows.go).
//
// Sizes are CSS pixels from the mockup's stylesheet and are multiplied by
// the monitor's scale (DPI / 96).
package popup

import (
	"image"
	"image/color"
)

// Kind of row.
type Kind int

const (
	Item   Kind = iota // .wmi
	Sep                // .wsep
	Header             // the [ ] mark, title and status line
)

// Row is one line of a menu.
type Row struct {
	Kind   Kind
	ID     string // click id; empty = not clickable
	Icon   string // "bedtime-f", "pause", "computer", "open_in_new", "robot", or "" (blank 18 px column)
	Check  *bool  // non-nil: a .wchk column; true shows ✓
	Label  string
	Mono   bool        // coordinator names
	Right  string      // .k text (right-aligned, 12 px)
	RColor color.NRGBA // .k colour; zero = muted
	On     bool        // drawn highlighted (.wmi.on)
	Sub    string      // id of a flyout menu opened by hovering
	Dot    color.NRGBA // .wchk dot (Apps flyout): zero = none

	// Header only.
	Status      string
	StatusColor color.NRGBA // the ● before the status
	Badge       Badge
}

// Badge on the [ ] mark (mockup .tico i).
type Badge int

const (
	NoBadge Badge = iota
	BadgeQuiet
	BadgePaused
	BadgeProblem
	BadgeOffline
)

// Menu is one panel.
type Menu struct {
	ID    string
	Width int // CSS px; .wmenu is 308, flyouts 280
	Rows  []Row
}

// Palette, from the mockup.
var (
	cPanel   = color.NRGBA{38, 37, 50, 245} // rgba(38,37,50,.96)
	cBorder  = color.NRGBA{255, 255, 255, 23}
	cHover   = color.NRGBA{255, 255, 255, 20}
	cText    = color.NRGBA{0xf1, 0xf0, 0xf7, 0xff}
	cMuted   = color.NRGBA{0xae, 0xac, 0xc4, 0xff}
	cIcon    = color.NRGBA{0xc9, 0xc7, 0xdc, 0xff}
	cCheck   = color.NRGBA{0xbc, 0xb1, 0xf1, 0xff}
	cTicoBg  = color.NRGBA{0x1d, 0x1c, 0x28, 0xff}
	cTicoBd  = color.NRGBA{0x36, 0x35, 0x45, 0xff}
	cTicoOff = color.NRGBA{0x76, 0x74, 0x8d, 0xff}

	Green = color.NRGBA{0xa8, 0xda, 0xb5, 0xff}
	Red   = color.NRGBA{0xf2, 0xb8, 0xb5, 0xff}
	Grey  = color.NRGBA{0x76, 0x74, 0x8d, 0xff}
)

// CSS metrics.
const (
	padMenu   = 4  // .wmenu padding
	rowPadX   = 12 // .wmi padding 7px 12px
	rowPadY   = 7
	rowMinH   = 34
	lineH     = 20
	gap       = 12 // .wmi gap
	icoW      = 18
	sepH      = 9 // 1 px + 4 px margin each side
	hdrPadY   = 10
	radius    = 8
	rowRadius = 4
	flyGap    = 6 // gap between the flyout and the menu
	shadowPad = 44
)

// rowHeight in CSS px.
func rowHeight(r Row) int {
	switch r.Kind {
	case Sep:
		return sepH
	case Header:
		return hdrPadY*2 + lineH + 16 // title line + .wsub line (12/16)
	}
	return rowMinH
}

// Height of a menu panel in CSS px, border included.
func (m *Menu) Height() int {
	h := 2*padMenu + 2
	for _, r := range m.Rows {
		h += rowHeight(r)
	}
	return h
}

// Hit is a clickable or hoverable area in window pixels.
type Hit struct {
	Menu string
	Row  int
	Rect image.Rectangle
}
