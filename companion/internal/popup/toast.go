package popup

import (
	"image"
	"image/color"
	"math"
	"strings"
	"time"

	"golang.org/x/image/font"
	"golang.org/x/image/font/opentype"
)

// Toast is one notification card: the mockup's .toast (docs/mockups/
// companion.html, "Notifications"). The platform layer shows it in a
// borderless window above the tray, like the menu popup.
type Toast struct {
	Badge   Badge  // state badge on the [ ] mark in the app line
	Age     string // right of the app line, e.g. "now"
	Avatar  rune   // emoji before the title (🤖 for a coordinator); 0 = none
	Title   string
	Body    string // wrapped to the card width
	Buttons []Button

	// Linger is how long the card stays up when the mouse isn't on it;
	// 0 = 10 s.
	Linger time.Duration
	// DropIfHeld drops the card instead of holding it while the PC can't
	// show cards (a full-screen game, a presentation): a "Quiet mode on"
	// card means nothing once the game is over.
	DropIfHeld bool
}

// Button is one of the card's full-width action buttons.
type Button struct {
	ID    string
	Emoji rune // drawn before the label (👍); 0 = none
	Label string
}

// CloseID is the hit ID of the notification card's × dismiss button.
const CloseID = "_close"

// Toast metrics in CSS px.
const (
	toastW      = 364
	toastPadX   = 16
	toastPadY   = 14
	appLineH    = 18
	appGap      = 10 // .tapp margin-bottom
	titleH      = 20
	bodyLH      = 20
	actsTop     = 12
	btnH        = 32 // 6 px padding + 20 px line
	btnGap      = 8
	toastRadius = 8
	avatarSize  = 18
)

var (
	cToast    = color.NRGBA{36, 35, 48, 248} // rgba(36,35,48,.97)
	cToastBd  = color.NRGBA{255, 255, 255, 23}
	cAppText  = color.NRGBA{0xbd, 0xbb, 0xd0, 0xff}
	cBody     = color.NRGBA{0xcf, 0xcd, 0xe0, 0xff}
	cBtn      = color.NRGBA{255, 255, 255, 20}
	cBtnHover = color.NRGBA{255, 255, 255, 36}
)

func toastFaces(f *Fonts, scale float64) (title, body, small, btn font.Face) {
	mk := func(ft *opentype.Font, px float64) font.Face {
		fc, err := opentype.NewFace(ft, &opentype.FaceOptions{Size: px * scale, DPI: 72, Hinting: font.HintingNone})
		if err != nil {
			panic(err)
		}
		return fc
	}
	return mk(f.Semibold, 14), mk(f.Regular, 13), mk(f.Regular, 12), mk(f.Regular, 13)
}

// wrap breaks s into lines no wider than w; a word wider than w is cut.
func wrap(face font.Face, s string, w float64) []string {
	var lines []string
	for _, para := range strings.Split(s, "\n") {
		line := ""
		for _, word := range strings.Fields(para) {
			try := word
			if line != "" {
				try = line + " " + word
			}
			if richMeasure(face, try) <= w || line == "" {
				line = try
				continue
			}
			lines = append(lines, line)
			line = word
		}
		lines = append(lines, fitRich(face, line, w))
	}
	return lines
}

// MaxBodyLines keeps a long announcement from making a giant card.
const MaxBodyLines = 4

func (t *Toast) bodyLines(f *Fonts, scale float64) []string {
	if strings.TrimSpace(t.Body) == "" {
		return nil
	}
	_, body, _, _ := toastFaces(f, scale)
	lines := wrap(body, t.Body, (toastW-2*toastPadX-2)*scale)
	if len(lines) > MaxBodyLines {
		lines = lines[:MaxBodyLines]
		lines[MaxBodyLines-1] = fitRich(body, lines[MaxBodyLines-1]+" …", (toastW-2*toastPadX-2)*scale)
	}
	return lines
}

// ToastSize is the card's size in device pixels (no shadow).
func ToastSize(t *Toast, f *Fonts, scale float64) image.Point {
	h := 2 + 2*toastPadY + appLineH + appGap + titleH + bodyLH*len(t.bodyLines(f, scale))
	if len(t.Buttons) > 0 {
		h += actsTop + btnH
	}
	return image.Pt(int(math.Round(toastW*scale)), int(math.Round(float64(h)*scale)))
}

// RenderToast draws the card with its shadow. The card sits at
// shadowPad (scaled) from the top-left; hits are the buttons, with
// Row = button index and Menu = button ID, plus Row -1 for the card.
func RenderToast(t *Toast, hover string, scale float64, f *Fonts) (*image.RGBA, []Hit) {
	s := func(v float64) float64 { return v * scale }
	cs := ToastSize(t, f, scale)
	sp := int(math.Round(shadowPad * scale))
	img := image.NewRGBA(image.Rect(0, 0, cs.X+2*sp, cs.Y+2*sp))
	card := image.Rect(sp, sp, sp+cs.X, sp+cs.Y)
	shadow(img, card, scale)
	x0, y0 := float64(card.Min.X), float64(card.Min.Y)
	w, h := float64(cs.X), float64(cs.Y)
	fillRRect(img, x0, y0, w, h, s(toastRadius), cToastBd)
	fillRRect(img, x0+s(1), y0+s(1), w-s(2), h-s(2), s(toastRadius-1), cToast)

	title, body, small, btn := toastFaces(f, scale)
	hits := []Hit{{Menu: "", Row: -1, Rect: card}}
	x := x0 + s(1+toastPadX)
	iw := w - s(2+2*toastPadX)
	y := y0 + s(1+toastPadY)

	// App line: [ ] mark with badge, "dittoSPACE", age and × close button on the right.
	drawTico(img, x, y, scale, t.Badge)
	textAt(img, small, "dittoSPACE", x+s(18+8), y, s(appLineH), cAppText)
	closeBox := image.Rect(int(x+iw-s(22)), int(y-s(2)), int(x+iw+s(2)), int(y+s(appLineH+2)))
	if hover == CloseID {
		fillRRect(img, float64(closeBox.Min.X), float64(closeBox.Min.Y), float64(closeBox.Dx()), float64(closeBox.Dy()), s(4), cBtnHover)
	}
	ccx := float64(closeBox.Min.X+closeBox.Max.X) / 2
	ccy := float64(closeBox.Min.Y+closeBox.Max.Y) / 2
	xc := cAppText
	if hover == CloseID {
		xc = cText
	}
	stroke(img, [][2]float64{{ccx - s(4), ccy - s(4)}, {ccx + s(4), ccy + s(4)}}, s(1.4), xc)
	stroke(img, [][2]float64{{ccx + s(4), ccy - s(4)}, {ccx - s(4), ccy + s(4)}}, s(1.4), xc)
	hits = append(hits, Hit{Menu: CloseID, Row: 1000, Rect: closeBox})
	if t.Age != "" {
		aw := measure(small, t.Age)
		textAt(img, small, t.Age, x+iw-s(28)-aw, y, s(appLineH), cAppText)
	}
	y += s(appLineH + appGap)

	// Title, with the avatar emoji before it.
	tx := x
	if t.Avatar != 0 {
		r := image.Rect(int(tx), int(y+s(1)), int(tx+s(avatarSize)), int(y+s(1)+s(avatarSize)))
		if f.emoji(img, r, t.Avatar) {
			tx += s(avatarSize + 6)
		}
	}
	richText(img, title, f, fitRich(title, t.Title, x+iw-tx), tx, y, s(titleH), cText)
	y += s(titleH)
	for _, l := range t.bodyLines(f, scale) {
		richText(img, body, f, l, x, y, s(bodyLH), cBody)
		y += s(bodyLH)
	}
	if len(t.Buttons) == 0 {
		return img, hits
	}
	y += s(actsTop)
	n := float64(len(t.Buttons))
	bw := (iw - s(btnGap)*(n-1)) / n
	for i, b := range t.Buttons {
		bx := x + float64(i)*(bw+s(btnGap))
		c := cBtn
		if hover == b.ID {
			c = cBtnHover
		}
		fillRRect(img, bx, y, bw, s(btnH), s(4), c)
		lw := measure(btn, b.Label)
		ew := 0.0
		if b.Emoji != 0 {
			ew = s(16 + 6)
		}
		lx := bx + (bw-lw-ew)/2
		if b.Emoji != 0 {
			r := image.Rect(int(lx), int(y+(s(btnH)-s(16))/2), int(lx+s(16)), int(y+(s(btnH)-s(16))/2+s(16)))
			if !f.emoji(img, r, b.Emoji) {
				ew = 0
				lx = bx + (bw-lw)/2
			}
		}
		textAt(img, btn, b.Label, lx+ew, y+(s(btnH)-s(20))/2, s(20), cText)
		hits = append(hits, Hit{Menu: b.ID, Row: i, Rect: image.Rect(int(bx), int(y), int(bx+bw), int(y+s(btnH)))})
	}
	return img, hits
}

// isEmoji reports runes drawn from the colour emoji font instead of the
// text font.
func isEmoji(r rune) bool {
	return r >= 0x1F000 || (r >= 0x2600 && r <= 0x27BF)
}

// richMeasure is measure with colour emoji counted as em-wide boxes.
func richMeasure(face font.Face, s string) float64 {
	w := 0.0
	run := []rune{}
	em := float64(face.Metrics().Height) / 64
	for _, r := range s {
		if r == 0xFE0F {
			continue
		}
		if isEmoji(r) {
			w += measure(face, string(run)) + em*1.1
			run = run[:0]
			continue
		}
		run = append(run, r)
	}
	return w + measure(face, string(run))
}

// richText draws s like textAt, with colour emoji drawn by f.
func richText(img *image.RGBA, face font.Face, f *Fonts, s string, x, top, lh float64, c color.NRGBA) float64 {
	em := float64(face.Metrics().Height) / 64
	run := []rune{}
	flush := func() {
		if len(run) > 0 {
			x = textAt(img, face, string(run), x, top, lh, c)
			run = run[:0]
		}
	}
	for _, r := range s {
		if r == 0xFE0F {
			continue
		}
		if isEmoji(r) {
			flush()
			sz := em * 0.95
			rr := image.Rect(int(x+em*0.05), int(top+(lh-sz)/2), int(x+em*0.05+sz), int(top+(lh-sz)/2+sz))
			f.emoji(img, rr, r)
			x += em * 1.1
			continue
		}
		run = append(run, r)
	}
	flush()
	return x
}

func fitRich(face font.Face, s string, w float64) string {
	if richMeasure(face, s) <= w {
		return s
	}
	r := []rune(s)
	for len(r) > 0 && richMeasure(face, string(r)+"…") > w {
		r = r[:len(r)-1]
	}
	return string(r) + "…"
}
