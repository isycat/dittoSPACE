package popup

import (
	"encoding/binary"
	"errors"
	"image"
	"image/color"
	"math"
	"os"

	"golang.org/x/image/font/sfnt"
	"golang.org/x/image/math/fixed"
	"golang.org/x/image/vector"
)

// ColorFont draws COLR v0 colour glyphs (layered outlines, one palette
// colour each), as in Segoe UI Emoji, so the 🤖 matches what the mockup
// shows on Windows.
type ColorFont struct {
	f      *sfnt.Font
	base   map[uint16][2]uint16 // glyph -> first layer, layer count
	layers [][2]uint16          // glyph, palette index
	pal    []color.NRGBA
}

// LoadColorFont reads a TrueType file with COLR and CPAL tables.
func LoadColorFont(path string) (*ColorFont, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	f, err := sfnt.Parse(b)
	if err != nil {
		return nil, err
	}
	tables, err := tableDir(b)
	if err != nil {
		return nil, err
	}
	colr, cpal := tables["COLR"], tables["CPAL"]
	if len(colr) < 14 || len(cpal) < 12 {
		return nil, errors.New("popup: no COLR/CPAL tables")
	}
	be := binary.BigEndian
	c := &ColorFont{f: f, base: map[uint16][2]uint16{}}
	nBase := int(be.Uint16(colr[2:]))
	baseOff := int(be.Uint32(colr[4:]))
	layOff := int(be.Uint32(colr[8:]))
	nLay := int(be.Uint16(colr[12:]))
	if baseOff+6*nBase > len(colr) || layOff+4*nLay > len(colr) {
		return nil, errors.New("popup: bad COLR table")
	}
	for i := 0; i < nBase; i++ {
		o := baseOff + 6*i
		c.base[be.Uint16(colr[o:])] = [2]uint16{be.Uint16(colr[o+2:]), be.Uint16(colr[o+4:])}
	}
	for i := 0; i < nLay; i++ {
		o := layOff + 4*i
		c.layers = append(c.layers, [2]uint16{be.Uint16(colr[o:]), be.Uint16(colr[o+2:])})
	}
	nEntries := int(be.Uint16(cpal[2:]))
	recOff := int(be.Uint32(cpal[8:]))
	first := int(be.Uint16(cpal[12:])) // palette 0's first record
	for i := 0; i < nEntries; i++ {
		o := recOff + 4*(first+i)
		if o+4 > len(cpal) {
			break
		}
		c.pal = append(c.pal, color.NRGBA{cpal[o+2], cpal[o+1], cpal[o], cpal[o+3]}) // BGRA
	}
	return c, nil
}

func tableDir(b []byte) (map[string][]byte, error) {
	if len(b) < 12 {
		return nil, errors.New("popup: short font")
	}
	be := binary.BigEndian
	n := int(be.Uint16(b[4:]))
	t := map[string][]byte{}
	for i := 0; i < n; i++ {
		o := 12 + 16*i
		if o+16 > len(b) {
			return nil, errors.New("popup: bad table directory")
		}
		off, l := int(be.Uint32(b[o+8:])), int(be.Uint32(b[o+12:]))
		if off+l > len(b) {
			continue
		}
		t[string(b[o:o+4])] = b[off : off+l]
	}
	return t, nil
}

// Draw paints rune r into rect (fitted and centred).
func (c *ColorFont) Draw(dst *image.RGBA, rect image.Rectangle, r rune) bool {
	var buf sfnt.Buffer
	gid, err := c.f.GlyphIndex(&buf, r)
	if err != nil || gid == 0 {
		return false
	}
	bl, ok := c.base[uint16(gid)]
	if !ok {
		return false
	}
	ppem := fixed.I(rect.Dy())
	type layer struct {
		segs sfnt.Segments
		col  color.NRGBA
	}
	var ls []layer
	minX, minY, maxX, maxY := math.Inf(1), math.Inf(1), math.Inf(-1), math.Inf(-1)
	for i := int(bl[0]); i < int(bl[0])+int(bl[1]) && i < len(c.layers); i++ {
		l := c.layers[i]
		segs, err := c.f.LoadGlyph(&buf, sfnt.GlyphIndex(l[0]), ppem, nil)
		if err != nil {
			continue
		}
		col := color.NRGBA{0, 0, 0, 255}
		if int(l[1]) < len(c.pal) {
			col = c.pal[l[1]]
		}
		cp := make(sfnt.Segments, len(segs))
		copy(cp, segs)
		ls = append(ls, layer{cp, col})
		for _, s := range cp {
			for _, p := range s.Args[:argN(s.Op)] {
				x, y := float64(p.X)/64, float64(p.Y)/64
				minX, minY = math.Min(minX, x), math.Min(minY, y)
				maxX, maxY = math.Max(maxX, x), math.Max(maxY, y)
			}
		}
	}
	if len(ls) == 0 {
		return false
	}
	w, h := maxX-minX, maxY-minY
	k := math.Min(float64(rect.Dx())/w, float64(rect.Dy())/h)
	ox := float64(rect.Min.X) + (float64(rect.Dx())-w*k)/2 - minX*k
	oy := float64(rect.Min.Y) + (float64(rect.Dy())-h*k)/2 - minY*k
	for _, l := range ls {
		z := vector.NewRasterizer(rect.Dx()+2, rect.Dy()+2)
		X := func(p fixed.Point26_6) (float32, float32) {
			return float32(float64(p.X)/64*k + ox - float64(rect.Min.X)), float32(float64(p.Y)/64*k + oy - float64(rect.Min.Y))
		}
		started := false
		for _, s := range l.segs {
			switch s.Op {
			case sfnt.SegmentOpMoveTo:
				if started {
					z.ClosePath()
				}
				started = true
				z.MoveTo(X(s.Args[0]))
			case sfnt.SegmentOpLineTo:
				z.LineTo(X(s.Args[0]))
			case sfnt.SegmentOpQuadTo:
				x1, y1 := X(s.Args[0])
				x2, y2 := X(s.Args[1])
				z.QuadTo(x1, y1, x2, y2)
			case sfnt.SegmentOpCubeTo:
				x1, y1 := X(s.Args[0])
				x2, y2 := X(s.Args[1])
				x3, y3 := X(s.Args[2])
				z.CubeTo(x1, y1, x2, y2, x3, y3)
			}
		}
		z.ClosePath()
		rasterTo(dst, z, rect.Min.X, rect.Min.Y, l.col)
	}
	return true
}

func argN(op sfnt.SegmentOp) int {
	switch op {
	case sfnt.SegmentOpQuadTo:
		return 2
	case sfnt.SegmentOpCubeTo:
		return 3
	}
	return 1
}
