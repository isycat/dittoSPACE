package popup

import (
	"fmt"
	"strconv"

	"golang.org/x/image/vector"
)

// fillPath adds an SVG path (M L H V C S Q T Z, absolute and relative; no
// arcs) to z, mapping path units by x*sx+ox, y*sy+oy.
func fillPath(z *vector.Rasterizer, d string, sx, sy, ox, oy float32) error {
	p := &pathParser{s: d}
	var cx, cy, sx0, sy0, lcx, lcy float32 // current, subpath start, last control
	var last byte
	mp := func(x, y float32) (float32, float32) { return x*sx + ox, y*sy + oy }
	open := false
	for {
		c, ok := p.cmd(last)
		if !ok {
			break
		}
		rel := c >= 'a'
		up := c
		if rel {
			up = c - 32
		}
		base := func() (float32, float32) {
			if rel {
				return cx, cy
			}
			return 0, 0
		}
		switch up {
		case 'M':
			bx, by := base()
			x, y, err := p.pair()
			if err != nil {
				return err
			}
			if open {
				z.ClosePath()
			}
			cx, cy = bx+x, by+y
			sx0, sy0 = cx, cy
			z.MoveTo(mp(cx, cy))
			open = true
			lcx, lcy = cx, cy
			// further pairs are implicit L
			last = 'L'
			if rel {
				last = 'l'
			}
			continue
		case 'L':
			bx, by := base()
			x, y, err := p.pair()
			if err != nil {
				return err
			}
			cx, cy = bx+x, by+y
			z.LineTo(mp(cx, cy))
			lcx, lcy = cx, cy
		case 'H':
			bx, _ := base()
			x, err := p.num()
			if err != nil {
				return err
			}
			cx = bx + x
			z.LineTo(mp(cx, cy))
			lcx, lcy = cx, cy
		case 'V':
			_, by := base()
			y, err := p.num()
			if err != nil {
				return err
			}
			cy = by + y
			z.LineTo(mp(cx, cy))
			lcx, lcy = cx, cy
		case 'C', 'S':
			bx, by := base()
			var x1, y1 float32
			if up == 'C' {
				a, b, err := p.pair()
				if err != nil {
					return err
				}
				x1, y1 = bx+a, by+b
			} else {
				x1, y1 = cx, cy
				if l := last &^ 0x20; l == 'C' || l == 'S' {
					x1, y1 = 2*cx-lcx, 2*cy-lcy
				}
			}
			a, b, err := p.pair()
			if err != nil {
				return err
			}
			x2, y2 := bx+a, by+b
			e, f, err := p.pair()
			if err != nil {
				return err
			}
			x, y := bx+e, by+f
			X1, Y1 := mp(x1, y1)
			X2, Y2 := mp(x2, y2)
			X, Y := mp(x, y)
			z.CubeTo(X1, Y1, X2, Y2, X, Y)
			lcx, lcy, cx, cy = x2, y2, x, y
		case 'Q', 'T':
			bx, by := base()
			var x1, y1 float32
			if up == 'Q' {
				a, b, err := p.pair()
				if err != nil {
					return err
				}
				x1, y1 = bx+a, by+b
			} else {
				x1, y1 = cx, cy
				if l := last &^ 0x20; l == 'Q' || l == 'T' {
					x1, y1 = 2*cx-lcx, 2*cy-lcy
				}
			}
			e, f, err := p.pair()
			if err != nil {
				return err
			}
			x, y := bx+e, by+f
			X1, Y1 := mp(x1, y1)
			X, Y := mp(x, y)
			z.QuadTo(X1, Y1, X, Y)
			lcx, lcy, cx, cy = x1, y1, x, y
		case 'Z':
			z.ClosePath()
			open = false
			cx, cy = sx0, sy0
			lcx, lcy = cx, cy
		default:
			return fmt.Errorf("svg path: unsupported command %q", c)
		}
		last = c
	}
	if open {
		z.ClosePath()
	}
	return nil
}

type pathParser struct {
	s string
	i int
}

func (p *pathParser) skip() {
	for p.i < len(p.s) && (p.s[p.i] == ' ' || p.s[p.i] == ',' || p.s[p.i] == '\n' || p.s[p.i] == '\t') {
		p.i++
	}
}

// cmd returns the next command letter, or repeats last when a number follows.
func (p *pathParser) cmd(last byte) (byte, bool) {
	p.skip()
	if p.i >= len(p.s) {
		return 0, false
	}
	c := p.s[p.i]
	if c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' {
		p.i++
		return c, true
	}
	if last == 0 || last == 'Z' || last == 'z' {
		return 0, false
	}
	return last, true
}

func (p *pathParser) num() (float32, error) {
	p.skip()
	st := p.i
	if p.i < len(p.s) && (p.s[p.i] == '-' || p.s[p.i] == '+') {
		p.i++
	}
	dot := false
	for p.i < len(p.s) {
		c := p.s[p.i]
		if c >= '0' && c <= '9' {
			p.i++
		} else if c == '.' && !dot {
			dot = true
			p.i++
		} else if (c == 'e' || c == 'E') && p.i+1 < len(p.s) {
			p.i++
			if p.s[p.i] == '-' || p.s[p.i] == '+' {
				p.i++
			}
		} else {
			break
		}
	}
	if st == p.i {
		return 0, fmt.Errorf("svg path: number expected at %d", st)
	}
	f, err := strconv.ParseFloat(p.s[st:p.i], 32)
	return float32(f), err
}

func (p *pathParser) pair() (float32, float32, error) {
	x, err := p.num()
	if err != nil {
		return 0, 0, err
	}
	y, err := p.num()
	return x, y, err
}
