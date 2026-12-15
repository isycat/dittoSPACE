package app

import (
	"context"
	"errors"
	"os/exec"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/connect"
	"github.com/isycat/dittoSPACE/companion/internal/update"
)

// selfUpdateLoop checks for a newer signed release at start and every six
// hours, and installs it with nothing to click.
func (a *App) selfUpdateLoop(ctx context.Context) {
	update.Cleanup(a.Exe)
	c, err := update.New()
	if err != nil {
		a.Log.Info("self-update off", "err", err)
		return
	}
	t := time.NewTimer(2 * time.Minute) // let start-up settle first
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		if err := a.selfUpdate(ctx, c); err != nil && !errors.Is(err, update.ErrNoUpdate) {
			a.Log.Warn("self-update", "err", err)
		}
		t.Reset(6 * time.Hour)
	}
}

func (a *App) selfUpdate(ctx context.Context, c *update.Client) error {
	m, err := c.Check(ctx, update.CurrentBuild())
	if err != nil {
		return err
	}
	a.Log.Info("self-update: downloading", "version", m.Version, "build", m.Build)
	tmp, err := c.Download(ctx, m, a.Exe)
	if err != nil {
		return err
	}
	if err := update.Swap(a.Exe, tmp); err != nil {
		return err
	}
	cmd := exec.Command(a.Exe, "--after-update")
	if err := cmd.Start(); err != nil {
		return err
	}
	_ = cmd.Process.Release()
	a.Log.Info("self-update: restarting", "version", m.Version)
	a.quit()
	return nil
}

// reapplyApps refreshes the app integration files quietly when this build
// carries different ones than were last set up (after a self-update).
func (a *App) reapplyApps() {
	a.mu.Lock()
	applied, backend, ran := a.cfg.AppliedAssets, a.cfg.Backend, len(a.cfg.ClaudeDirs) > 0
	a.mu.Unlock()
	if backend == "" || (applied == "" && !ran) || applied == connect.AssetsHash(connect.Assets()) {
		return // the first setup is the user's "Connect" press, not ours
	}
	go a.connectApps(true)
}
