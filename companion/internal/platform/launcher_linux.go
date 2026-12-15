//go:build linux

package platform

import (
	"bytes"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"

	"golang.org/x/sys/unix"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
)

// linuxLauncher starts runtimes with os/exec (in their own session, so they
// outlive the companion) and finds running ones through /proc.
type linuxLauncher struct{}

type execProc struct{ c *exec.Cmd }

func (p execProc) Pid() int    { return p.c.Process.Pid }
func (p execProc) Wait() error { return p.c.Wait() }

func (linuxLauncher) Start(r config.Runtime) (supervisor.Process, error) {
	c := exec.Command(r.Exe, r.Args...)
	c.Dir = r.Dir
	c.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	if err := c.Start(); err != nil {
		return nil, err
	}
	return execProc{c}, nil
}

// pidfdProc waits on a process we did not start, through a pidfd, which
// becomes readable when the process exits (no polling loop).
// [V] https://man7.org/linux/man-pages/man2/pidfd_open.2.html
type pidfdProc struct {
	pid int
	fd  int
}

func (p pidfdProc) Pid() int { return p.pid }

func (p pidfdProc) Wait() error {
	defer unix.Close(p.fd)
	fds := []unix.PollFd{{Fd: int32(p.fd), Events: unix.POLLIN}}
	for {
		_, err := unix.Poll(fds, -1)
		if err == unix.EINTR {
			continue
		}
		return err
	}
}

// Find scans /proc once (at start and resume, never on a timer) for a
// process whose exe is r.Exe and whose command line contains r.Match.
// [V] https://man7.org/linux/man-pages/man5/proc_pid_cmdline.5.html
func (linuxLauncher) Find(r config.Runtime) (supervisor.Process, error) {
	ents, err := os.ReadDir("/proc")
	if err != nil {
		return nil, err
	}
	want := filepath.Clean(r.Exe)
	for _, e := range ents {
		pid, err := strconv.Atoi(e.Name())
		if err != nil || pid == os.Getpid() {
			continue
		}
		exe, err := os.Readlink(filepath.Join("/proc", e.Name(), "exe"))
		if err != nil || exe != want {
			continue
		}
		if r.Match != "" {
			cl, err := os.ReadFile(filepath.Join("/proc", e.Name(), "cmdline"))
			if err != nil || !strings.Contains(string(bytes.ReplaceAll(cl, []byte{0}, []byte{' '})), r.Match) {
				continue
			}
		}
		fd, err := unix.PidfdOpen(pid, 0)
		if err != nil {
			continue
		}
		return pidfdProc{pid: pid, fd: fd}, nil
	}
	return nil, nil
}

// Alive checks /proc for the pid.
func (linuxLauncher) Alive(pid int) bool {
	_, err := os.Stat("/proc/" + strconv.Itoa(pid))
	return pid > 0 && err == nil
}
