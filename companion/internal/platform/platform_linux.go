//go:build linux

// Linux implementation. Not yet run on the owner's Linux machine: written
// against the freedesktop and systemd-logind specs and tested where a
// headless box allows.
package platform

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"

	"github.com/godbus/dbus/v5"
	"golang.org/x/sys/unix"
)

// ---------------------------------------------------------------- desktop files

func dataHome() string {
	if d := os.Getenv("XDG_DATA_HOME"); d != "" {
		return d
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".local", "share")
}

func configHome() string {
	if d := os.Getenv("XDG_CONFIG_HOME"); d != "" {
		return d
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config")
}

// desktopExec quotes a path for the Exec key.
// [V] https://specifications.freedesktop.org/desktop-entry-spec/latest/exec-variables.html
func desktopExec(exe string) string {
	r := strings.NewReplacer(`\`, `\\`, `"`, `\"`, "`", "\\`", `$`, `\$`)
	return `"` + r.Replace(exe) + `"`
}

func writeFile(path, content string) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, []byte(content), 0o644); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// RegisterURIScheme installs a .desktop file that handles dittospace:// and
// makes it the default handler with xdg-mime (best effort if missing).
// [V] https://specifications.freedesktop.org/shared-mime-info-spec/latest/ (x-scheme-handler)
func registerURIScheme(exe string) error {
	const name = "dittospace-companion-url.desktop"
	content := "[Desktop Entry]\nType=Application\nName=dittoSPACE companion (links)\nNoDisplay=true\n" +
		"Exec=" + desktopExec(exe) + " %u\nMimeType=x-scheme-handler/dittospace;\n"
	if err := writeFile(filepath.Join(dataHome(), "applications", name), content); err != nil {
		return err
	}
	if out, err := exec.Command("xdg-mime", "default", name, "x-scheme-handler/dittospace").CombinedOutput(); err != nil {
		return fmt.Errorf("xdg-mime: %w: %s", err, out)
	}
	return nil
}

// SetAutostart adds or removes ~/.config/autostart/dittospace-companion.desktop.
// [V] https://specifications.freedesktop.org/autostart-spec/latest/
func setAutostart(exe string, on bool) error {
	p := filepath.Join(configHome(), "autostart", "dittospace-companion.desktop")
	if !on {
		err := os.Remove(p)
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	return writeFile(p, "[Desktop Entry]\nType=Application\nName=dittoSPACE companion\nExec="+desktopExec(exe)+"\nX-GNOME-Autostart-enabled=true\n")
}

// ---------------------------------------------------------------- steam

var runningAppID = regexp.MustCompile(`"RunningAppID"\s+"(\d+)"`)

// SteamRegistryPath is where Steam for Linux keeps its registry.
// [I] Not documented by Valve; community tools read RunningAppID from
// ~/.steam/registry.vdf, the Linux counterpart of the Windows registry value.
func SteamRegistryPath() string {
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".steam", "registry.vdf")
}

// ParseSteamRegistry extracts RunningAppID from registry.vdf content.
func ParseSteamRegistry(b []byte) uint32 {
	m := runningAppID.FindSubmatch(b)
	if m == nil {
		return 0
	}
	v, _ := strconv.ParseUint(string(m[1]), 10, 32)
	return uint32(v)
}

// WatchSteam reports RunningAppID now and on every change, watching the
// file's directory with inotify (Steam rewrites the file, so the directory
// is watched, not the inode).
// [V] https://man7.org/linux/man-pages/man7/inotify.7.html
func watchSteam(ctx context.Context, f func(appID uint32)) error {
	return watchFile(ctx, SteamRegistryPath(), func(b []byte) { f(ParseSteamRegistry(b)) })
}

func watchFile(ctx context.Context, path string, onContent func([]byte)) error {
	dir, base := filepath.Dir(path), filepath.Base(path)
	fd, err := unix.InotifyInit1(unix.IN_CLOEXEC)
	if err != nil {
		return err
	}
	if _, err := unix.InotifyAddWatch(fd, dir, unix.IN_CLOSE_WRITE|unix.IN_MOVED_TO|unix.IN_CREATE); err != nil {
		unix.Close(fd)
		return fmt.Errorf("watch %s: %w", dir, err)
	}
	var last []byte
	read := func() {
		b, err := os.ReadFile(path)
		if err != nil || string(b) == string(last) {
			return
		}
		last = b
		onContent(b)
	}
	read()
	go func() { <-ctx.Done(); unix.Close(fd) }()
	go func() {
		buf := make([]byte, 64*(unix.SizeofInotifyEvent+unix.NAME_MAX+1))
		for {
			n, err := unix.Read(fd, buf)
			if err != nil || n <= 0 {
				return
			}
			for off := 0; off+unix.SizeofInotifyEvent <= n; {
				ev := (*unix.InotifyEvent)(unsafePointer(&buf[off]))
				nameBytes := buf[off+unix.SizeofInotifyEvent : off+unix.SizeofInotifyEvent+int(ev.Len)]
				name := strings.TrimRight(string(nameBytes), "\x00")
				off += unix.SizeofInotifyEvent + int(ev.Len)
				if name == base {
					read()
				}
			}
		}
	}()
	return nil
}

// ---------------------------------------------------------------- power

// powerSubscribe listens for logind's Manager.PrepareForSleep(true/false).
// [V] https://www.freedesktop.org/software/systemd/man/latest/org.freedesktop.login1.html
func powerSubscribe(onSuspend, onResume func()) error {
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return err
	}
	if err := conn.AddMatchSignal(dbus.WithMatchInterface("org.freedesktop.login1.Manager"), dbus.WithMatchMember("PrepareForSleep")); err != nil {
		return err
	}
	ch := make(chan *dbus.Signal, 8)
	conn.Signal(ch)
	go func() {
		for s := range ch {
			if s.Name != "org.freedesktop.login1.Manager.PrepareForSleep" || len(s.Body) != 1 {
				continue
			}
			if start, _ := s.Body[0].(bool); start {
				onSuspend()
			} else {
				onResume()
			}
		}
	}()
	return nil
}

// idleSubscribe watches this login session's LockedHint and IdleHint
// properties (PropertiesChanged on the session object).
// [V] same logind page (Session properties LockedHint, IdleHint).
// [I] Whether the desktop sets IdleHint depends on the desktop environment.
func idleSubscribe(onAway func(away bool)) error {
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return err
	}
	session := dbus.ObjectPath("/org/freedesktop/login1/session/auto")
	var real dbus.ObjectPath
	if err := conn.Object("org.freedesktop.login1", "/org/freedesktop/login1").
		Call("org.freedesktop.login1.Manager.GetSessionByPID", 0, uint32(os.Getpid())).Store(&real); err == nil {
		session = real
	}
	if err := conn.AddMatchSignal(dbus.WithMatchObjectPath(session), dbus.WithMatchInterface("org.freedesktop.DBus.Properties"), dbus.WithMatchMember("PropertiesChanged")); err != nil {
		return err
	}
	var mu sync.Mutex
	locked, idle := false, false
	ch := make(chan *dbus.Signal, 8)
	conn.Signal(ch)
	go func() {
		for s := range ch {
			if len(s.Body) < 2 {
				continue
			}
			props, ok := s.Body[1].(map[string]dbus.Variant)
			if !ok {
				continue
			}
			mu.Lock()
			changed := false
			if v, ok := props["LockedHint"]; ok {
				locked, _ = v.Value().(bool)
				changed = true
			}
			if v, ok := props["IdleHint"]; ok {
				idle, _ = v.Value().(bool)
				changed = true
			}
			a := locked || idle
			mu.Unlock()
			if changed {
				onAway(a)
			}
		}
	}()
	return nil
}

// ---------------------------------------------------------------- misc

// OpenURL opens a validated web URL or non-executable local path.
func openURL(u string) error {
	if err := ValidateOpenTarget(u); err != nil {
		return err
	}
	return exec.Command("xdg-open", u).Start()
}

// ComputerName is the host name.
func computerName() string {
	n, err := os.Hostname()
	if err != nil {
		return "PC"
	}
	return n
}
