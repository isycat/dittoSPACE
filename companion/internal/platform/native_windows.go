//go:build windows

package platform

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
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

var procMessageBoxW = user32.NewProc("MessageBoxW")

// Confirm shows a topmost Yes/No message box.
func (winDesktop) Confirm(title, q string) bool {
	t, err1 := windows.UTF16PtrFromString(title)
	m, err2 := windows.UTF16PtrFromString(q)
	if err1 != nil || err2 != nil {
		return false
	}
	const mbYesNo, mbIconQuestion, mbTopmost, mbSetForeground, idYes = 0x4, 0x20, 0x40000, 0x10000, 6
	r, _, _ := procMessageBoxW.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)),
		mbYesNo|mbIconQuestion|mbTopmost|mbSetForeground)
	return r == idYes
}

// LightTaskbar reads the taskbar theme (SystemUsesLightTheme = 1).
func (winDesktop) LightTaskbar() bool {
	k, err := registry.OpenKey(registry.CURRENT_USER, `Software\Microsoft\Windows\CurrentVersion\Themes\Personalize`, registry.QUERY_VALUE)
	if err != nil {
		return false
	}
	defer k.Close()
	v, _, err := k.GetIntegerValue("SystemUsesLightTheme")
	return err == nil && v == 1
}

// FindCLI finds claude.exe / codex.exe on PATH, in ~/.local/bin, or for
// Codex inside the Codex app's package (Get-AppxPackage OpenAI.Codex).
func (winDesktop) FindCLI(name string) string {
	if p := findCLI(name, ".exe"); p != "" {
		return p
	}
	if name != "codex" {
		return ""
	}
	c := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
		"(Get-AppxPackage -Name OpenAI.Codex | Select-Object -First 1).InstallLocation")
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	out, err := c.Output()
	if err != nil {
		return ""
	}
	p := filepath.Join(strings.TrimSpace(string(out)), "app", "resources", "codex.exe")
	if _, err := os.Stat(p); err == nil {
		return p
	}
	return ""
}

// Native returns the Windows implementations.
func Native() Platform {
	return Platform{
		Instance: winSingle{}, URIScheme: winURI{}, Autostart: winAutostart{},
		Power: winPower{}, Idle: winIdle{}, Steam: winSteam{}, Foreground: &winForeground{},
		Notifier: winNotifier{}, Launcher: winLauncher{}, Paths: stdPaths{}, Desktop: winDesktop{},
		Secrets: keyringStore{}, Popup: winPopup{},
	}
}
