package pairing

import (
	"context"
	"errors"
	"fmt"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// RouteStartThread asks the companion to start a new Codex thread or
// Antigravity conversation that registers as a project's coordinator
// (chat @all-runtimes where the project has no coordinator on a runtime,
// owner 2026-12-15 17:03). The companion acks it like a notice.
const RouteStartThread = "start-thread"

// startPrefix marks start-thread deliveries (acked without in-memory state).
const startPrefix = "w_st_"

// StartThread writes a start-thread delivery for the PC serving runtime.
// kind is "codex" or "antigravity"; runtimeProject names the project as that
// app knows it (Codex project folder, Antigravity project); cmd is the new
// thread's first message. Returns the delivery id.
func (s *Service) StartThread(ctx context.Context, runtime, kind, runtimeProject, title, cmd string) (string, error) {
	if kind != "codex" && kind != "antigravity" {
		return "", fmt.Errorf("runtime kind %q can't start threads", kind)
	}
	var dev string
	s.State.View(func(st *store.State) { dev = st.RuntimeDevices[runtime] })
	if rt, ok := s.Config.Runtime(runtime); ok && rt.Device != "" {
		dev = rt.Device
	}
	if dev == "" {
		return "", errors.New("no paired PC serves this runtime")
	}
	id := startPrefix + hashCode(fmt.Sprint(runtime, runtimeProject, s.now().UnixNano()))[:12]
	err := s.Store.MirrorDelivery(ctx, MirroredDelivery{WakeID: id, Route: RouteStartThread, Runtime: runtime, Device: dev, State: "pending",
		Kind: kind, RuntimeProject: runtimeProject, Title: clipRunes(title, 120), Cmd: cmd, Created: s.now().UTC()})
	if err != nil {
		return "", err
	}
	s.log().Info("start-thread sent", "runtime", runtime, "project", runtimeProject, "device", dev, "wake_id", id)
	return id, nil
}

// ownStart reports whether wakeID is a start-thread delivery sent to device.
func (s *Service) ownStart(ctx context.Context, wakeID, device string) bool {
	if !strings.HasPrefix(wakeID, startPrefix) {
		return false
	}
	d, ok, err := s.Store.GetDelivery(ctx, wakeID)
	return err == nil && ok && d.Route == RouteStartThread && d.Device == device
}
