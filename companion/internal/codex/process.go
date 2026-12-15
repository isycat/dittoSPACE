package codex

import (
	"context"
	"log/slog"
	"os"
	"os/exec"
)

// Process is a running `codex app-server` child with its client.
type Process struct {
	*Client
	cmd *exec.Cmd
}

// Start runs `<exe> app-server` with the dittoSPACE static token only in the
// child's environment (Q9, R34) and performs the handshake.
// tokenEnv is the variable name the Codex MCP config names in
// bearer_token_env_var [V review E1].
func Start(ctx context.Context, exe, tokenEnv, token, version string, log *slog.Logger, hide func(*exec.Cmd)) (*Process, error) {
	if exe == "" {
		exe = "codex"
	}
	cmd := exec.Command(exe, "app-server")
	cmd.Env = append(os.Environ(), tokenEnv+"="+token)
	if hide != nil {
		hide(cmd) // no console window on Windows
	}
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	cmd.Stderr = logWriter{log}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	p := &Process{Client: NewClient(stdout, stdin, log), cmd: cmd}
	if err := p.Initialize(ctx, version); err != nil {
		_ = cmd.Process.Kill()
		return nil, err
	}
	return p, nil
}

// Stop ends the child.
func (p *Process) Stop() error {
	_ = p.cmd.Process.Kill()
	return p.cmd.Wait()
}

type logWriter struct{ l *slog.Logger }

func (w logWriter) Write(b []byte) (int, error) {
	if w.l != nil {
		w.l.Debug("codex stderr", "line", string(b))
	}
	return len(b), nil
}
