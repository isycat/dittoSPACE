package popup

import (
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"os"
	"testing"
)

func TestDemoHeightsMatchMockup(t *testing.T) {
	main, subs := Demo()
	// Measured in Chromium from docs/mockups/companion.html.
	if h := main.Height(); h != 399 {
		t.Errorf("main height %d, mockup 399", h)
	}
	if h := subs["quiet"].Height(); h != 2+8+7*34+9 {
		t.Errorf("quiet height %d", h)
	}
}

func TestRenderPreview(t *testing.T) {
	main, subs := Demo()
	f := LoadFonts(nil, nil, nil)
	for _, sc := range []float64{1, 1.5} {
		s := &Scene{Main: main, Fly: subs["quiet"], FlyAt: 5}
		img, hits := Render(s, 280, subs["quiet"].Height(), sc, f)
		if len(hits) == 0 {
			t.Fatal("no hit areas")
		}
		if d := os.Getenv("POPUP_PREVIEW"); d != "" {
			bg := image.NewRGBA(img.Bounds())
			draw.Draw(bg, bg.Bounds(), image.NewUniform(color.RGBA{0x15, 0x14, 0x1f, 0xff}), image.Point{}, draw.Src)
			draw.Draw(bg, bg.Bounds(), img, image.Point{}, draw.Over)
			fo, _ := os.Create(d + "/popup-" + map[float64]string{1: "100", 1.5: "150"}[sc] + ".png")
			_ = png.Encode(fo, bg)
			fo.Close()
		}
	}
}

func TestColorEmojiPreview(t *testing.T) {
	p := os.Getenv("COLR_FONT")
	if p == "" {
		t.Skip("set COLR_FONT to a COLR v0 font")
	}
	cf, err := LoadColorFont(p)
	if err != nil {
		t.Fatal(err)
	}
	img := image.NewRGBA(image.Rect(0, 0, 72, 72))
	if !cf.Draw(img, image.Rect(4, 4, 68, 68), '🤖') {
		t.Fatal("robot not drawn")
	}
	if d := os.Getenv("POPUP_PREVIEW"); d != "" {
		fo, _ := os.Create(d + "/robot.png")
		_ = png.Encode(fo, img)
		fo.Close()
	}
}

func TestToastHasCloseButton(t *testing.T) {
	f := LoadFonts(nil, nil, nil)
	toast := &Toast{Age: "now", Avatar: '🤖', Title: "hello", Body: "body", Buttons: []Button{{ID: "open", Label: "Open"}}}
	_, hits := RenderToast(toast, CloseID, 1.0, f)
	found := false
	for _, h := range hits {
		if h.Menu == CloseID && h.Rect.Dx() >= 18 && h.Rect.Dy() >= 18 {
			found = true
		}
	}
	if !found {
		t.Fatalf("expected CloseID hit in toast, got %+v", hits)
	}
}
