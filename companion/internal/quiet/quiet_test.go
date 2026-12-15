package quiet

import (
	"sort"
	"sync"
	"testing"
	"time"
)

type fakeTimer struct {
	at      time.Time
	f       func()
	stopped bool
}

func (t *fakeTimer) Stop() bool { s := !t.stopped; t.stopped = true; return s }

type fakeClock struct {
	mu     sync.Mutex
	now    time.Time
	timers []*fakeTimer
}

func (c *fakeClock) Now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.now }
func (c *fakeClock) AfterFunc(d time.Duration, f func()) Timer {
	c.mu.Lock()
	defer c.mu.Unlock()
	t := &fakeTimer{at: c.now.Add(d), f: f}
	c.timers = append(c.timers, t)
	return t
}

// advance moves time forward and fires due timers in order.
func (c *fakeClock) advance(d time.Duration) {
	c.mu.Lock()
	end := c.now.Add(d)
	c.mu.Unlock()
	for {
		c.mu.Lock()
		sort.Slice(c.timers, func(i, j int) bool { return c.timers[i].at.Before(c.timers[j].at) })
		var next *fakeTimer
		for _, t := range c.timers {
			if !t.stopped && !t.at.After(end) {
				next = t
				break
			}
		}
		if next == nil {
			c.now = end
			c.mu.Unlock()
			return
		}
		next.stopped = true
		c.now = next.at
		c.mu.Unlock()
		next.f()
	}
}

func setup() (*Machine, *fakeClock, *[]State) {
	clk := &fakeClock{now: time.Date(2026, 12, 15, 12, 0, 0, 0, time.UTC)}
	var got []State
	m := New(10*time.Minute, 30*time.Minute, clk, func(s State) { got = append(got, s) })
	return m, clk, &got
}

func TestSteamWithCooldown(t *testing.T) {
	m, clk, got := setup()
	m.SetSteamApp(427520)
	if s := m.State(); !s.On || s.Reason != ReasonSteam || s.Detail != "427520" {
		t.Fatalf("steam: %+v", s)
	}
	m.SetSteamApp(0)
	if s := m.State(); !s.On || s.Reason != ReasonCooldown {
		t.Fatalf("cooldown: %+v", s)
	}
	clk.advance(9 * time.Minute)
	if !m.State().On {
		t.Fatal("cooldown ended early")
	}
	clk.advance(2 * time.Minute)
	if m.State().On {
		t.Fatal("cooldown did not end")
	}
	if len(*got) != 3 {
		t.Fatalf("want 3 changes, got %d: %+v", len(*got), *got)
	}
}

func TestGameRestartDuringCooldown(t *testing.T) {
	m, clk, _ := setup()
	m.SetGame("factorio.exe", true)
	m.SetGame("factorio.exe", false)
	clk.advance(5 * time.Minute)
	m.SetGame("factorio.exe", true)
	clk.advance(20 * time.Minute) // the old cooldown timer must not end quiet
	if s := m.State(); !s.On || s.Reason != ReasonGame {
		t.Fatalf("%+v", s)
	}
}

func TestManualTimedAndOff(t *testing.T) {
	m, clk, _ := setup()
	m.SetManual(true, time.Hour, ReasonManual)
	if s := m.State(); !s.On || s.Until.IsZero() {
		t.Fatalf("%+v", s)
	}
	clk.advance(61 * time.Minute)
	if m.State().On {
		t.Fatal("timed manual quiet did not end")
	}
	m.SetSteamApp(1)
	m.SetManual(true, 0, ReasonWeb)
	if s := m.State(); s.Reason != ReasonWeb {
		t.Fatalf("manual should win: %+v", s)
	}
	m.SetManual(false, 0, ReasonWeb)
	if s := m.State(); s.Reason != ReasonSteam {
		t.Fatalf("steam should show again: %+v", s)
	}
}

func TestAFKLiftsAutomaticButNotIndefiniteManual(t *testing.T) {
	m, clk, _ := setup()
	m.SetSteamApp(1)
	m.SetIdle(true)
	clk.advance(29 * time.Minute)
	if !m.State().On {
		t.Fatal("lifted too early")
	}
	clk.advance(2 * time.Minute)
	if m.State().On {
		t.Fatal("long AFK should lift steam quiet")
	}
	m.SetIdle(false)
	if !m.State().On {
		t.Fatal("back at the PC with the game still running: quiet again")
	}

	m.SetManual(true, 0, ReasonManual)
	m.SetIdle(true)
	clk.advance(31 * time.Minute)
	if !m.State().On {
		t.Fatal("indefinite manual quiet must survive AFK")
	}
}

func TestShortIdleDoesNothing(t *testing.T) {
	m, clk, got := setup()
	m.SetGame("x.exe", true)
	m.SetIdle(true)
	clk.advance(5 * time.Minute)
	m.SetIdle(false)
	clk.advance(time.Hour)
	if !m.State().On || len(*got) != 1 {
		t.Fatalf("%+v %d", m.State(), len(*got))
	}
}

func TestDismissUntilNextGame(t *testing.T) {
	m := New(0, 0, nil, nil)
	m.SetGame("factorio.exe", true)
	if !m.State().On {
		t.Fatal("game should turn quiet on")
	}
	m.Dismiss()
	if m.State().On {
		t.Fatal("dismiss should turn it off while the game runs")
	}
	m.SetGame("factorio.exe", false)
	m.SetGame("factorio.exe", true)
	if !m.State().On {
		t.Fatal("the next game turns quiet on again")
	}
}
