package popup

import (
	"os"

	"golang.org/x/image/font/gofont/gomedium"
	"golang.org/x/image/font/gofont/gomono"
	"golang.org/x/image/font/gofont/goregular"
	"golang.org/x/image/font/opentype"
)

// LoadFonts takes, for each role, the first file that parses; a role with
// no usable file gets the embedded Go font.
func LoadFonts(regular, semibold, mono []string) *Fonts {
	pick := func(paths []string, fb []byte) *opentype.Font {
		for _, p := range paths {
			b, err := os.ReadFile(p)
			if err != nil {
				continue
			}
			if f, err := opentype.Parse(b); err == nil {
				return f
			}
			if c, err := opentype.ParseCollection(b); err == nil && c.NumFonts() > 0 {
				if f, err := c.Font(0); err == nil {
					return f
				}
			}
		}
		f, _ := opentype.Parse(fb)
		return f
	}
	return &Fonts{
		Regular:  pick(regular, goregular.TTF),
		Semibold: pick(semibold, gomedium.TTF),
		Mono:     pick(mono, gomono.TTF),
	}
}
