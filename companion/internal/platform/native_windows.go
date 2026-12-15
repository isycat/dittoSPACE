//go:build windows

package platform

import (
	"context"
	"os/exec"
	"syscall"
)

type winSingle struct{}

func (winSingle) Acquire() (Instance, error) { return acquire() }
func (winSingle) Handoff(line string) error  { return handoff(line) }

type winURI struct{}

func (winURI) Register(exe string) error { return registerURIScheme(exe) }

type winAutostart struct{}

func (winAutostart) Set(exe string, on bool) error { return setAutostart(exe, on) }

type winPower struct{}

func (winPower) Subscribe(onSuspend, onResume func()) error {
	return powerSubscribe(onSuspend, onResume)
}

type winIdle struct{}

func (winIdle) Subscribe(onAway func(bool)) error { return idleSubscribe(onAway) }

type winSteam struct{}

func (winSteam) Watch(ctx context.Context, f func(uint32)) error { return watchSteam(ctx, f) }

type winForeground struct{ g *GameWatcher }

func (w *winForeground) Watch(ctx context.Context, games []string, on func(string, bool)) error {
	w.g = watchGames(ctx, games, on)
	return nil
}

func (w *winForeground) SetGames(games []string) {
	if w.g != nil {
		w.g.SetGames(games)
	}
}

type winDesktop struct{}

func (winDesktop) Open(t string) error  { return openURL(t) }
func (winDesktop) ComputerName() string { return computerName() }
func (winDesktop) HideConsole(c *exec.Cmd) {
	// CREATE_NO_WINDOW
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
}

// Native returns the Windows implementations.
func Native() Platform {
	return Platform{
		Instance: winSingle{}, URIScheme: winURI{}, Autostart: winAutostart{},
		Power: winPower{}, Idle: winIdle{}, Steam: winSteam{}, Foreground: &winForeground{},
		Notifier: winNotifier{}, Launcher: winLauncher{}, Paths: stdPaths{}, Desktop: winDesktop{},
		Secrets: &FileSecretStore{Path: secretPath(), protect: dpapiProtect, unprotect: dpapiUnprotect},
	}
}
