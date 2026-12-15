//go:build !windows

package winsys

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
)

// Development stand-ins so the companion builds and its logic can be tested
// on Linux. Single instance uses a lock file and a unix socket in the
// user's runtime dir; the Windows-only watchers do nothing.

type Instance struct {
	lock *os.File
	ln   net.Listener
}

func sockPath() string {
	d := os.Getenv("XDG_RUNTIME_DIR")
	if d == "" {
		d = os.TempDir()
	}
	return filepath.Join(d, "dittospace-companion.sock")
}

func Acquire() (*Instance, error) {
	f, err := os.OpenFile(sockPath()+".lock", os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, ErrRunning
	}
	return &Instance{lock: f}, nil
}

func (in *Instance) Listen(handle func(line string)) error {
	_ = os.Remove(sockPath())
	ln, err := net.Listen("unix", sockPath())
	if err != nil {
		return err
	}
	_ = os.Chmod(sockPath(), 0o600)
	in.ln = ln
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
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

func (in *Instance) Close() {
	if in.ln != nil {
		in.ln.Close()
	}
	in.lock.Close()
}

func Handoff(line string) error {
	c, err := net.Dial("unix", sockPath())
	if err != nil {
		return err
	}
	defer c.Close()
	_, err = io.WriteString(c, line+"\n")
	return err
}

func RegisterURIScheme(string) error  { return nil }
func SetAutostart(string, bool) error { return nil }

func WatchSteam(context.Context, func(uint32)) error {
	return errors.New("steam watch is Windows only")
}

type GameWatcher struct{}

func WatchGames(context.Context, []string, func(string, bool)) *GameWatcher { return &GameWatcher{} }
func (*GameWatcher) SetGames([]string)                                      {}

func PowerEvents(func(), func(), func(bool)) error { return nil }

func OpenURL(u string) error { return exec.Command("xdg-open", u).Start() }

func ComputerName() string {
	n, err := os.Hostname()
	if err != nil {
		return "PC"
	}
	return n
}
