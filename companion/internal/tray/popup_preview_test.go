package tray

import (
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"os"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

func TestPopupMenusPreview(t *testing.T) {
	for name, v := range map[string]View{
		"unpaired": {AutoSteam: true, AutoGames: true},
		"paired": {Paired: true, Connected: true, Device: "pc-babybunny", QuietOn: true, QuietReason: "game", QuietDetail: "factorio.exe",
			AutoSteam: true, AutoGames: true, Coordinators: []Coordinator{{Name: "code-coord", Runtime: "Codex"}, {Name: "d3d-coord", Runtime: "Antigravity", Status: "working"}},
			Runtimes: []Runtime{{ID: "codex-local", Name: "Codex", State: "running", Keep: true}}},
	} {
		main, fly := PopupMenus(v, time.Now())
		if main.Rows[0].Kind != popup.Header {
			t.Fatal("header first")
		}
		d := os.Getenv("POPUP_PREVIEW")
		if d == "" {
			continue
		}
		f := popup.LoadFonts(nil, nil, nil)
		if p := os.Getenv("COLR_FONT"); p != "" {
			if cf, err := popup.LoadColorFont(p); err == nil {
				f.Emoji = func(dst *image.RGBA, r image.Rectangle) { cf.Draw(dst, r, '🤖') }
			}
		}
		sc := &popup.Scene{Main: main, Fly: fly["quiet"], FlyAt: 4}
		sc.Hover.Row = -1
		img, _ := popup.Render(sc, 280, fly["quiet"].Height(), 1, f)
		bg := image.NewRGBA(img.Bounds())
		draw.Draw(bg, bg.Bounds(), image.NewUniform(color.RGBA{0x15, 0x14, 0x1f, 0xff}), image.Point{}, draw.Src)
		draw.Draw(bg, bg.Bounds(), img, image.Point{}, draw.Over)
		fo, _ := os.Create(d + "/tray-" + name + ".png")
		_ = png.Encode(fo, bg)
		fo.Close()
	}
}
