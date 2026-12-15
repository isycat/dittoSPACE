// Package tray draws the tray icon and menu (spec §6.2).
package tray

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"math"
	"runtime"
)

// Icon states (spec §6.2).
type IconState int

const (
	Connected IconState = iota
	Offline
	Quiet
	Paused
	Error
)

// Theme picks the mark's colour for the surface it sits on.
type Theme int

const (
	DarkSurface  Theme = iota // dark taskbar: light lavender mark
	LightSurface              // light taskbar: deep violet mark
	AppIcon                   // exe icon: mid violet, readable on both
)

// ditto palette (the mockups' M3 tokens).
var (
	cOnDark   = color.NRGBA{0xbc, 0xb1, 0xf1, 0xff}
	cOnLight  = color.NRGBA{0x4f, 0x3f, 0xa0, 0xff}
	cApp      = color.NRGBA{0x7c, 0x6b, 0xd6, 0xff}
	cOutlineD = color.NRGBA{0x93, 0x8f, 0x99, 0xff}
	cOutlineL = color.NRGBA{0x79, 0x76, 0x7f, 0xff}
	cWarn     = color.NRGBA{0xf2, 0xc1, 0x4e, 0xff}
	cError    = color.NRGBA{0xe5, 0x48, 0x4d, 0xff}
)

// PNG draws the `[ ]` mark at size px: two thin brackets, no tile, plus a
// small badge for the state. Shapes are drawn on a 32-unit grid with 4x4
// supersampling so thin strokes stay smooth at 16 px.
func PNG(state IconState, size int, theme Theme) []byte {
	mark, outline := cOnDark, cOutlineD
	switch theme {
	case LightSurface:
		mark, outline = cOnLight, cOutlineL
	case AppIcon:
		mark = cApp
	}
	if state == Offline {
		mark = outline
	}
	// Geometry sits on even units, so at 16 px (2 units per pixel) and
	// 32 px every edge lands on a pixel boundary: a crisp 1 px / 2 px stroke.
	w := 2.0
	type shape func(x, y float64) bool
	box := func(x0, y0, x1, y1 float64) shape {
		return func(x, y float64) bool { return x >= x0 && x < x1 && y >= y0 && y < y1 }
	}
	disc := func(cx, cy, r float64) shape {
		return func(x, y float64) bool { return (x-cx)*(x-cx)+(y-cy)*(y-cy) <= r*r }
	}
	type layer struct {
		in  []shape
		c   color.NRGBA
		cut bool // clears what is under it (gap around a badge)
	}
	const top, bot, lx, rx, arm = 4.0, 28.0, 6.0, 26.0, 6.0
	layers := []layer{{c: mark, in: []shape{
		box(lx, top, lx+w, bot), box(lx, top, lx+arm, top+w), box(lx, bot-w, lx+arm, bot),
		box(rx-w, top, rx, bot), box(rx-arm, top, rx, top+w), box(rx-arm, bot-w, rx, bot),
	}}}
	switch state {
	case Quiet:
		layers = append(layers, layer{cut: true, in: []shape{disc(24, 24, 8.5)}},
			layer{c: cWarn, in: []shape{func(x, y float64) bool {
				return disc(24, 24, 6.5)(x, y) && !disc(27, 21, 5.5)(x, y) // crescent
			}}})
	case Paused:
		layers = append(layers, layer{cut: true, in: []shape{disc(24, 24, 8.5)}},
			layer{c: cWarn, in: []shape{box(20, 18.5, 22.8, 29.5), box(25.2, 18.5, 28, 29.5)}})
	case Error:
		layers = append(layers, layer{cut: true, in: []shape{disc(24, 24, 8.5)}},
			layer{c: cError, in: []shape{disc(24, 24, 6.5)}})
	case Offline:
		layers = append(layers, layer{c: outline, in: []shape{func(x, y float64) bool {
			d := (x - (32 - y)) / math.Sqrt2
			return d > -w/2 && d < w/2 && x > 3 && x < 29
		}}})
	}

	img := image.NewNRGBA(image.Rect(0, 0, size, size))
	const ss = 4
	u := 32 / float64(size*ss)
	for py := 0; py < size; py++ {
		for px := 0; px < size; px++ {
			var r, g, b, a float64
			for sy := 0; sy < ss; sy++ {
				for sx := 0; sx < ss; sx++ {
					x, y := (float64(px*ss+sx)+.5)*u, (float64(py*ss+sy)+.5)*u
					var col color.NRGBA
					for _, l := range layers {
						for _, f := range l.in {
							if f(x, y) {
								if l.cut {
									col = color.NRGBA{}
								} else {
									col = l.c
								}
								break
							}
						}
					}
					fa := float64(col.A) / 255
					r += float64(col.R) * fa
					g += float64(col.G) * fa
					b += float64(col.B) * fa
					a += fa
				}
			}
			if a == 0 {
				continue
			}
			img.SetNRGBA(px, py, color.NRGBA{uint8(r / a), uint8(g / a), uint8(b / a), uint8(a / ss / ss * 255)})
		}
	}
	var buf bytes.Buffer
	_ = png.Encode(&buf, img)
	return buf.Bytes()
}

// ICO wraps PNG images in an .ico container (PNG-in-ICO, supported since
// Windows Vista).
// [V] https://learn.microsoft.com/en-us/previous-versions/ms997538(v=msdn.10)
func ICO(state IconState, theme Theme, sizes ...int) []byte {
	if len(sizes) == 0 {
		sizes = []int{16, 20, 24, 32, 48}
	}
	var imgs [][]byte
	for _, sz := range sizes {
		imgs = append(imgs, PNG(state, sz, theme))
	}
	var b bytes.Buffer
	_ = binary.Write(&b, binary.LittleEndian, [3]uint16{0, 1, uint16(len(sizes))})
	off := 6 + 16*len(sizes)
	for i, sz := range sizes {
		dim := byte(sz) // 256 is written as 0
		_ = binary.Write(&b, binary.LittleEndian, struct {
			W, H, Colors, Reserved byte
			Planes, BPP            uint16
			Size, Offset           uint32
		}{dim, dim, 0, 0, 1, 32, uint32(len(imgs[i])), uint32(off)})
		off += len(imgs[i])
	}
	for _, im := range imgs {
		b.Write(im)
	}
	return b.Bytes()
}

// menuIcon is the small mark shown next to the menu header.
func menuIcon(state IconState) []byte {
	if runtime.GOOS == "windows" {
		return ICO(state, AppIcon, 16, 32)
	}
	return PNG(state, 16, AppIcon)
}
