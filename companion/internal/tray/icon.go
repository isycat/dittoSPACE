// Package tray draws the tray icon and menu (spec §6.2).
package tray

import (
	"bytes"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"math"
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

// ditto palette, dark theme (from the mockups' M3 tokens).
var (
	cPrimary = color.NRGBA{0xbc, 0xb1, 0xf1, 0xff}
	cOutline = color.NRGBA{0x79, 0x76, 0x7f, 0xff}
	cWarn    = color.NRGBA{0xf2, 0xc1, 0x4e, 0xff}
	cError   = color.NRGBA{0xe5, 0x48, 0x4d, 0xff}
	cBadgeBg = color.NRGBA{0x1c, 0x1b, 0x22, 0xff}
)

// PNG draws the `[ ]` mark (the dittoSPACE logo) at size px with a badge.
func PNG(state IconState, size int) []byte {
	img := image.NewNRGBA(image.Rect(0, 0, size, size))
	s := float64(size) / 32
	main := cPrimary
	if state == Offline {
		main = cOutline
	}
	rect := func(x0, y0, x1, y1 float64, c color.NRGBA) {
		for y := int(y0 * s); y < int(math.Ceil(y1*s)); y++ {
			for x := int(x0 * s); x < int(math.Ceil(x1*s)); x++ {
				img.SetNRGBA(x, y, c)
			}
		}
	}
	// Left bracket
	rect(4, 4, 8, 28, main)
	rect(4, 4, 12, 8, main)
	rect(4, 24, 12, 28, main)
	// Right bracket
	rect(24, 4, 28, 28, main)
	rect(20, 4, 28, 8, main)
	rect(20, 24, 28, 28, main)

	disc := func(cx, cy, r float64, c color.NRGBA) {
		for y := 0; y < size; y++ {
			for x := 0; x < size; x++ {
				dx, dy := (float64(x)+.5)/s-cx, (float64(y)+.5)/s-cy
				if dx*dx+dy*dy <= r*r {
					img.SetNRGBA(x, y, c)
				}
			}
		}
	}
	switch state {
	case Offline:
		// Slash across the mark.
		for i := 0; i < size; i++ {
			for w := -int(1.5 * s); w <= int(1.5*s); w++ {
				x, y := i, size-1-i+w
				if y >= 0 && y < size {
					img.SetNRGBA(x, y, cOutline)
				}
			}
		}
	case Quiet:
		disc(23, 23, 9, cBadgeBg)
		disc(23, 23, 7, cWarn)
		disc(26, 20, 6, cBadgeBg) // crescent moon
	case Paused:
		disc(23, 23, 9, cBadgeBg)
		rect(19, 17, 22, 29, cWarn)
		rect(24, 17, 27, 29, cWarn)
	case Error:
		disc(24, 24, 8, cBadgeBg)
		disc(24, 24, 6, cError)
	}
	var buf bytes.Buffer
	_ = png.Encode(&buf, img)
	return buf.Bytes()
}

// ICO wraps PNG images in an .ico container (PNG-in-ICO, supported since
// Windows Vista).
// [V] https://learn.microsoft.com/en-us/previous-versions/ms997538(v=msdn.10)
func ICO(state IconState) []byte {
	sizes := []int{16, 32, 48}
	var imgs [][]byte
	for _, sz := range sizes {
		imgs = append(imgs, PNG(state, sz))
	}
	var b bytes.Buffer
	_ = binary.Write(&b, binary.LittleEndian, [3]uint16{0, 1, uint16(len(sizes))})
	off := 6 + 16*len(sizes)
	for i, sz := range sizes {
		dim := byte(sz)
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
