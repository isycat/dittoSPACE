package tray

import (
	"bytes"
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"os"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

// TestCardsPreview renders every card and tray icon state to PREVIEW_DIR
// (Inter and Twemoji stand in for Segoe UI off Windows).
func TestCardsPreview(t *testing.T) {
	d := os.Getenv("PREVIEW_DIR")
	if d == "" {
		t.Skip()
	}
	f := popup.LoadFonts([]string{"/usr/share/fonts/opentype/inter/Inter-Regular.otf"}, []string{"/usr/share/fonts/opentype/inter/Inter-SemiBold.otf"}, nil)
	if cf, err := popup.LoadColorFont("/tmp/fnt/twemoji.ttf"); err == nil {
		f.Glyph = cf.Draw
	} else {
		t.Log(err)
	}
	toasts := []popup.Toast{
		{Badge: popup.BadgeProblem, Age: "now", Title: "Alert from Corin", Body: "CI runners are down until 12:00. Don't merge to main.", Buttons: []popup.Button{{ID: "ack", Label: "Acknowledge"}, {ID: "open", Label: "Open"}}},
		{Badge: popup.BadgePaused, Age: "now", Avatar: '🤖', Title: "d3d-coord is paused", Body: "120 writes in the last hour. 3 events are waiting.", Buttons: []popup.Button{{ID: "resume", Label: "Resume"}, {ID: "open", Label: "Open coordinator"}}},
		{Badge: popup.BadgeQuiet, Age: "now", Avatar: '🤖', Title: "cmp-coord mentioned you", Body: "The sensor fix needs a decision on the reconnect timeout. 👍 for 30 s?", Buttons: []popup.Button{{ID: "approve", Emoji: '👍', Label: "Approve"}, {ID: "open", Label: "Open chat"}}},
		{Badge: popup.BadgeQuiet, Age: "now", Title: "Quiet mode on", Body: "Factorio is running. Coordinators skip heavy local builds.", Buttons: []popup.Button{{ID: "off", Label: "Turn off"}}},
	}
	bg := color.RGBA{0x0f, 0x0e, 0x16, 0xff}
	for _, sc := range []float64{2} {
		var imgs []*image.RGBA
		W, H := 0, 0
		for i := range toasts {
			hover := ""
			if i == 0 {
				hover = ""
			}
			im, _ := popup.RenderToast(&toasts[i], hover, sc, f)
			imgs = append(imgs, im)
			if im.Bounds().Dx() > W {
				W = im.Bounds().Dx()
			}
			H += im.Bounds().Dy() - int(44*sc) // overlap the shadow padding
		}
		out := image.NewRGBA(image.Rect(0, 0, W, H+int(44*sc)))
		draw.Draw(out, out.Bounds(), image.NewUniform(bg), image.Point{}, draw.Src)
		y := 0
		for _, im := range imgs {
			draw.Draw(out, im.Bounds().Add(image.Pt(0, y)), im, image.Point{}, draw.Over)
			y += im.Bounds().Dy() - int(44*sc)
		}
		fo, _ := os.Create(d + "/notifications.png")
		_ = png.Encode(fo, out)
		fo.Close()
	}
	// Tray icon states, actual size and 4x, on a dark and a light taskbar.
	states := []IconState{Connected, Quiet, Paused, Error, Offline}
	cell := 160
	out := image.NewRGBA(image.Rect(0, 0, cell*len(states), cell*2))
	for row, th := range []Theme{DarkSurface, LightSurface} {
		c := color.RGBA{0x1c, 0x1c, 0x1c, 0xff}
		if th == LightSurface {
			c = color.RGBA{0xee, 0xee, 0xee, 0xff}
		}
		draw.Draw(out, image.Rect(0, row*cell, out.Bounds().Dx(), (row+1)*cell), image.NewUniform(c), image.Point{}, draw.Src)
		for i, st := range states {
			big, _ := png.Decode(bytes.NewReader(PNG(st, 128, th)))
			draw.Draw(out, image.Rect(i*cell+16, row*cell+4, i*cell+144, row*cell+132), big, image.Point{}, draw.Over)
			sm, _ := png.Decode(bytes.NewReader(PNG(st, 32, th)))
			draw.Draw(out, image.Rect(i*cell+64, row*cell+128, i*cell+96, row*cell+160), sm, image.Point{}, draw.Over)
		}
	}
	fo, _ := os.Create(d + "/tray-icons.png")
	_ = png.Encode(fo, out)
	fo.Close()
}
