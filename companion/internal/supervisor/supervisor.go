// Package supervisor keeps the agent runtimes on this PC running (spec §6.3).
//
// Event-driven: every process it starts or adopts is waited on through its
// process handle (no polling). On exit, a runtime with Keep running on is
// relaunched minimised without focus after a backoff of 5 s, 30 s, 5 min;
// after 3 failures within 10 minutes it gives up and reports it (toast).
// While quiet mode is on, apps marked heavy are not relaunched.
package supervisor

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/config"
)

// Process is a started or adopted process.
type Process interface {
	Pid() int
	// Wait blocks until the process exits.
	Wait() error
}

// Launcher starts and finds processes. The Windows launcher uses
// CreateProcess with SW_SHOWMINNOACTIVE; tests use a fake.
type Launcher interface {
	Start(r config.Runtime) (Process, error)
	// Find returns an already running instance of r, or nil.
	Find(r config.Runtime) (Process, error)
}

// Runtime states published in presence.runtimes.
const (
	StateRunning = "running"
	StateStopped = "stopped"
	StateOff     = "off" // Keep running is off and it is not running
)

// Event kinds.
const (
	EvStarted = "started"
	EvExited  = "exited"
	EvGaveUp  = "gave_up"
	EvFailed  = "start_failed"
	EvSkipped = "skipped_quiet"
	EvAdopted = "adopted"
)

// Event is reported to the app (tray, presence, toasts).
type Event struct {
	Runtime string
	Kind    string
	Err     error
}

// Supervisor manages a fixed set of runtimes.
type Supervisor struct {
	Launcher Launcher
	Quiet    func() bool
	OnEvent  func(Event)
	Log      *slog.Logger
	// Backoff and failure window; zero values use the spec defaults.
	Backoff     []time.Duration
	FailWindow  time.Duration
	MaxFailures int
	After       func(time.Duration) <-chan time.Time

	mu    sync.Mutex
	rts   map[string]*rt
	order []string
}

type rt struct {
	cfg      config.Runtime
	proc     Process
	fails    []time.Time
	gaveUp   bool
	pending  bool // relaunch scheduled
	stopping bool
}

// New builds a supervisor for the configured runtimes.
func New(l Launcher, runtimes []config.Runtime) *Supervisor {
	s := &Supervisor{Launcher: l, rts: map[string]*rt{}}
	for _, r := range runtimes {
		s.rts[r.ID] = &rt{cfg: r}
		s.order = append(s.order, r.ID)
	}
	return s
}

func (s *Supervisor) defaults() {
	if s.Backoff == nil {
		s.Backoff = []time.Duration{5 * time.Second, 30 * time.Second, 5 * time.Minute}
	}
	if s.FailWindow == 0 {
		s.FailWindow = 10 * time.Minute
	}
	if s.MaxFailures == 0 {
		s.MaxFailures = 3
	}
	if s.After == nil {
		s.After = time.After
	}
	if s.Log == nil {
		s.Log = slog.Default()
	}
	if s.Quiet == nil {
		s.Quiet = func() bool { return false }
	}
}

// Start adopts running instances and launches missing Keep-running ones.
// Call it at startup and again after resume from sleep.
func (s *Supervisor) Start(ctx context.Context) {
	s.mu.Lock()
	s.defaults()
	ids := append([]string(nil), s.order...)
	s.mu.Unlock()
	for _, id := range ids {
		s.mu.Lock()
		r := s.rts[id]
		running := r.proc != nil
		s.mu.Unlock()
		if running {
			continue
		}
		if p, err := s.Launcher.Find(r.cfg); err == nil && p != nil {
			s.watch(ctx, id, p, EvAdopted)
			continue
		}
		if r.cfg.KeepRunning {
			s.launch(ctx, id, true)
		}
	}
}

// EnsureRunning starts a runtime for a wake if it is not running (a wake for
// a closed app starts it first). It ignores quiet mode and Keep running.
func (s *Supervisor) EnsureRunning(ctx context.Context, id string) error {
	s.mu.Lock()
	s.defaults()
	r, ok := s.rts[id]
	if !ok {
		s.mu.Unlock()
		return fmt.Errorf("supervisor: unknown runtime %q", id)
	}
	if r.proc != nil {
		s.mu.Unlock()
		return nil
	}
	r.gaveUp = false
	s.mu.Unlock()
	if p, err := s.Launcher.Find(r.cfg); err == nil && p != nil {
		s.watch(ctx, id, p, EvAdopted)
		return nil
	}
	return s.launch(ctx, id, false)
}

// SetKeepRunning toggles Keep running from the tray.
func (s *Supervisor) SetKeepRunning(ctx context.Context, id string, on bool) {
	s.mu.Lock()
	r, ok := s.rts[id]
	if ok {
		r.cfg.KeepRunning = on
		r.gaveUp = false
		r.fails = nil
	}
	start := ok && on && r.proc == nil && !r.pending
	s.mu.Unlock()
	if start {
		_ = s.launch(ctx, id, true)
	}
}

// States returns runtime id -> running/stopped/off for presence.
func (s *Supervisor) States() map[string]string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := map[string]string{}
	for id, r := range s.rts {
		switch {
		case r.proc != nil:
			out[id] = StateRunning
		case r.cfg.KeepRunning:
			out[id] = StateStopped
		default:
			out[id] = StateOff
		}
	}
	return out
}

// Runtimes returns the configured runtimes in order (for the tray menu).
func (s *Supervisor) Runtimes() []config.Runtime {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]config.Runtime, 0, len(s.order))
	for _, id := range s.order {
		out = append(out, s.rts[id].cfg)
	}
	return out
}

func (s *Supervisor) launch(ctx context.Context, id string, respectQuiet bool) error {
	s.mu.Lock()
	r := s.rts[id]
	cfg := r.cfg
	s.mu.Unlock()
	if respectQuiet && cfg.Heavy && s.Quiet() {
		s.emit(Event{Runtime: id, Kind: EvSkipped})
		return nil
	}
	p, err := s.Launcher.Start(cfg)
	if err != nil {
		s.emit(Event{Runtime: id, Kind: EvFailed, Err: err})
		s.failed(ctx, id)
		return err
	}
	s.watch(ctx, id, p, EvStarted)
	return nil
}

func (s *Supervisor) watch(ctx context.Context, id string, p Process, kind string) {
	s.mu.Lock()
	s.rts[id].proc = p
	s.rts[id].pending = false
	s.mu.Unlock()
	s.emit(Event{Runtime: id, Kind: kind})
	go func() {
		err := p.Wait()
		s.mu.Lock()
		r := s.rts[id]
		if r.proc == p {
			r.proc = nil
		}
		s.mu.Unlock()
		s.emit(Event{Runtime: id, Kind: EvExited, Err: err})
		if ctx.Err() == nil {
			s.failed(ctx, id)
		}
	}()
}

// failed records an exit or start failure and schedules a relaunch.
func (s *Supervisor) failed(ctx context.Context, id string) {
	s.mu.Lock()
	r := s.rts[id]
	if !r.cfg.KeepRunning || r.pending || r.gaveUp {
		s.mu.Unlock()
		return
	}
	now := time.Now()
	kept := r.fails[:0]
	for _, t := range r.fails {
		if now.Sub(t) < s.FailWindow {
			kept = append(kept, t)
		}
	}
	r.fails = append(kept, now)
	if len(r.fails) > s.MaxFailures {
		r.gaveUp = true
		s.mu.Unlock()
		s.emit(Event{Runtime: id, Kind: EvGaveUp, Err: errors.New("exited 3 times in 10 minutes")})
		return
	}
	delay := s.Backoff[min(len(r.fails)-1, len(s.Backoff)-1)]
	r.pending = true
	s.mu.Unlock()
	go func() {
		select {
		case <-ctx.Done():
			return
		case <-s.After(delay):
		}
		s.mu.Lock()
		r.pending = false
		skip := r.proc != nil || !r.cfg.KeepRunning
		s.mu.Unlock()
		if !skip {
			_ = s.launch(ctx, id, true)
		}
	}()
}

func (s *Supervisor) emit(e Event) {
	if e.Err != nil {
		s.Log.Info("runtime", "id", e.Runtime, "event", e.Kind, "err", e.Err)
	} else {
		s.Log.Info("runtime", "id", e.Runtime, "event", e.Kind)
	}
	if s.OnEvent != nil {
		s.OnEvent(e)
	}
}
