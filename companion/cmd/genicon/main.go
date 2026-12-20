// Command genicon scales winres/app-icon.png into the PNG sizes that go-winres
// embeds as the Windows exe icon (scripts/build.sh). Run from the companion folder.
package main

import (
	"fmt"
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
	"path/filepath"
)

func main() {
	dir := "winres"
	if len(os.Args) > 1 {
		dir = os.Args[1]
	}
	f, err := os.Open(filepath.Join(dir, "app-icon.png"))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	src, err := png.Decode(f)
	_ = f.Close()
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	for _, sz := range []int{16, 20, 24, 32, 40, 48, 64, 256} {
		dst := downscale(src, sz)
		p := filepath.Join(dir, fmt.Sprintf("icon%d.png", sz))
		out, err := os.Create(p)
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		if err := png.Encode(out, dst); err != nil {
			_ = out.Close()
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		if err := out.Close(); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
}

// downscale area-averages src into a size x size NRGBA image in premultiplied
// alpha space so rounded transparent corners stay crisp at small icon sizes.
func downscale(src image.Image, size int) *image.NRGBA {
	b := src.Bounds()
	sw, sh := float64(b.Dx()), float64(b.Dy())
	dst := image.NewNRGBA(image.Rect(0, 0, size, size))
	scaleX, scaleY := sw/float64(size), sh/float64(size)
	for dy := 0; dy < size; dy++ {
		sy0 := float64(dy) * scaleY
		sy1 := float64(dy+1) * scaleY
		yStart := int(math.Floor(sy0))
		yEnd := int(math.Ceil(sy1))
		if yEnd > b.Dy() {
			yEnd = b.Dy()
		}
		for dx := 0; dx < size; dx++ {
			sx0 := float64(dx) * scaleX
			sx1 := float64(dx+1) * scaleX
			xStart := int(math.Floor(sx0))
			xEnd := int(math.Ceil(sx1))
			if xEnd > b.Dx() {
				xEnd = b.Dx()
			}
			var rSum, gSum, bSum, aSum, wSum float64
			for sy := yStart; sy < yEnd; sy++ {
				wy := math.Min(sy1, float64(sy+1)) - math.Max(sy0, float64(sy))
				for sx := xStart; sx < xEnd; sx++ {
					wx := math.Min(sx1, float64(sx+1)) - math.Max(sx0, float64(sx))
					w := wx * wy
					r, g, bl, a := src.At(b.Min.X+sx, b.Min.Y+sy).RGBA()
					rSum += float64(r) * w
					gSum += float64(g) * w
					bSum += float64(bl) * w
					aSum += float64(a) * w
					wSum += w
				}
			}
			if wSum == 0 || aSum == 0 {
				continue
			}
			aAvg := aSum / wSum
			rAvg := (rSum / wSum) * 65535.0 / aAvg
			gAvg := (gSum / wSum) * 65535.0 / aAvg
			bAvg := (bSum / wSum) * 65535.0 / aAvg
			clamp := func(v float64) uint8 {
				u := math.Round(v / 257.0)
				if u < 0 {
					return 0
				}
				if u > 255 {
					return 255
				}
				return uint8(u)
			}
			dst.SetNRGBA(dx, dy, color.NRGBA{R: clamp(rAvg), G: clamp(gAvg), B: clamp(bAvg), A: clamp(aAvg)})
		}
	}
	return dst
}
