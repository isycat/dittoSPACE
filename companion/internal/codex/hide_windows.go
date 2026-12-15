//go:build windows

package codex

import (
	"os/exec"
	"syscall"
)

// hideWindow keeps the console child invisible (CREATE_NO_WINDOW).
func hideWindow(c *exec.Cmd) {
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
}
