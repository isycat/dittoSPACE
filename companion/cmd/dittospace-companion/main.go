// Command dittospace-companion is the dittoSPACE tray companion (spec §6).
// Modes (".exe" on Windows):
//
//	dittospace-companion.exe                       tray (autostart)
//	dittospace-companion.exe dittospace://...      URI handoff to the tray
//	dittospace-companion.exe --antigravity-sidecar Antigravity sidecar
package main

import (
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"

	"github.com/isycat/dittoSPACE/companion/internal/app"
	"github.com/isycat/dittoSPACE/companion/internal/logfile"
	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

var version = "0.1.0-dev" // set with -ldflags "-X main.version=..."

func main() {
	sidecar := flag.Bool("antigravity-sidecar", false, "run as the Antigravity sidecar")
	showVersion := flag.Bool("version", false, "print the version")
	flag.Parse()
	if *showVersion {
		fmt.Println(version)
		return
	}

	name := "companion"
	if *sidecar {
		name = "sidecar"
	}
	plat := platform.Native()
	var out io.Writer = os.Stderr
	logDir, _ := plat.Paths.LogDir()
	if w, err := logfile.Default(logDir, name); err == nil {
		out = w
	}
	log := slog.New(slog.NewTextHandler(out, &slog.HandlerOptions{Level: slog.LevelInfo}))
	slog.SetDefault(log)

	exe, err := os.Executable()
	if err == nil {
		exe, _ = filepath.EvalSymlinks(exe)
	}
	a, err := app.Load(plat, version, exe, log, logDir)
	if err != nil {
		log.Error("load", "err", err)
		os.Exit(1)
	}
	if *sidecar {
		err = a.RunSidecar()
	} else {
		err = a.RunTray(flag.Args())
	}
	if err != nil {
		log.Error("exit", "err", err)
		os.Exit(1)
	}
}
