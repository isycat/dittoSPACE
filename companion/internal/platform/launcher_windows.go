//go:build windows

package platform

import (
	"errors"
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
)

// winLauncher starts apps minimised without taking focus and finds running
// instances by exe path and command line.
type winLauncher struct{}

type winProc struct {
	h   windows.Handle
	pid int
}

func (p *winProc) Pid() int { return p.pid }

// Wait blocks on the process handle (event-driven, no polling).
func (p *winProc) Wait() error {
	defer windows.CloseHandle(p.h)
	ev, err := windows.WaitForSingleObject(p.h, windows.INFINITE)
	if err != nil {
		return err
	}
	if ev != windows.WAIT_OBJECT_0 {
		return errors.New("supervisor: unexpected wait result")
	}
	var code uint32
	if err := windows.GetExitCodeProcess(p.h, &code); err == nil && code != 0 {
		return syscall.Errno(code)
	}
	return nil
}

// Start launches r like its shortcut, minimised and not activated
// (STARTF_USESHOWWINDOW + SW_SHOWMINNOACTIVE). Some apps ignore the show
// flag [I: tested per app on the owner's PC].
// [V] https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-startupinfow
func (winLauncher) Start(r config.Runtime) (supervisor.Process, error) {
	cmdline := windows.ComposeCommandLine(append([]string{r.Exe}, r.Args...))
	cl, err := windows.UTF16PtrFromString(cmdline)
	if err != nil {
		return nil, err
	}
	var dir *uint16
	if r.Dir != "" {
		if dir, err = windows.UTF16PtrFromString(r.Dir); err != nil {
			return nil, err
		}
	}
	si := &windows.StartupInfo{Flags: windows.STARTF_USESHOWWINDOW, ShowWindow: windows.SW_SHOWMINNOACTIVE}
	si.Cb = uint32(unsafe.Sizeof(*si))
	var pi windows.ProcessInformation
	// CREATE_NEW_PROCESS_GROUP so a console Ctrl+C to us never reaches it.
	err = windows.CreateProcess(nil, cl, nil, nil, false, windows.CREATE_NEW_PROCESS_GROUP|windows.CREATE_UNICODE_ENVIRONMENT, nil, dir, si, &pi)
	if err != nil {
		return nil, err
	}
	windows.CloseHandle(pi.Thread)
	return &winProc{h: pi.Process, pid: int(pi.ProcessId)}, nil
}

// Find returns the first running process whose image path equals r.Exe and,
// if r.Match is set, whose command line contains r.Match. Called only at
// start and resume, never on a timer.
func (winLauncher) Find(r config.Runtime) (supervisor.Process, error) {
	snap, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil, err
	}
	defer windows.CloseHandle(snap)
	var e windows.ProcessEntry32
	e.Size = uint32(unsafe.Sizeof(e))
	want := strings.ToLower(filepath.Base(r.Exe))
	for err = windows.Process32First(snap, &e); err == nil; err = windows.Process32Next(snap, &e) {
		if strings.ToLower(windows.UTF16ToString(e.ExeFile[:])) != want {
			continue
		}
		h, err := windows.OpenProcess(windows.SYNCHRONIZE|windows.PROCESS_QUERY_LIMITED_INFORMATION, false, e.ProcessID)
		if err != nil {
			continue
		}
		if ok := matches(h, r); ok {
			return &winProc{h: h, pid: int(e.ProcessID)}, nil
		}
		windows.CloseHandle(h)
	}
	return nil, nil
}

func matches(h windows.Handle, r config.Runtime) bool {
	buf := make([]uint16, windows.MAX_LONG_PATH)
	n := uint32(len(buf))
	if err := windows.QueryFullProcessImageName(h, 0, &buf[0], &n); err != nil {
		return false
	}
	if !strings.EqualFold(windows.UTF16ToString(buf[:n]), filepath.Clean(r.Exe)) {
		return false
	}
	if r.Match == "" {
		return true
	}
	cl, err := commandLine(h)
	return err == nil && strings.Contains(cl, r.Match)
}

// commandLine reads another process's command line with
// NtQueryInformationProcess(ProcessCommandLineInformation = 60), available
// from Windows 8.1 and needing only PROCESS_QUERY_LIMITED_INFORMATION.
// [I: the info class is documented in the Windows SDK headers (winternl.h
// PROCESSINFOCLASS), not on learn.microsoft.com; check on the owner's PC.]
func commandLine(h windows.Handle) (string, error) {
	const processCommandLineInformation = 60
	size := uint32(4096)
	for i := 0; i < 4; i++ {
		buf := make([]byte, size)
		var ret uint32
		err := windows.NtQueryInformationProcess(h, processCommandLineInformation, unsafe.Pointer(&buf[0]), size, &ret)
		if err == nil {
			us := (*windows.NTUnicodeString)(unsafe.Pointer(&buf[0]))
			return us.String(), nil
		}
		if ret <= size {
			return "", err
		}
		size = ret
	}
	return "", errors.New("supervisor: command line too long")
}

// Alive opens the process with query rights and checks it has not exited.
func (winLauncher) Alive(pid int) bool {
	if pid <= 0 {
		return false
	}
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, uint32(pid))
	if err != nil {
		return false
	}
	defer windows.CloseHandle(h)
	var code uint32
	if windows.GetExitCodeProcess(h, &code) != nil {
		return false
	}
	return code == 259 // STILL_ACTIVE
}
