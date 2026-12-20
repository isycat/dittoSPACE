//go:build windows

// Windows implementation: the glue: single instance with a named pipe,
// URI scheme and autostart registration, Steam and game watching, and
// power/presence notifications. Everything is event-driven: registry change
// notifications, WinEvent hooks, process-handle waits and power callbacks.
// Nothing polls.
package platform

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/Microsoft/go-winio"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const mutexName = `Local\dittoSPACE-companion`

// ---------------------------------------------------------------- single

// Instance is the running companion's hold on the single-instance mutex and
// its pipe listener.
type winInstance struct {
	mutex windows.Handle
	ln    net.Listener
}

func pipeName() (string, error) {
	tok := windows.GetCurrentProcessToken()
	u, err := tok.GetTokenUser()
	if err != nil {
		return "", err
	}
	return `\\.\pipe\dittospace-companion-` + u.User.Sid.String(), nil
}

// Acquire takes the single-instance mutex (spec §6.1). If another instance
// holds it, Acquire returns ErrRunning; the caller then uses Handoff.
func acquire() (Instance, error) {
	name, _ := windows.UTF16PtrFromString(mutexName)
	h, err := windows.CreateMutex(nil, true, name)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		windows.CloseHandle(h)
		return nil, ErrRunning
	}
	if err != nil {
		return nil, err
	}
	return &winInstance{mutex: h}, nil
}

// Listen opens the per-user pipe. Its ACL allows only the current user
// (and SYSTEM): D:P(A;;GA;;;<user SID>)(A;;GA;;;SY). A named pipe is local
// IPC, not a network port.
// [V] https://learn.microsoft.com/en-us/windows/win32/ipc/named-pipe-security-and-access-rights
func (in *winInstance) Listen(handle func(line string)) error {
	name, err := pipeName()
	if err != nil {
		return err
	}
	u, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	sddl := fmt.Sprintf("D:P(A;;GA;;;%s)(A;;GA;;;SY)", u.User.Sid.String())
	ln, err := winio.ListenPipe(name, &winio.PipeConfig{SecurityDescriptor: sddl, MessageMode: false})
	if err != nil {
		return err
	}
	in.ln = ln
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
				line, err := bufio.NewReader(io.LimitReader(c, 4096)).ReadString('\n')
				if err == nil || errors.Is(err, io.EOF) {
					if l := strings.TrimSpace(line); l != "" {
						handle(l)
					}
				}
			}()
		}
	}()
	return nil
}

// Close releases the pipe and mutex.
func (in *winInstance) Close() {
	if in.ln != nil {
		in.ln.Close()
	}
	windows.ReleaseMutex(in.mutex)
	windows.CloseHandle(in.mutex)
}

// Handoff sends one line (a dittospace:// URI or a command) to the running
// instance.
func handoff(line string) error {
	name, err := pipeName()
	if err != nil {
		return err
	}
	to := 5 * time.Second
	c, err := winio.DialPipe(name, &to)
	if err != nil {
		return err
	}
	defer c.Close()
	_, err = io.WriteString(c, line+"\n")
	return err
}

// ---------------------------------------------------------------- registry

// RegisterURIScheme registers dittospace:// for the current user.
// [V] https://learn.microsoft.com/en-us/previous-versions/windows/internet-explorer/ie-developer/platform-apis/aa767914(v=vs.85)
func registerURIScheme(exe string) error {
	k, _, err := registry.CreateKey(registry.CURRENT_USER, `Software\Classes\dittospace`, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if err := k.SetStringValue("", "URL:dittoSPACE companion"); err != nil {
		return err
	}
	if err := k.SetStringValue("URL Protocol", ""); err != nil {
		return err
	}
	c, _, err := registry.CreateKey(registry.CURRENT_USER, `Software\Classes\dittospace\shell\open\command`, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer c.Close()
	return c.SetStringValue("", fmt.Sprintf(`"%s" "%%1"`, exe))
}

// SetAutostart adds or removes the HKCU Run value (spec §6).
// [V] https://learn.microsoft.com/en-us/windows/win32/setupapi/run-and-runonce-registry-keys
func setAutostart(exe string, on bool) error {
	k, err := registry.OpenKey(registry.CURRENT_USER, `Software\Microsoft\Windows\CurrentVersion\Run`, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if !on {
		err := k.DeleteValue("dittoSPACE")
		if errors.Is(err, registry.ErrNotExist) {
			return nil
		}
		return err
	}
	return k.SetStringValue("dittoSPACE", `"`+exe+`"`)
}

// ---------------------------------------------------------------- steam

// WatchSteam calls f with HKCU\Software\Valve\Steam\RunningAppID now and on
// every change, using RegNotifyChangeKeyValue (event-driven).
// [V] https://learn.microsoft.com/en-us/windows/win32/api/winreg/nf-winreg-regnotifychangekeyvalue
// [I] The value name is used by community tools; Valve does not document it.
func watchSteam(ctx context.Context, f func(appID uint32)) error {
	k, err := registry.OpenKey(registry.CURRENT_USER, `Software\Valve\Steam`, registry.QUERY_VALUE|registry.NOTIFY)
	if err != nil {
		return fmt.Errorf("steam not installed for this user: %w", err)
	}
	ev, err := windows.CreateEvent(nil, 0, 0, nil)
	if err != nil {
		k.Close()
		return err
	}
	read := func() uint32 {
		v, _, err := k.GetIntegerValue("RunningAppID")
		if err != nil {
			return 0
		}
		return uint32(v)
	}
	last := read()
	f(last)
	go func() {
		defer k.Close()
		defer windows.CloseHandle(ev)
		go func() { <-ctx.Done(); windows.SetEvent(ev) }()
		for {
			if err := windows.RegNotifyChangeKeyValue(windows.Handle(k), false, windows.REG_NOTIFY_CHANGE_LAST_SET, ev, true); err != nil {
				return
			}
			if _, err := windows.WaitForSingleObject(ev, windows.INFINITE); err != nil || ctx.Err() != nil {
				return
			}
			if v := read(); v != last {
				last = v
				f(v)
			}
		}
	}()
	return nil
}

// ---------------------------------------------------------------- games

var (
	user32              = windows.NewLazySystemDLL("user32.dll")
	procSetWinEventHook = user32.NewProc("SetWinEventHook")
	procUnhookWinEvent  = user32.NewProc("UnhookWinEvent")
	procGetMessageW     = user32.NewProc("GetMessageW")
	procPostThreadMsg   = user32.NewProc("PostThreadMessageW")
)

const (
	eventSystemForeground = 0x0003
	wineventOutOfContext  = 0x0000
	wmQuit                = 0x0012
)

// GameWatcher reports listed game exes starting (seen in the foreground)
// and exiting (process handle wait).
// [V] https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-setwineventhook
type GameWatcher struct {
	mu       sync.Mutex
	games    map[string]bool // lower-case exe names
	running  map[string]uint32
	onChange func(exe string, running bool)
	tid      uint32
}

// WatchGames starts the hook on its own OS thread with a message loop.
func watchGames(ctx context.Context, games []string, onChange func(exe string, running bool)) *GameWatcher {
	g := &GameWatcher{games: map[string]bool{}, running: map[string]uint32{}, onChange: onChange}
	g.SetGames(games)
	go g.loop(ctx)
	return g
}

// SetGames replaces the list.
func (g *GameWatcher) SetGames(games []string) {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.games = map[string]bool{}
	for _, n := range games {
		g.games[strings.ToLower(n)] = true
	}
}

func (g *GameWatcher) loop(ctx context.Context) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	g.tid = windows.GetCurrentThreadId()
	cb := windows.NewCallback(func(hook, event uintptr, hwnd windows.HWND, idObject, idChild int32, thread, ms uint32) uintptr {
		g.foreground(hwnd)
		return 0
	})
	h, _, err := procSetWinEventHook.Call(eventSystemForeground, eventSystemForeground, 0, cb, 0, 0, wineventOutOfContext)
	if h == 0 {
		fmt.Fprintln(os.Stderr, "SetWinEventHook:", err)
		return
	}
	defer procUnhookWinEvent.Call(h)
	tid := g.tid
	go func() { <-ctx.Done(); procPostThreadMsg.Call(uintptr(tid), wmQuit, 0, 0) }()
	var msg [48]byte // MSG
	for {
		r, _, _ := procGetMessageW.Call(uintptr(unsafe.Pointer(&msg[0])), 0, 0, 0)
		if int32(r) <= 0 {
			return
		}
	}
}

func (g *GameWatcher) foreground(hwnd windows.HWND) {
	var pid uint32
	if _, err := windows.GetWindowThreadProcessId(hwnd, &pid); err != nil || pid == 0 {
		return
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE|windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return
	}
	buf := make([]uint16, windows.MAX_LONG_PATH)
	n := uint32(len(buf))
	if windows.QueryFullProcessImageName(h, 0, &buf[0], &n) != nil {
		windows.CloseHandle(h)
		return
	}
	exe := strings.ToLower(filepath.Base(windows.UTF16ToString(buf[:n])))
	g.mu.Lock()
	listed := g.games[exe]
	_, already := g.running[exe]
	if listed && !already {
		g.running[exe] = pid
	}
	g.mu.Unlock()
	if !listed || already {
		windows.CloseHandle(h)
		return
	}
	g.onChange(exe, true)
	go func() {
		defer windows.CloseHandle(h)
		windows.WaitForSingleObject(h, windows.INFINITE)
		g.mu.Lock()
		delete(g.running, exe)
		g.mu.Unlock()
		g.onChange(exe, false)
	}()
}

// ---------------------------------------------------------------- power

var (
	powrprof                       = windows.NewLazySystemDLL("powrprof.dll")
	procPowerRegisterSuspendResume = powrprof.NewProc("PowerRegisterSuspendResumeNotification")
	procPowerSettingRegisterNotif  = powrprof.NewProc("PowerSettingRegisterNotification")
)

// Power events (WM_POWERBROADCAST codes).
const (
	pbtAPMSuspend         = 0x4
	pbtAPMResumeSuspend   = 0x7
	pbtAPMResumeAutomatic = 0x12
	pbtPowerSettingChange = 0x8013
	deviceNotifyCallback  = 2
)

// GUIDs for PowerSettingRegisterNotification.
var (
	guidConsoleDisplayState = windows.GUID{Data1: 0x6fe69556, Data2: 0x704a, Data3: 0x47a0, Data4: [8]byte{0x8f, 0x24, 0xc2, 0x8d, 0x93, 0x6f, 0xda, 0x47}}
	guidSessionUserPresence = windows.GUID{Data1: 0x3c0f4548, Data2: 0xc03f, Data3: 0x4c4d, Data4: [8]byte{0xb9, 0xf2, 0x23, 0x7e, 0xde, 0x68, 0x63, 0x76}}
)

type deviceNotifySubscribeParameters struct {
	callback uintptr
	context  uintptr
}

type powerBroadcastSetting struct {
	PowerSetting windows.GUID
	DataLength   uint32
	Data         [1]byte
}

// keep holds callback parameter blocks for the process lifetime.
var keep []any

// powerSubscribe reports suspend and resume without a window.
// [V] https://learn.microsoft.com/en-us/windows/win32/api/powerbase/nf-powerbase-powerregistersuspendresumenotification
func powerSubscribe(onSuspend, onResume func()) error {
	cb := windows.NewCallback(func(ctx, typ uintptr, _ *powerBroadcastSetting) uintptr {
		switch typ {
		case pbtAPMSuspend:
			onSuspend()
		case pbtAPMResumeAutomatic, pbtAPMResumeSuspend:
			onResume()
		}
		return 0
	})
	params := &deviceNotifySubscribeParameters{callback: cb}
	keep = append(keep, params)
	var h uintptr
	r, _, _ := procPowerRegisterSuspendResume.Call(deviceNotifyCallback, uintptr(unsafe.Pointer(params)), uintptr(unsafe.Pointer(&h)))
	if r != 0 {
		return fmt.Errorf("PowerRegisterSuspendResumeNotification: %w", syscall.Errno(r))
	}
	return nil
}

// idleSubscribe reports "user away" when the console display turns off or
// the session user presence is lost, without a window.
// [V] https://learn.microsoft.com/en-us/windows/win32/api/powersetting/nf-powersetting-powersettingregisternotification
// [V] https://learn.microsoft.com/en-us/windows/win32/power/power-setting-guids
// [I] Display off / user not present stands in for "session locked" (Q10);
// WTS lock notifications need a window and can be added to the tray's.
func idleSubscribe(onAway func(away bool)) error {
	var mu sync.Mutex
	displayOff, notPresent := false, false
	cb := windows.NewCallback(func(ctx, typ uintptr, s *powerBroadcastSetting) uintptr {
		if typ != pbtPowerSettingChange || s == nil {
			return 0
		}
		v := s.Data[0]
		mu.Lock()
		switch s.PowerSetting {
		case guidConsoleDisplayState:
			displayOff = v == 0
		case guidSessionUserPresence:
			notPresent = v == 2
		}
		a := displayOff || notPresent
		mu.Unlock()
		onAway(a)
		return 0
	})
	params := &deviceNotifySubscribeParameters{callback: cb}
	keep = append(keep, params)
	for _, g := range []*windows.GUID{&guidConsoleDisplayState, &guidSessionUserPresence} {
		var hh uintptr
		r, _, _ := procPowerSettingRegisterNotif.Call(uintptr(unsafe.Pointer(g)), deviceNotifyCallback, uintptr(unsafe.Pointer(params)), uintptr(unsafe.Pointer(&hh)))
		if r != 0 {
			return fmt.Errorf("PowerSettingRegisterNotification: %w", syscall.Errno(r))
		}
	}
	return nil
}

// ---------------------------------------------------------------- misc

// OpenURL opens a validated web URL or non-executable local path.
func openURL(u string) error {
	if err := ValidateOpenTarget(u); err != nil {
		return err
	}
	verb, _ := windows.UTF16PtrFromString("open")
	file, err := windows.UTF16PtrFromString(u)
	if err != nil {
		return err
	}
	return windows.ShellExecute(0, verb, file, nil, nil, windows.SW_SHOWNORMAL)
}

// ComputerName is the PC name shown on the pairing page.
func computerName() string {
	n, err := os.Hostname()
	if err != nil {
		return "PC"
	}
	return n
}
