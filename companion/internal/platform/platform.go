// Package platform holds every OS touchpoint of the companion behind small
// interfaces (spec §6.0), so the core stays platform-free Go and the
// companion can run on Linux later without Windows-only code in the core.
//
// Each interface has a Windows implementation (*_windows.go), a Linux one
// (*_linux.go), stubs for other systems, and a fake in platform/fake for
// tests. Native() returns the implementations for the OS it was built for.
// Every implementation is event-driven; where one does not exist yet it
// returns ErrUnsupported and the app carries on without that feature.
package platform

import (
	"context"
	"errors"
	"github.com/isycat/dittoSPACE/companion/internal/popup"
	"os/exec"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
)

// ErrRunning means another companion instance already runs for this user.
var ErrRunning = errors.New("platform: companion already running")

// ErrUnsupported means this feature has no implementation on this OS yet.
var ErrUnsupported = errors.New("platform: not supported on this OS yet")

// ErrNoSecret means nothing is stored yet (the device is not paired).
var ErrNoSecret = errors.New("platform: no secret stored")

// Instance is the running companion's hold on the single-instance lock.
type Instance interface {
	// Listen accepts lines (dittospace:// URIs, commands) from later
	// instances over local IPC. Never a network port.
	Listen(handle func(line string)) error
	Close()
}

// SingleInstance is the single-instance lock plus local IPC.
type SingleInstance interface {
	// Acquire returns ErrRunning if another instance holds the lock.
	Acquire() (Instance, error)
	// Handoff sends one line to the running instance.
	Handoff(line string) error
}

// URIScheme registers the dittospace:// handler for the current user.
type URIScheme interface{ Register(exe string) error }

// Autostart starts the companion at sign-in.
type Autostart interface {
	Set(exe string, on bool) error
}

// PowerEvents reports suspend and resume.
type PowerEvents interface {
	Subscribe(onSuspend, onResume func()) error
}

// IdleDetector reports the user going away (locked, idle, display off) and
// coming back.
type IdleDetector interface {
	Subscribe(onAway func(away bool)) error
}

// GameDetector reports Steam's running game id (0 = none).
type GameDetector interface {
	Watch(ctx context.Context, f func(appID uint32)) error
}

// ForegroundWatcher reports listed game exes starting and exiting.
type ForegroundWatcher interface {
	Watch(ctx context.Context, games []string, onChange func(exe string, running bool)) error
	SetGames(games []string)
}

// Notifier shows toasts. Text comes from our code or ids, never event text.
type Notifier interface {
	// Register gives notifications the app's own name and icon (on Windows
	// an AppUserModelID; elsewhere a no-op). Called once at start.
	Register(name string, iconPNG []byte) error
	Toast(title, body string) error
}

// SecretStore keeps the companion's secrets (Firebase refresh token,
// runtime tokens) in the OS credential store, never in a file (owner,
// 2026-12-15): Windows Credential Manager, Secret Service on Linux
// (GNOME Keyring, KWallet), Keychain on macOS.
type SecretStore interface {
	Set(key, value string) error
	// Get returns ErrNoSecret when the key is not stored.
	Get(key string) (string, error)
	// Delete removes the key; a missing key is not an error.
	Delete(key string) error
	// Available reports whether a credential store can be used at all;
	// pairing refuses to start when it cannot.
	Available() error
}

// Launcher starts and finds runtime processes (the supervisor's
// ProcessWatcher). Implementations wait on the process without polling.
type Launcher interface {
	Start(r config.Runtime) (supervisor.Process, error)
	Find(r config.Runtime) (supervisor.Process, error)
	// Alive reports whether a process with this pid is running.
	Alive(pid int) bool
}

// Paths are per-user locations, looked up per OS.
type Paths interface {
	ConfigDir() (string, error) // ~/.dittospace on every OS (never AppData)
	LogDir() (string, error)    // ~/.dittospace/logs
	CodexConfig() (string, error)
	GeminiConfigDir() (string, error)
}

// Desktop opens URLs and files and names the computer.
type Desktop interface {
	Open(target string) error
	ComputerName() string
	// HideConsole keeps a console child (codex app-server, PowerShell)
	// from opening a window.
	HideConsole(cmd *exec.Cmd)
	// Confirm asks the person a yes/no question in a native dialog. It
	// returns false when no dialog can be shown, so callers fail closed.
	Confirm(title, question string) bool
	// LightTaskbar reports a light taskbar/panel, so the tray draws the
	// dark variant of the mark. Unknown means false (dark).
	LightTaskbar() bool
	// FindCLI finds an app's command-line tool ("claude", "codex"), also
	// where the app bundles it; "" if not found.
	FindCLI(name string) string
}

// Popup is the custom-drawn tray popup (docs/mockups/companion.html).
// Where it is not supported the tray falls back to the native menu.
type Popup interface {
	Supported() bool
	// Show opens it near the mouse; call from the tray's click callback.
	Show(main *popup.Menu, flyouts map[string]*popup.Menu, onClick func(id string)) error
	// Refresh swaps in new menus if the popup is open; any goroutine.
	Refresh(main *popup.Menu, flyouts map[string]*popup.Menu)
}

// Cards shows notification cards: the mockup's dark .toast drawn by
// package popup, stacked above the tray (not the OS's own toasts).
type Cards interface {
	// Show displays the card. onClick gets a button's ID, or "" for a click
	// on the card itself; it is not called when the card times out. Safe
	// from any goroutine.
	Show(t popup.Toast, onClick func(id string)) error
}

// Platform bundles one implementation of each touchpoint.
type Platform struct {
	Instance   SingleInstance
	URIScheme  URIScheme
	Autostart  Autostart
	Power      PowerEvents
	Idle       IdleDetector
	Steam      GameDetector
	Foreground ForegroundWatcher
	Notifier   Notifier
	Secrets    SecretStore
	Launcher   Launcher
	Paths      Paths
	Desktop    Desktop
	Popup      Popup
	Cards      Cards
}
