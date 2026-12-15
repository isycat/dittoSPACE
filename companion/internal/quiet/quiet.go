// Package quiet is the quiet-mode state machine (spec §6.4).
//
// Inputs are events, never polling: manual toggles (tray or web control
// delivery), Steam's RunningAppID changes, a listed game starting or exiting,
// and the session going idle (locked or display off). Time only enters
// through one-shot timers (cooldown, "on for 1 h", AFK threshold).
//
// Rules:
//   - Manual on (indefinite or until a time) wins over everything.
//   - Otherwise a running Steam game or listed game turns quiet on.
//   - When the last game closes, quiet stays on for Cooldown (default 10 min).
//   - Long AFK (idle for AFKAfter, default 30 min, Q10) lifts automatic quiet
//     and timed manual quiet. "On until I turn it off" is kept, because the
//     owner chose it explicitly. [Assumption: plan says AFK lifting is "to
//     confirm".] Coming back clears the AFK lift.
package quiet

import (
	"sync"
	"time"
)

// Reasons shown in the tray and in presence.quiet.reason.
const (
	ReasonManual   = "manual"
	ReasonWeb      = "web"
	ReasonSteam    = "steam"
	ReasonGame     = "game"
	ReasonCooldown = "cooldown"
)

// State is the published quiet state.
type State struct {
	On     bool
	Reason string
	Detail string // e.g. game name or Steam app id
	Since  time.Time
	Until  time.Time // zero if open-ended
}

// Clock lets tests drive time.
type Clock interface {
	Now() time.Time
	AfterFunc(d time.Duration, f func()) Timer
}

// Timer is the part of *time.Timer we need.
type Timer interface{ Stop() bool }

type realClock struct{}

func (realClock) Now() time.Time                            { return time.Now() }
func (realClock) AfterFunc(d time.Duration, f func()) Timer { return time.AfterFunc(d, f) }

// RealClock is the wall clock.
var RealClock Clock = realClock{}

// Machine holds the inputs and publishes State on every change.
type Machine struct {
	Cooldown time.Duration
	AFKAfter time.Duration
	Clock    Clock
	OnChange func(State)

	mu           sync.Mutex
	manual       bool
	manualSource string
	manualUntil  time.Time // zero = until turned off
	steamApp     uint32
	games        map[string]bool
	lastGame     string
	cooldownEnd  time.Time
	idleSince    time.Time
	afkLifted    bool
	dismissed    bool // owner turned automatic quiet off until the next game starts
	timers       map[string]Timer
	cur          State
}

// New makes a machine with the given settings.
func New(cooldown, afkAfter time.Duration, clock Clock, onChange func(State)) *Machine {
	if clock == nil {
		clock = RealClock
	}
	return &Machine{Cooldown: cooldown, AFKAfter: afkAfter, Clock: clock, OnChange: onChange,
		games: map[string]bool{}, timers: map[string]Timer{}}
}

// State returns the current state.
func (m *Machine) State() State {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.cur
}

// SetManual turns manual quiet on for d (0 = until turned off) or off.
// source is ReasonManual (tray) or ReasonWeb (control delivery).
func (m *Machine) SetManual(on bool, d time.Duration, source string) {
	m.mu.Lock()
	m.manual, m.manualSource = on, source
	m.manualUntil = time.Time{}
	m.stop("manual")
	if on && d > 0 {
		m.manualUntil = m.Clock.Now().Add(d)
		m.timers["manual"] = m.Clock.AfterFunc(d, func() {
			m.mu.Lock()
			m.manual = false
			m.manualUntil = time.Time{}
			m.publish()
		})
	}
	if !on {
		// Manual off also ends a running cooldown: the owner said stop.
		m.cooldownEnd = time.Time{}
		m.stop("cooldown")
	}
	m.publish()
}

// Dismiss turns automatic quiet (game, Steam, cooldown) off until the next
// game starts: the owner's "Turn off" while a game runs. Manual quiet is
// turned off too.
func (m *Machine) Dismiss() {
	m.mu.Lock()
	m.manual, m.manualUntil = false, time.Time{}
	m.stop("manual")
	m.dismissed = true
	m.cooldownEnd = time.Time{}
	m.stop("cooldown")
	m.publish()
}

// SetSteamApp reports HKCU\Software\Valve\Steam\RunningAppID (0 = none).
func (m *Machine) SetSteamApp(id uint32) {
	m.mu.Lock()
	was := m.gameRunning()
	m.steamApp = id
	m.afterGameChange(was)
	m.publish()
}

// SetGame reports that a listed game exe started or exited.
func (m *Machine) SetGame(exe string, running bool) {
	m.mu.Lock()
	was := m.gameRunning()
	if running {
		m.games[exe] = true
		m.lastGame = exe
	} else {
		delete(m.games, exe)
	}
	m.afterGameChange(was)
	m.publish()
}

// SetIdle reports the session going idle (locked or display off) or back.
func (m *Machine) SetIdle(idle bool) {
	m.mu.Lock()
	m.stop("afk")
	if idle {
		m.idleSince = m.Clock.Now()
		if m.AFKAfter > 0 {
			m.timers["afk"] = m.Clock.AfterFunc(m.AFKAfter, func() {
				m.mu.Lock()
				m.afkLifted = true
				if !m.manualUntil.IsZero() {
					m.manual = false
					m.manualUntil = time.Time{}
				}
				m.cooldownEnd = time.Time{}
				m.publish()
			})
		}
	} else {
		m.idleSince = time.Time{}
		m.afkLifted = false
	}
	m.publish()
}

func (m *Machine) gameRunning() bool { return m.steamApp != 0 || len(m.games) > 0 }

// afterGameChange starts the cooldown when the last game closes. Caller
// holds mu.
func (m *Machine) afterGameChange(was bool) {
	now := m.gameRunning()
	if now && !was {
		m.dismissed = false // a new game: automatic quiet applies again
	}
	if now {
		m.cooldownEnd = time.Time{}
		m.stop("cooldown")
		return
	}
	if was && m.Cooldown > 0 {
		m.cooldownEnd = m.Clock.Now().Add(m.Cooldown)
		m.stop("cooldown")
		m.timers["cooldown"] = m.Clock.AfterFunc(m.Cooldown, func() {
			m.mu.Lock()
			m.cooldownEnd = time.Time{}
			m.publish()
		})
	}
}

func (m *Machine) stop(name string) {
	if t, ok := m.timers[name]; ok {
		t.Stop()
		delete(m.timers, name)
	}
}

// publish computes the state, unlocks, and calls OnChange if it changed.
// Caller holds mu; publish releases it.
func (m *Machine) publish() {
	next := m.compute()
	changed := next.On != m.cur.On || next.Reason != m.cur.Reason || next.Detail != m.cur.Detail || !next.Until.Equal(m.cur.Until)
	if changed {
		if next.On && m.cur.On {
			next.Since = m.cur.Since
		} else {
			next.Since = m.Clock.Now()
		}
		m.cur = next
	}
	cb, st := m.OnChange, m.cur
	m.mu.Unlock()
	if changed && cb != nil {
		cb(st)
	}
}

func (m *Machine) compute() State {
	switch {
	case m.manual:
		return State{On: true, Reason: m.manualSource, Until: m.manualUntil}
	case m.afkLifted, m.dismissed:
		return State{}
	case m.steamApp != 0:
		return State{On: true, Reason: ReasonSteam, Detail: itoa(m.steamApp)}
	case len(m.games) > 0:
		name := m.lastGame
		if !m.games[name] {
			for g := range m.games {
				name = g
				break
			}
		}
		return State{On: true, Reason: ReasonGame, Detail: name}
	case !m.cooldownEnd.IsZero():
		return State{On: true, Reason: ReasonCooldown, Until: m.cooldownEnd}
	}
	return State{}
}

func itoa(v uint32) string {
	if v == 0 {
		return "0"
	}
	var b [10]byte
	i := len(b)
	for v > 0 {
		i--
		b[i] = byte('0' + v%10)
		v /= 10
	}
	return string(b[i:])
}
