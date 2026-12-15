package app

import (
	"context"
	"os"
	"os/signal"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/antigravity"
	"github.com/isycat/dittoSPACE/companion/internal/backend"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/fbauth"
)

// RunSidecar is --antigravity-sidecar mode: started (and restarted) by
// Antigravity, it has its own outbound listener for antigravity-sidecar
// deliveries, using the same device credential (spec §5.4, §6.1).
func (a *App) RunSidecar() error {
	c, err := loadCreds(a.os.Secrets)
	if err != nil {
		return err
	}
	if err := a.discover(); err != nil {
		a.Log.Warn("client config discovery", "err", err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	ts := fbauth.NewTokenSource(a.authClient(), c.RefreshToken, nil)
	be := &backend.Client{Base: a.cfg.Backend, Bearer: func(ctx context.Context) (string, error) {
		t, err := ts.IDToken(ctx)
		return t.IDToken, err
	}}
	fs, err := deliveries.Connect(ctx, a.cfg.Firebase.ProjectID, a.cfg.Firebase.FirestoreEmulator, ts)
	if err != nil {
		return err
	}
	defer fs.Close()
	send := antigravity.Sender{AgentAPI: a.cfg.Antigravity.AgentAPI}
	l := &deliveries.Listener{
		Client: fs, Device: c.Device, Log: a.Log,
		Routes:      []string{deliveries.RouteAntigravity},
		OnAuthError: func(error) { ts.Invalidate() },
		Handler: func(ctx context.Context, d deliveries.Delivery) {
			go func() {
				ack := backend.Ack{WakeID: d.WakeID, Result: "sent"}
				if err := send.Send(ctx, d.Session); err != nil {
					ack.Result, ack.Error = "failed", err.Error()
					a.Log.Warn("antigravity wake failed", "wake", d.WakeID, "err", err)
				}
				actx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
				defer cancel()
				if err := be.Ack(actx, ack); err != nil {
					a.Log.Warn("ack failed", "wake", d.WakeID, "err", err)
				}
			}()
		},
	}
	a.Log.Info("antigravity sidecar listening", "device", c.Device)
	return l.Run(ctx)
}
