// Command dittospace-companion is the dittoSPACE tray companion (spec §6).
// Modes (".exe" on Windows):
//
//	dittospace-companion.exe                       tray (autostart)
//	dittospace-companion.exe dittospace://...      URI handoff to the tray
//
// It always runs from one place, ~/.dittospace/bin: started from anywhere
// else (a download, a build folder), it installs itself there, starts that
// copy, which takes over from a running companion, and exits. Updates
// replace that one file (internal/update), so there is never a pile of
// versioned exes.
package main

import (
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"

	"github.com/isycat/dittoSPACE/companion/internal/app"
	"github.com/isycat/dittoSPACE/companion/internal/logfile"
	"github.com/isycat/dittoSPACE/companion/internal/platform"
	"github.com/isycat/dittoSPACE/companion/internal/update"
)

var version = "0.1.0-dev" // set with -ldflags "-X main.version=..."

func main() {
	showVersion := flag.Bool("version", false, "print the version")
	afterUpdate := flag.Bool("after-update", false, "started by a self-update or restart")
	replace := flag.Bool("replace", false, "ask a running companion to quit and take over")
	flag.Parse()
	if *showVersion {
		fmt.Println(version)
		return
	}

	name := "companion"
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
	if dst, err := installPath(); err == nil && !samePath(exe, dst) && os.Getenv("DITTOSPACE_NO_INSTALL") == "" {
		if err := update.Install(exe, dst); err != nil {
			log.Warn("install to the fixed path failed; running from here", "to", dst, "err", err)
		} else {
			cmd := exec.Command(dst, append([]string{"--replace"}, flag.Args()...)...)
			if err := cmd.Start(); err == nil {
				log.Info("installed; handing over", "from", exe, "to", dst, "version", version)
				_ = cmd.Process.Release()
				return
			}
			log.Warn("start installed copy", "to", dst, "err", err)
		}
	}
	a, err := app.Load(plat, version, exe, log, logDir)
	if err != nil {
		log.Error("load", "err", err)
		os.Exit(1)
	}
	a.AfterUpdate = *afterUpdate || *replace
	a.Replace = *replace
	log.Info("start", "version", version, "exe", exe)
	err = a.RunTray(flag.Args())
	if err != nil {
		log.Error("exit", "err", err)
		os.Exit(1)
	}
}

// installPath is ~/.dittospace/bin/dittospace-companion(.exe).
func installPath() (string, error) {
	d, err := platform.DataDir()
	if err != nil {
		return "", err
	}
	name := "dittospace-companion"
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	return filepath.Join(d, "bin", name), nil
}

func samePath(a, b string) bool {
	a, b = filepath.Clean(a), filepath.Clean(b)
	if runtime.GOOS == "windows" {
		return strings.EqualFold(a, b)
	}
	return a == b
}
