package codex

import (
	"context"
	"log/slog"
	"os/exec"
	"time"
)

// Process is a running Codex app-server connection with its client.
type Process struct {
	*Client
	// Shared is true when the connection goes to an app-server that was
	// already running (the Codex desktop app's own), so wakes land in the
	// session that owns the thread and show up there live.
	Shared bool
	cmd    *exec.Cmd
}

// Start connects to Codex. It first tries `<exe> app-server proxy`, which
// relays to the control socket of an app-server that is already running
// (the Codex desktop app's). With none running, it starts its own
// `<exe> app-server`.
func Start(ctx context.Context, exe, version string, log *slog.Logger, hide func(*exec.Cmd)) (*Process, error) {
	if exe == "" {
		exe = "codex"
	}
	pctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	p, perr := start(pctx, exe, version, log, hide, "app-server", "proxy")
	cancel()
	if perr == nil {
		p.Shared = true
		p.Client.Shared = true
		log.Info("codex: connected to the running Codex app's server")
		return p, nil
	}
	log.Info("codex: no running Codex app server; starting our own", "proxy_err", perr)
	return start(ctx, exe, version, log, hide, "app-server")
}

func start(ctx context.Context, exe, version string, log *slog.Logger, hide func(*exec.Cmd), args ...string) (*Process, error) {
	cmd := exec.Command(exe, args...)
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
