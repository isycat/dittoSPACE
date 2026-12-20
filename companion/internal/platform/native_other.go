//go:build !windows && !linux

package platform

import (
	"os"
	"os/exec"
	"runtime"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
)

// Other systems (macOS, BSDs): single instance and plain processes work;
// the rest is off until someone needs it.

type otherSingle struct{}

func (otherSingle) Acquire() (Instance, error) { return acquire() }
func (otherSingle) Handoff(line string) error  { return handoff(line) }

type otherLauncher struct{}

type otherProc struct{ c *exec.Cmd }

func (p otherProc) Pid() int    { return p.c.Process.Pid }
func (p otherProc) Wait() error { return p.c.Wait() }

func (otherLauncher) Start(r config.Runtime) (supervisor.Process, error) {
	c := exec.Command(r.Exe, r.Args...)
	c.Dir = r.Dir
	if err := c.Start(); err != nil {
		return nil, err
	}
	return otherProc{c}, nil
}
func (otherLauncher) Find(config.Runtime) (supervisor.Process, error) { return nil, nil }
func (otherLauncher) Alive(int) bool                                  { return true }

type otherDesktop struct{}

func (otherDesktop) Open(t string) error {
	if err := ValidateOpenTarget(t); err != nil {
		return err
	}
	if runtime.GOOS == "darwin" {
		return exec.Command("open", t).Start()
	}
	return exec.Command("xdg-open", t).Start()
}
func (otherDesktop) ComputerName() string {
	n, err := os.Hostname()
	if err != nil {
		return "PC"
	}
	return n
}
func (otherDesktop) HideConsole(*exec.Cmd)       {}
func (otherDesktop) Confirm(string, string) bool { return false }
func (otherDesktop) LightTaskbar() bool          { return false }
func (otherDesktop) FindCLI(n string) string     { return findCLI(n) }

// Native returns what exists on this OS.
func Native() Platform {
	return Platform{
		Instance: otherSingle{}, URIScheme: noURIScheme{}, Autostart: noAutostart{},
		Power: noPower{}, Idle: noIdle{}, Steam: noSteam{}, Foreground: noForeground{},
		Notifier: logNotifier{}, Launcher: otherLauncher{}, Paths: stdPaths{}, Desktop: otherDesktop{},
		Secrets: keyringStore{}, Popup: noPopup{}, Cards: logCards{},
	}
}
