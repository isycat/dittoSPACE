package app

import (
	"context"
	"errors"
	"os/exec"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/connect"
	"github.com/isycat/dittoSPACE/companion/internal/pairing"
	"github.com/isycat/dittoSPACE/companion/internal/update"
)

// selfUpdateLoop checks once, shortly after start, for a release published
// while this PC was off. After that there is no timer: the server pushes an
// "update" control when a release is published (updateNow).
func (a *App) selfUpdateLoop(ctx context.Context) {
	update.Cleanup(a.Exe)
	select {
	case <-ctx.Done():
		return
	case <-time.After(30 * time.Second): // let start-up settle first
	}
	a.updateNow(ctx)
}

// updateNow checks for and installs a newer release with nothing to click.
func (a *App) updateNow(ctx context.Context) {
	switch _, err := a.checkUpdate(ctx); {
	case errors.Is(err, update.ErrNoUpdate):
		a.Log.Info("self-update: up to date")
	case err != nil:
		a.Log.Warn("self-update", "err", err)
	}
}

// updateClient pins the server's release key the first time it sees one.
// An unpaired companion never fetches or installs updates, so an aborted
// pairing link cannot trigger code execution.
func (a *App) updateClient(ctx context.Context) (*update.Client, error) {
	a.mu.Lock()
	backend, key := a.cfg.Backend, a.cfg.UpdateKey
	paired := a.cfg.Device != "" && a.creds.RefreshToken != ""
	a.mu.Unlock()
	if !paired || backend == "" {
		return nil, errors.New("not paired")
	}
	backend, err := pairing.NormalizeBackend(backend)
	if err != nil {
		return nil, err
	}
	if update.PinnedPublicKey != "" {
		return update.New(backend, update.PinnedPublicKey)
	}
	if key == "" {
		c, err := pairing.Discover(ctx, nil, backend)
		if err != nil {
			return nil, err
		}
		if c.UpdateKey == "" {
			return nil, errors.New("this dittoSPACE server has no updates set up")
		}
		a.mu.Lock()
		a.cfg.UpdateKey, key = c.UpdateKey, c.UpdateKey
		err = config.Save(a.CfgPath, a.cfg)
		a.mu.Unlock()
		if err != nil {
			return nil, err
		}
		a.Log.Info("self-update: pinned the server's release key")
	}
	return update.New(backend, key)
}

// checkUpdate installs a newer release if there is one and restarts into
// it. It returns update.ErrNoUpdate when this is the latest.
func (a *App) checkUpdate(ctx context.Context) (string, error) {
	c, err := a.updateClient(ctx)
	if err != nil {
		return "", err
	}
	m, err := c.Check(ctx, update.CurrentBuild())
	if err != nil {
		return "", err
	}
	a.Log.Info("self-update: downloading", "version", m.Version, "build", m.Build)
	tmp, err := c.Download(ctx, m, a.Exe)
	if err != nil {
		return "", err
	}
	if err := update.Swap(a.Exe, tmp); err != nil {
		return "", err
	}
	a.waitCodexTurns(ctx)
	a.Log.Info("self-update: restarting", "version", m.Version, "build", m.Build)
	return m.Version, a.restart("--after-update")
}

// restart starts this exe again and quits; the new process waits for this
// one to let go of the single-instance lock.
func (a *App) restart(flag string) error {
	cmd := exec.Command(a.Exe, flag)
	if err := cmd.Start(); err != nil {
		return err
	}
	_ = cmd.Process.Release()
	a.quit()
	return nil
}

// checkUpdateNow is the tray's "Check for updates".
func (a *App) checkUpdateNow() {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	v, err := a.checkUpdate(ctx)
	switch {
	case errors.Is(err, update.ErrNoUpdate):
		a.toast("dittoSPACE", "You have the latest version ("+a.Version+").")
	case err != nil:
		a.Log.Warn("self-update", "err", err)
		a.toast("dittoSPACE", "Couldn't check for updates: "+err.Error())
	default:
		a.Log.Info("self-update: installed", "version", v)
	}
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

// waitCodexTurns holds a restart while a turn runs in the tray's own Codex
// (a thread it started): restarting would cut it off. At most 15 minutes.
func (a *App) waitCodexTurns(ctx context.Context) {
	deadline := time.Now().Add(15 * time.Minute)
	logged := false
	for time.Now().Before(deadline) {
		a.mu.Lock()
		p := a.codexProc
		a.mu.Unlock()
		if p == nil || !p.BusyWithOurs() {
			return
		}
		if !logged {
			a.Log.Info("self-update: waiting for a running Codex turn to finish")
			logged = true
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
	}
}
