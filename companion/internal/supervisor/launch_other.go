//go:build !windows

package supervisor

import (
	"os/exec"

	"github.com/isycat/dittoSPACE/companion/internal/config"
)

// OSLauncher starts processes with os/exec. Development builds only; it does
// not look for running instances.
type OSLauncher struct{}

type execProc struct{ c *exec.Cmd }

func (p execProc) Pid() int    { return p.c.Process.Pid }
func (p execProc) Wait() error { return p.c.Wait() }

// Start implements Launcher.
func (OSLauncher) Start(r config.Runtime) (Process, error) {
	c := exec.Command(r.Exe, r.Args...)
	c.Dir = r.Dir
	if err := c.Start(); err != nil {
		return nil, err
	}
	return execProc{c}, nil
}

// Find implements Launcher.
func (OSLauncher) Find(config.Runtime) (Process, error) { return nil, nil }
