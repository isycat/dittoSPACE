package popup

import (
	"image"
	"image/color"
	"image/draw"
	"math"

	"golang.org/x/image/font"
	"golang.org/x/image/font/opentype"
	"golang.org/x/image/math/fixed"
	"golang.org/x/image/vector"
)

// Fonts used by the popup. The platform layer loads the system fonts the
// mockup asks for (Segoe UI Variable / Segoe UI, JetBrains Mono / Cascadia
// Code); Fallback gives embedded Go fonts.
type Fonts struct {
	Regular, Semibold, Mono *opentype.Font
	// Emoji draws the 🤖 avatar into dst at r; nil draws a vector robot.
	Emoji func(dst *image.RGBA, r image.Rectangle)
	// Glyph draws any colour emoji (👍 on a toast button) into r and
	// reports whether the font had it; nil draws none but the robot.
	Glyph func(dst *image.RGBA, r image.Rectangle, ch rune) bool
}

// emoji draws ch into r: the colour font if it has it, else the vector
// robot for 🤖. It reports whether anything was drawn.
func (f *Fonts) emoji(img *image.RGBA, r image.Rectangle, ch rune) bool {
	if f.Glyph != nil && f.Glyph(img, r, ch) {
		return true
	}
	if ch == '🤖' {
		if f.Emoji != nil {
			f.Emoji(img, r)
		} else {
			drawRobot(img, r)
		}
		return true
	}
	return false
}

type faces struct {
	body, title, small, mono, chk font.Face
}

func (f *Fonts) faces(scale float64) faces {
	mk := func(ft *opentype.Font, px float64) font.Face {
		fc, err := opentype.NewFace(ft, &opentype.FaceOptions{Size: px * scale, DPI: 72, Hinting: font.HintingNone})
		if err != nil {
			panic(err)
		}
		return fc
	}
	return faces{
		body:  mk(f.Regular, 14),
		title: mk(f.Semibold, 14),
		small: mk(f.Regular, 12),
		mono:  mk(f.Mono, 13),
		chk:   mk(f.Regular, 14),
	}
}

// Scene is what the window shows: the main menu and, maybe, one open
// flyout to its left (as in the mockup).
type Scene struct {
	Main  *Menu
	Fly   *Menu // nil when closed
	FlyAt int   // index of the row in Main that opened it
	// FlyRight opens flyouts on the right of the main panel (when there is
	// no room on its left, e.g. a tray at the left of the screen).
	FlyRight bool
	Hover    struct {
		Menu string
		Row  int
	}
}

// Layout returns the window size in device pixels and where each panel
// sits. The window is fixed to the size with the flyout open, so opening
// it never moves the window; the empty part is fully transparent.
func Layout(main *Menu, flyW, flyH int, scale float64, flyRight bool) (size image.Point, mainR, flyR image.Rectangle) {
	s := func(v int) int { return int(math.Round(float64(v) * scale)) }
	sp := s(shadowPad)
	mw, mh := s(main.Width), s(main.Height())
	fw, fh := s(flyW), s(flyH)
	w := sp + fw + s(flyGap) + mw + sp
	h := sp + max(mh, fh) + sp
	if flyRight {
		mainR = image.Rect(sp, h-sp-mh, sp+mw, h-sp)
		flyR = image.Rect(mainR.Max.X+s(flyGap), sp, mainR.Max.X+s(flyGap)+fw, h-sp)
	} else {
		mainR = image.Rect(w-sp-mw, h-sp-mh, w-sp, h-sp)
		flyR = image.Rect(mainR.Min.X-s(flyGap)-fw, sp, mainR.Min.X-s(flyGap), h-sp)
	}
	return image.Pt(w, h), mainR, flyR
}

// FlyRect places an open flyout beside the row that opened it: its first
// row level with that row, hugging the main panel, and moved up or down
// only as far as it takes to stay inside area (the flyout band).
func FlyRect(main, fly *Menu, at int, mainR, area image.Rectangle, scale float64, right bool) image.Rectangle {
	s := func(v float64) int { return int(math.Round(v * scale)) }
	y := float64(1 + padMenu)
	for i := 0; i < at && i < len(main.Rows); i++ {
		y += float64(rowHeight(main.Rows[i]))
	}
	fw, fh := s(float64(fly.Width)), s(float64(fly.Height()))
	top := mainR.Min.Y + s(y) - s(1+padMenu)
	if top+fh > area.Max.Y {
		top = area.Max.Y - fh
	}
	if top < area.Min.Y {
		top = area.Min.Y
	}
	x := area.Max.X - fw // hug the main panel on its left
	if right {
		x = area.Min.X
	}
	return image.Rect(x, top, x+fw, top+fh)
}

// Render draws the scene into a premultiplied RGBA image of the window size
// and returns the hit areas.
func Render(sc *Scene, flyW, flyH int, scale float64, f *Fonts) (*image.RGBA, []Hit) {
	size, mainR, flyR := Layout(sc.Main, flyW, flyH, scale, sc.FlyRight)
	img := image.NewRGBA(image.Rect(0, 0, size.X, size.Y))
	fc := f.faces(scale)
	var hits []Hit
	panels := []struct {
		m *Menu
		r image.Rectangle
	}{{sc.Main, mainR}}
	if sc.Fly != nil {
		r := FlyRect(sc.Main, sc.Fly, sc.FlyAt, mainR, flyR, scale, sc.FlyRight)
		panels = append([]struct {
			m *Menu
			r image.Rectangle
		}{{sc.Fly, r}}, panels...)
	}
	for _, p := range panels {
		shadow(img, p.r, scale)
	}
	for _, p := range panels {
		hits = append(hits, drawMenu(img, p.m, p.r, sc, scale, &fc, f)...)
	}
	return img, hits
}

func drawMenu(img *image.RGBA, m *Menu, r image.Rectangle, sc *Scene, scale float64, fc *faces, f *Fonts) []Hit {
	s := func(v float64) float64 { return v * scale }
	x0, y0 := float64(r.Min.X), float64(r.Min.Y)
	w, h := float64(r.Dx()), float64(r.Dy())
	// Border, then the panel inside it.
	fillRRect(img, x0, y0, w, h, s(radius), cBorder)
	fillRRect(img, x0+s(1), y0+s(1), w-s(2), h-s(2), s(radius-1), cPanel)

	var hits []Hit
	y := y0 + s(1+padMenu)
	ix := x0 + s(1+padMenu)
	iw := w - s(2+2*padMenu)
	for i, row := range m.Rows {
		rh := s(float64(rowHeight(row)))
		switch row.Kind {
		case Sep:
			fillRect(img, ix, y+s(4), iw, math.Max(1, math.Round(s(1))), cBorder)
		default:
			hov := sc.Hover.Menu == m.ID && sc.Hover.Row == i && row.ID != ""
			open := sc.Fly != nil && m == sc.Main && sc.FlyAt == i
			if row.On || hov || open {
				fillRRect(img, ix, y, iw, rh, s(rowRadius), cHover)
			}
			drawRow(img, row, ix, y, iw, rh, scale, fc, f)
			if row.ID != "" || row.Sub != "" {
				hits = append(hits, Hit{Menu: m.ID, Row: i, Rect: image.Rect(int(ix), int(y), int(ix+iw), int(y+rh))})
			}
		}
		y += rh
	}
	return hits
}

func drawRow(img *image.RGBA, row Row, x, y, w, h, scale float64, fc *faces, f *Fonts) {
	s := func(v float64) float64 { return v * scale }
	cx := x + s(rowPadX)
	if row.Kind == Header {
		drawTico(img, cx, y+(h-s(18))/2, scale, row.Badge)
		tx := cx + s(18+gap)
		top := y + s(hdrPadY)
		textAt(img, fc.title, row.Label, tx, top, s(lineH), cText)
		sx := tx
		if row.StatusColor.A != 0 {
			// "● " in the mockup: a ~9 px dot, then a space.
			fillCircle(img, tx+s(4.6), top+s(lineH)+s(8.3), s(4.4), row.StatusColor)
			sx = tx + s(9.2) + measure(fc.small, " ")
		}
		textAt(img, fc.small, row.Status, sx, top+s(lineH), s(16), cMuted)
		return
	}
	// Left column: check, dot or icon.
	if row.Check != nil || row.Dot.A != 0 {
		if row.Dot.A != 0 {
			centerText(img, fc.chk, "●", cx, y, s(icoW), h, row.Dot)
		} else if *row.Check {
			drawCheck(img, cx, y, s(icoW), h, scale)
		}
		cx += s(icoW + gap)
	} else {
		if row.Icon == "robot" {
			r := image.Rect(int(cx), int(y+(h-s(18))/2), int(cx+s(18)), int(y+(h-s(18))/2+s(18)))
			if f.Emoji != nil {
				f.Emoji(img, r)
			} else {
				drawRobot(img, r)
			}
		} else if p, ok := iconPaths[row.Icon]; ok {
			drawIcon(img, p, cx+s(1), y+(h-s(16))/2, s(16), cIcon)
		}
		cx += s(icoW + gap)
	}
	// Right text first, so the label can be cut before it.
	right := x + w - s(rowPadX)
	if row.Right != "" {
		c := row.RColor
		if c.A == 0 {
			c = cMuted
		}
		tw := measure(fc.small, row.Right)
		textAt(img, fc.small, row.Right, right-tw, y+(h-s(lineH))/2, s(lineH), c)
		right -= tw + s(gap)
	}
	face := fc.body
	if row.Mono {
		face = fc.mono
	}
	label := fit(face, row.Label, right-cx)
	textAt(img, face, label, cx, y+(h-s(lineH))/2, s(lineH), cText)
}

// textAt draws s with its line box (CSS line-height lh) starting at top,
// and returns the x after it.
func textAt(img *image.RGBA, face font.Face, str string, x, top, lh float64, c color.NRGBA) float64 {
	m := face.Metrics()
	asc := float64(m.Ascent) / 64
	desc := float64(m.Descent) / 64
	base := top + (lh-(asc+desc))/2 + asc
	d := font.Drawer{Dst: img, Src: image.NewUniform(c), Face: face,
		Dot: fixed.Point26_6{X: fixed.Int26_6(x * 64), Y: fixed.Int26_6(math.Round(base) * 64)}}
	d.DrawString(str)
	return float64(d.Dot.X) / 64
}

func centerText(img *image.RGBA, face font.Face, str string, x, y, w, h float64, c color.NRGBA) {
	tw := measure(face, str)
	textAt(img, face, str, x+(w-tw)/2, y+(h-20*(h/34))/2, h*20/34, c)
}

func measure(face font.Face, s string) float64 {
	return float64(font.MeasureString(face, s)) / 64
}

func fit(face font.Face, s string, w float64) string {
	if measure(face, s) <= w {
		return s
	}
	r := []rune(s)
	for len(r) > 0 && measure(face, string(r)+"…") > w {
		r = r[:len(r)-1]
	}
	return string(r) + "…"
}

// ---------------------------------------------------------------- shapes

func rasterTo(img *image.RGBA, z *vector.Rasterizer, ox, oy int, c color.NRGBA) {
	b := image.Rect(ox, oy, ox+z.Size().X, oy+z.Size().Y).Intersect(img.Bounds())
	if b.Empty() {
		return
	}
	mask := image.NewAlpha(image.Rect(0, 0, z.Size().X, z.Size().Y))
	z.Draw(mask, mask.Bounds(), image.Opaque, image.Point{})
	draw.DrawMask(img, b, image.NewUniform(c), image.Point{}, mask, b.Min.Sub(image.Pt(ox, oy)), draw.Over)
}

func fillRRect(img *image.RGBA, x, y, w, h, r float64, c color.NRGBA) {
	ox, oy := int(math.Floor(x)), int(math.Floor(y))
	z := vector.NewRasterizer(int(math.Ceil(x+w))-ox+1, int(math.Ceil(y+h))-oy+1)
	fx, fy := float32(x-float64(ox)), float32(y-float64(oy))
	W, H, R := float32(w), float32(h), float32(r)
	const k = 0.5523 // circle by cubics
	z.MoveTo(fx+R, fy)
	z.LineTo(fx+W-R, fy)
	z.CubeTo(fx+W-R+R*k, fy, fx+W, fy+R-R*k, fx+W, fy+R)
	z.LineTo(fx+W, fy+H-R)
	z.CubeTo(fx+W, fy+H-R+R*k, fx+W-R+R*k, fy+H, fx+W-R, fy+H)
	z.LineTo(fx+R, fy+H)
	z.CubeTo(fx+R-R*k, fy+H, fx, fy+H-R+R*k, fx, fy+H-R)
	z.LineTo(fx, fy+R)
	z.CubeTo(fx, fy+R-R*k, fx+R-R*k, fy, fx+R, fy)
	z.ClosePath()
	rasterTo(img, z, ox, oy, c)
}

func fillRect(img *image.RGBA, x, y, w, h float64, c color.NRGBA) {
	r := image.Rect(int(math.Round(x)), int(math.Round(y)), int(math.Round(x+w)), int(math.Round(y+h)))
	draw.Draw(img, r, image.NewUniform(c), image.Point{}, draw.Over)
}

func fillCircle(img *image.RGBA, cx, cy, r float64, c color.NRGBA) {
	fillRRect(img, cx-r, cy-r, 2*r, 2*r, r, c)
}

// drawIcon fills a Material Symbols path (viewBox 0 -960 960 960) into a
// size x size box at x, y.
func drawIcon(img *image.RGBA, path string, x, y, size float64, c color.NRGBA) {
	ox, oy := int(math.Floor(x)), int(math.Floor(y))
	n := int(math.Ceil(size)) + 2
	z := vector.NewRasterizer(n, n)
	k := float32(size / 960)
	_ = fillPath(z, path, k, k, float32(x-float64(ox)), float32(y-float64(oy))+960*k)
	rasterTo(img, z, ox, oy, c)
}

// stroke draws round-capped, round-joined polylines (the [ ] mark).
func stroke(img *image.RGBA, pts [][2]float64, w float64, c color.NRGBA) {
	minX, minY := math.Inf(1), math.Inf(1)
	maxX, maxY := math.Inf(-1), math.Inf(-1)
	for _, p := range pts {
		minX, minY = math.Min(minX, p[0]), math.Min(minY, p[1])
		maxX, maxY = math.Max(maxX, p[0]), math.Max(maxY, p[1])
	}
	ox, oy := int(math.Floor(minX-w)), int(math.Floor(minY-w))
	z := vector.NewRasterizer(int(math.Ceil(maxX+w))-ox+1, int(math.Ceil(maxY+w))-oy+1)
	X := func(v float64) float32 { return float32(v - float64(ox)) }
	Y := func(v float64) float32 { return float32(v - float64(oy)) }
	h := w / 2
	circle := func(cx, cy float64) {
		const k = 0.5523
		r := float32(h)
		x, y := X(cx), Y(cy)
		z.MoveTo(x+r, y)
		z.CubeTo(x+r, y+r*k, x+r*k, y+r, x, y+r)
		z.CubeTo(x-r*k, y+r, x-r, y+r*k, x-r, y)
		z.CubeTo(x-r, y-r*k, x-r*k, y-r, x, y-r)
		z.CubeTo(x+r*k, y-r, x+r, y-r*k, x+r, y)
		z.ClosePath()
	}
	for i, p := range pts {
		circle(p[0], p[1])
		if i == 0 {
			continue
		}
		q := pts[i-1]
		dx, dy := p[0]-q[0], p[1]-q[1]
		l := math.Hypot(dx, dy)
		if l == 0 {
			continue
		}
		nx, ny := -dy/l*h, dx/l*h
		z.MoveTo(X(q[0]+nx), Y(q[1]+ny))
		z.LineTo(X(p[0]+nx), Y(p[1]+ny))
		z.LineTo(X(p[0]-nx), Y(p[1]-ny))
		z.LineTo(X(q[0]-nx), Y(q[1]-ny))
		z.ClosePath()
	}
	rasterTo(img, z, ox, oy, c)
}

// drawTico is the mockup's .tico: an 18 px rounded square with the [ ]
// mark stroked in lavender, and an 11 px state badge at the corner.
func drawTico(img *image.RGBA, x, y, scale float64, b Badge) {
	s := func(v float64) float64 { return v * scale }
	fillRRect(img, x, y, s(18), s(18), s(5), cTicoBd)
	fillRRect(img, x+s(1), y+s(1), s(16), s(16), s(4), cTicoBg)
	mark := cCheck
	if b == BadgeOffline {
		mark = cTicoOff
	}
	// The web app's wide [ ] (viewBox 24: x 2.3..5.8 and 18.2..21.7,
	// y 4.5..19.5), fitted into the tile's 16 px inner box.
	p := func(px, py float64) [2]float64 {
		return [2]float64{x + s(1) + s(1.5+px*13/24), y + s(1) + s(1.5+py*13/24)}
	}
	stroke(img, [][2]float64{p(5.8, 4.5), p(2.3, 4.5), p(2.3, 19.5), p(5.8, 19.5)}, s(1.5), mark)
	stroke(img, [][2]float64{p(18.2, 4.5), p(21.7, 4.5), p(21.7, 19.5), p(18.2, 19.5)}, s(1.5), mark)
	if b == NoBadge {
		return
	}
	// .tico i: 11 px circle, right/bottom -5 px, 1.5 px border #1c1b26.
	cx, cy := x+s(18+5-5.5), y+s(18+5-5.5)
	var bg, fg color.NRGBA
	switch b {
	case BadgeQuiet:
		bg, fg = color.NRGBA{0x1e, 0x46, 0x52, 0xff}, color.NRGBA{0xc7, 0xec, 0xf9, 0xff}
	case BadgePaused:
		bg, fg = color.NRGBA{0x4a, 0x3b, 0x12, 0xff}, color.NRGBA{0xf2, 0xc1, 0x4e, 0xff}
	case BadgeProblem:
		bg = Red
	case BadgeOffline:
		bg, fg = color.NRGBA{0x3a, 0x39, 0x48, 0xff}, color.NRGBA{0xdd, 0xdd, 0xdd, 0xff}
	}
	fillCircle(img, cx, cy, s(5.5), color.NRGBA{0x1c, 0x1b, 0x26, 0xff})
	fillCircle(img, cx, cy, s(4), bg)
	switch b {
	case BadgeQuiet: // crescent: a disc with a bite of the badge colour
		fillCircle(img, cx-s(0.2), cy+s(0.1), s(2.4), fg)
		fillCircle(img, cx+s(1.0), cy-s(0.8), s(2.0), bg)
	case BadgePaused:
		fillRect(img, cx-s(1.6), cy-s(2), s(1.1), s(4), fg)
		fillRect(img, cx+s(0.5), cy-s(2), s(1.1), s(4), fg)
	case BadgeOffline:
		stroke(img, [][2]float64{{cx - s(1.5), cy - s(1.5)}, {cx + s(1.5), cy + s(1.5)}}, s(1), fg)
		stroke(img, [][2]float64{{cx + s(1.5), cy - s(1.5)}, {cx - s(1.5), cy + s(1.5)}}, s(1), fg)
	}
}

func drawCheck(img *image.RGBA, x, y, w, h, scale float64) {
	s := func(v float64) float64 { return v * scale }
	cx, cy := x+w/2, y+h/2
	stroke(img, [][2]float64{{cx - s(4), cy + s(0.2)}, {cx - s(1.3), cy + s(2.9)}, {cx + s(4), cy - s(3)}}, s(1.3), cCheck)
}

// drawRobot is a stand-in for the 🤖 emoji when no colour emoji font loads.
func drawRobot(img *image.RGBA, r image.Rectangle) {
	x, y, w := float64(r.Min.X), float64(r.Min.Y), float64(r.Dx())
	k := w / 18
	fillCircle(img, x+9*k, y+2*k, 1.4*k, color.NRGBA{0xf2, 0x5c, 0x8a, 0xff})
	fillRect(img, x+8.5*k, y+2*k, 1*k, 2.5*k, color.NRGBA{0x9a, 0x9a, 0xb0, 0xff})
	fillRRect(img, x+2*k, y+4*k, 14*k, 12*k, 3*k, color.NRGBA{0xc4, 0xc4, 0xd4, 0xff})
	fillRRect(img, x+3.5*k, y+6*k, 11*k, 6*k, 2*k, color.NRGBA{0x4b, 0x3f, 0x8c, 0xff})
	fillCircle(img, x+6.5*k, y+9*k, 1.4*k, color.NRGBA{0x8f, 0xe8, 0xff, 0xff})
	fillCircle(img, x+11.5*k, y+9*k, 1.4*k, color.NRGBA{0x8f, 0xe8, 0xff, 0xff})
	fillRect(img, x+6*k, y+13.3*k, 6*k, 1.2*k, color.NRGBA{0x6b, 0x6b, 0x80, 0xff})
}

// shadow is box-shadow: 0 12px 40px rgba(0,0,0,.55): the panel's shape,
// moved down 12 px and blurred (CSS blur radius 40 = Gaussian sigma 20,
// approximated by three box blurs on a quarter-size mask).
func shadow(img *image.RGBA, r image.Rectangle, scale float64) {
	const q = 4
	b := img.Bounds()
	w, h := b.Dx()/q+1, b.Dy()/q+1
	m := make([]float64, w*h)
	off := 12 * scale
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			px, py := float64(x*q), float64(y*q)-off
			if px >= float64(r.Min.X) && px < float64(r.Max.X) && py >= float64(r.Min.Y) && py < float64(r.Max.Y) {
				m[y*w+x] = 0.55
			}
		}
	}
	rad := int(math.Round(20 * scale / q * 1.0))
	for i := 0; i < 3; i++ {
		boxBlur(m, w, h, rad)
	}
	for y := b.Min.Y; y < b.Max.Y; y++ {
		for x := b.Min.X; x < b.Max.X; x++ {
			a := m[(y/q)*w+x/q]
			if a <= 0.002 {
				continue
			}
			i := img.PixOffset(x, y)
			// shadow under whatever is there (only other shadows so far)
			da := float64(img.Pix[i+3]) / 255
			na := a + da*(1-a)
			img.Pix[i+0] = uint8(float64(img.Pix[i+0]) * (1 - a))
			img.Pix[i+1] = uint8(float64(img.Pix[i+1]) * (1 - a))
			img.Pix[i+2] = uint8(float64(img.Pix[i+2]) * (1 - a))
			img.Pix[i+3] = uint8(math.Round(na * 255))
		}
	}
}

func boxBlur(m []float64, w, h, r int) {
	if r < 1 {
		return
	}
	tmp := make([]float64, len(m))
	n := float64(2*r + 1)
	for y := 0; y < h; y++ {
		var acc float64
		for x := -r; x <= r; x++ {
			acc += m[y*w+clamp(x, w)]
		}
		for x := 0; x < w; x++ {
			tmp[y*w+x] = acc / n
			acc += m[y*w+clamp(x+r+1, w)] - m[y*w+clamp(x-r, w)]
		}
	}
	for x := 0; x < w; x++ {
		var acc float64
		for y := -r; y <= r; y++ {
			acc += tmp[clamp(y, h)*w+x]
		}
		for y := 0; y < h; y++ {
			m[y*w+x] = acc / n
			acc += tmp[clamp(y+r+1, h)*w+x] - tmp[clamp(y-r, h)*w+x]
		}
	}
}

func clamp(v, n int) int {
	if v < 0 {
		return 0
	}
	if v >= n {
		return n - 1
	}
	return v
}
