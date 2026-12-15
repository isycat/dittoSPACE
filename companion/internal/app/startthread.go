package app

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/antigravity"
	"github.com/isycat/dittoSPACE/companion/internal/codex"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
)

// startThread starts a new primary thread for a new coordinator (spec
// §5.8; @all-runtimes when a runtime has no coordinator for the project).
// The first message comes from the server and ends with the "dittospace own
// <project>" line, so the new thread registers itself. It returns the new
// thread or conversation id for the ack.
func (a *App) startThread(ctx context.Context, d deliveries.Delivery) (string, error) {
	a.mu.Lock()
	paused := a.paused
	a.mu.Unlock()
	if paused {
		return "", errors.New("device_paused")
	}
	if d.Cmd == "" {
		return "", errors.New("start-thread: no first message")
	}
	switch d.Kind {
	case "codex":
		cfgPath := a.cfg.Codex.ConfigPath
		if cfgPath == "" {
			p, err := a.os.Paths.CodexConfig()
			if err != nil {
				return "", err
			}
			cfgPath = p
		}
		dir, err := codex.ProjectDir(cfgPath, d.RuntimeProject)
		if err != nil {
			return "", err
		}
		if err := a.ensureCodex(ctx); err != nil {
			return "", fmt.Errorf("runtime_not_ready: %w", err)
		}
		a.mu.Lock()
		p := a.codexProc
		a.mu.Unlock()
		wctx, cancel := context.WithTimeout(ctx, 2*time.Minute)
		defer cancel()
		id, err := p.Wake(wctx, "", d.Cmd, d.WakeID, codex.ThreadOptions{Cwd: dir, ApprovalPolicy: a.cfg.Codex.ApprovalPolicy})
		if err == nil {
			a.Log.Info("codex: new thread", "thread", id, "cwd", dir, "wake", d.WakeID)
		}
		return id, err
	case "antigravity":
		if err := a.sup.EnsureRunning(ctx, RuntimeAntigravity); err != nil {
			a.Log.Info("antigravity not started by the tray", "err", err)
		}
		s := antigravity.Sender{AgentAPI: a.cfg.Antigravity.AgentAPI, Home: userHome(), Alive: a.os.Launcher.Alive}
		id, err := s.NewConversation(ctx, d.RuntimeProject, d.Title, d.Cmd)
		if err == nil {
			a.Log.Info("antigravity: new conversation", "conversation", id, "project", d.RuntimeProject, "wake", d.WakeID)
		}
		return id, err
	}
	return "", fmt.Errorf("start-thread: unknown runtime kind %q", d.Kind)
}
