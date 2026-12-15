//go:build unix

package platform

import (
	"bufio"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// Single instance on Linux and other unix systems: an flock'ed lock file and
// a unix socket (mode 0600) in ~/.dittospace/run (0700).

type unixInstance struct {
	lock *os.File
	ln   net.Listener
}

// sockPath is ~/.dittospace/run/companion.sock (spec §6.6). The run folder
// is 0700, so only this user can reach the socket.
func sockPath() string {
	d, err := DataDir()
	if err != nil {
		d = os.TempDir()
	}
	d = filepath.Join(d, "run")
	_ = os.MkdirAll(d, 0o700)
	return filepath.Join(d, "companion.sock")
}

func acquire() (Instance, error) {
	f, err := os.OpenFile(sockPath()+".lock", os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, ErrRunning
	}
	return &unixInstance{lock: f}, nil
}

func (in *unixInstance) Listen(handle func(line string)) error {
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

func (in *unixInstance) Close() {
	if in.ln != nil {
		in.ln.Close()
	}
	in.lock.Close()
}

func handoff(line string) error {
	c, err := net.Dial("unix", sockPath())
	if err != nil {
		return err
	}
	defer c.Close()
	_, err = io.WriteString(c, line+"\n")
	return err
}
