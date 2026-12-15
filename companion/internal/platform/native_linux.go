//go:build linux

package platform

import (
	"context"
	"os/exec"
)

type unixSingle struct{}

func (unixSingle) Acquire() (Instance, error) { return acquire() }
func (unixSingle) Handoff(line string) error  { return handoff(line) }

type linuxURI struct{}

func (linuxURI) Register(exe string) error { return registerURIScheme(exe) }

type linuxAutostart struct{}

func (linuxAutostart) Set(exe string, on bool) error { return setAutostart(exe, on) }

type linuxPower struct{}

func (linuxPower) Subscribe(onSuspend, onResume func()) error {
	return powerSubscribe(onSuspend, onResume)
}

type linuxIdle struct{}

func (linuxIdle) Subscribe(onAway func(bool)) error { return idleSubscribe(onAway) }

type linuxSteam struct{}

func (linuxSteam) Watch(ctx context.Context, f func(uint32)) error { return watchSteam(ctx, f) }

type linuxDesktop struct{}

func (linuxDesktop) Open(t string) error   { return openURL(t) }
func (linuxDesktop) ComputerName() string  { return computerName() }
func (linuxDesktop) HideConsole(*exec.Cmd) {}

func (linuxDesktop) LightTaskbar() bool      { return false }
func (linuxDesktop) FindCLI(n string) string { return findCLI(n) }

// Confirm uses zenity or kdialog when present; with neither it says no.
func (linuxDesktop) Confirm(title, q string) bool {
	if p, err := exec.LookPath("zenity"); err == nil {
		return exec.Command(p, "--question", "--title="+title, "--text="+q, "--no-markup").Run() == nil
	}
	if p, err := exec.LookPath("kdialog"); err == nil {
		return exec.Command(p, "--title", title, "--yesno", q).Run() == nil
	}
	return false
}

// Native returns the Linux implementations. The manual game list has no
// foreground watcher on Linux yet (X11 _NET_ACTIVE_WINDOW is the plan;
// Wayland has no general equivalent), so Steam detection and manual quiet
// cover games for now.
func Native() Platform {
	return Platform{
		Instance: unixSingle{}, URIScheme: linuxURI{}, Autostart: linuxAutostart{},
		Power: linuxPower{}, Idle: linuxIdle{}, Steam: linuxSteam{}, Foreground: noForeground{},
		Notifier: dbusNotifier{}, Launcher: linuxLauncher{}, Paths: stdPaths{}, Desktop: linuxDesktop{},
		Secrets: keyringStore{}, Popup: noPopup{}, Cards: dbusCards{},
	}
}
