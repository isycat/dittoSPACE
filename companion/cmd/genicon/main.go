// Command genicon writes the [ ] mark PNGs that go-winres embeds as the
// Windows exe icon (scripts/build.sh). Run from the companion folder.
package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/isycat/dittoSPACE/companion/internal/tray"
)

func main() {
	dir := "winres"
	if len(os.Args) > 1 {
		dir = os.Args[1]
	}
	for _, sz := range []int{16, 20, 24, 32, 40, 48, 64, 256} {
		p := filepath.Join(dir, fmt.Sprintf("icon%d.png", sz))
		if err := os.WriteFile(p, tray.PNG(tray.Connected, sz, tray.AppIcon), 0o644); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
}
