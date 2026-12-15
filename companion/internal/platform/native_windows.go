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
	return findStoreCodex()
}

// findStoreCodex finds the Codex CLI of the Microsoft Store (MSIX) Codex
// app, which is not on PATH: first its App Execution Alias (only read and
// run, never written), then codex.exe inside the installed package.
func findStoreCodex() string {
	if la := os.Getenv("LOCALAPPDATA"); la != "" {
		p := filepath.Join(la, "Microsoft", "WindowsApps", "codex.exe")
		if _, err := os.Lstat(p); err == nil {
			return p
		}
	}
	c := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
		"Get-AppxPackage -Name 'OpenAI.Codex*' | Sort-Object Version -Descending | ForEach-Object { $_.InstallLocation }")
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	out, err := c.Output()
	if err != nil {
		return ""
	}
	for _, loc := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		if p := findCodexIn(strings.TrimSpace(loc)); p != "" {
			return p
		}
	}
	return ""
}

// findCodexIn looks for codex.exe in a package folder: the known places
// first, then anywhere up to four levels down.
func findCodexIn(root string) string {
	if root == "" {
		return ""
	}
	for _, rel := range []string{"codex.exe", `app\resources\codex.exe`, `resources\codex.exe`, `bin\codex.exe`} {
		if p := filepath.Join(root, rel); fileExists(p) {
			return p
		}
	}
	found := ""
	base := strings.Count(filepath.Clean(root), string(filepath.Separator))
	_ = filepath.WalkDir(root, func(p string, d os.DirEntry, err error) error {
		if err != nil || found != "" {
			return filepath.SkipDir
		}
		if d.IsDir() && strings.Count(p, string(filepath.Separator))-base >= 4 {
			return filepath.SkipDir
		}
		if !d.IsDir() && strings.EqualFold(d.Name(), "codex.exe") {
			found = p
		}
		return nil
	})
	return found
}

func fileExists(p string) bool { st, err := os.Stat(p); return err == nil && !st.IsDir() }

// Native returns the Windows implementations.
func Native() Platform {
	return Platform{
		Instance: winSingle{}, URIScheme: winURI{}, Autostart: winAutostart{},
		Power: winPower{}, Idle: winIdle{}, Steam: winSteam{}, Foreground: &winForeground{},
		Notifier: winNotifier{}, Launcher: winLauncher{}, Paths: stdPaths{}, Desktop: winDesktop{},
		Secrets: keyringStore{}, Popup: winPopup{},
	}
}
