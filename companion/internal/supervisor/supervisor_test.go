package supervisor

import (
	"context"
	"sync"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/config"
)

type fakeProc struct {
	pid  int
	done chan struct{}
}

func (p *fakeProc) Pid() int    { return p.pid }
func (p *fakeProc) Wait() error { <-p.done; return nil }
func (p *fakeProc) kill()       { close(p.done) }

type fakeLauncher struct {
	mu       sync.Mutex
	started  []*fakeProc
	existing map[string]*fakeProc
	notify   chan *fakeProc
}

func (l *fakeLauncher) Start(r config.Runtime) (Process, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	p := &fakeProc{pid: len(l.started) + 100, done: make(chan struct{})}
	l.started = append(l.started, p)
	if l.notify != nil {
		l.notify <- p
	}
	return p, nil
}

func (l *fakeLauncher) Find(r config.Runtime) (Process, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if p, ok := l.existing[r.ID]; ok {
		delete(l.existing, r.ID)
		return p, nil
	}
	return nil, nil
}

func newSup(l *fakeLauncher, quiet *bool, rts ...config.Runtime) (*Supervisor, chan Event) {
	ev := make(chan Event, 100)
	s := New(l, rts)
	s.Backoff = []time.Duration{time.Millisecond}
	s.Quiet = func() bool { return *quiet }
	s.OnEvent = func(e Event) { ev <- e }
	return s, ev
}

func waitKind(t *testing.T, ev chan Event, kind string) Event {
	t.Helper()
	for {
		select {
		case e := <-ev:
			if e.Kind == kind {
				return e
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("no %s event", kind)
		}
	}
}

func TestRelaunchAndGiveUp(t *testing.T) {
	l := &fakeLauncher{notify: make(chan *fakeProc, 10)}
	q := false
	s, ev := newSup(l, &q, config.Runtime{ID: "codex-local", Exe: "codex", KeepRunning: true})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s.Start(ctx)
	p := <-l.notify
	if s.States()["codex-local"] != StateRunning {
		t.Fatal("not running")
	}
	for i := 0; i < 3; i++ {
		p.kill()
		p = <-l.notify // relaunched
	}
	p.kill()
	waitKind(t, ev, EvGaveUp)
	if s.States()["codex-local"] != StateStopped {
		t.Fatalf("state %v", s.States())
	}
}

func TestHeavyNotRelaunchedWhileQuiet(t *testing.T) {
	l := &fakeLauncher{notify: make(chan *fakeProc, 10)}
	q := false
	s, ev := newSup(l, &q, config.Runtime{ID: "antigravity", Exe: "ag", KeepRunning: true, Heavy: true})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s.Start(ctx)
	p := <-l.notify
	q = true
	p.kill()
	waitKind(t, ev, EvSkipped)
	// A wake still starts it.
	if err := s.EnsureRunning(ctx, "antigravity"); err != nil {
		t.Fatal(err)
	}
	<-l.notify
	if s.States()["antigravity"] != StateRunning {
		t.Fatal("wake did not start heavy app in quiet mode")
	}
}

func TestAdoptExisting(t *testing.T) {
	existing := &fakeProc{pid: 7, done: make(chan struct{})}
	l := &fakeLauncher{existing: map[string]*fakeProc{"claude-1": existing}, notify: make(chan *fakeProc, 10)}
	q := false
	s, ev := newSup(l, &q, config.Runtime{ID: "claude-1", Exe: "claude", KeepRunning: true})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	s.Start(ctx)
	waitKind(t, ev, EvAdopted)
	if len(l.started) != 0 {
		t.Fatal("should adopt, not start")
	}
	existing.kill()
	<-l.notify // relaunched after exit
}

func TestKeepRunningOffDoesNotStart(t *testing.T) {
	l := &fakeLauncher{}
	q := false
	s, _ := newSup(l, &q, config.Runtime{ID: "claude-2", Exe: "claude"})
	s.Start(context.Background())
	if len(l.started) != 0 || s.States()["claude-2"] != StateOff {
		t.Fatalf("started=%d states=%v", len(l.started), s.States())
	}
}
