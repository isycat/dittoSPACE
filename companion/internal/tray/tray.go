package tray

import (
	"runtime"
	"strings"
	"sync"
	"time"

	"fyne.io/systray"
)

// Runtime row in the Runtimes submenu.
type Runtime struct {
	ID, Name string
	State    string // running | stopped | off
	Keep     bool
}

// View is everything the tray shows.
type View struct {
	Paired       bool
	Connected    bool
	Device       string
	Version      string
	QuietOn      bool
	QuietReason  string
	QuietAuto    bool
	Paused       bool
	Err          string
	LastWake     string // "10:42 cad-coord"
	Coordinators []string
	Runtimes     []Runtime
	LightTaskbar bool // draw the dark mark variant
}

// Actions are called from menu clicks.
type Actions struct {
	Pair, OpenWeb, OpenLogs, EditGames, Unpair, Quit func()
	QuietOff, QuietOn                                func()
	QuietFor                                         func(time.Duration)
	QuietAuto                                        func(bool)
	Pause                                            func(bool)
	KeepRunning                                      func(id string, on bool)
	StartNow                                         func(id string)
}

// Tray owns the systray menu.
type Tray struct {
	a       Actions
	mu      sync.Mutex
	view    View
	ready   bool
	header  *systray.MenuItem
	last    *systray.MenuItem
	agents  *systray.MenuItem
	pair    *systray.MenuItem
	pause   *systray.MenuItem
	auto    *systray.MenuItem
	unpair  *systray.MenuItem
	rtKeep  map[string]*systray.MenuItem
	rtState map[string]*systray.MenuItem
}

// Run blocks running the tray on the calling goroutine (the main thread).
// runtimes fixes the Runtimes submenu.
func Run(a Actions, runtimes []Runtime, onReady func(*Tray)) {
	t := &Tray{a: a, rtKeep: map[string]*systray.MenuItem{}, rtState: map[string]*systray.MenuItem{}}
	systray.Run(func() { t.build(runtimes); onReady(t) }, func() {})
}

// Quit ends Run.
func Quit() { systray.Quit() }

func click(m *systray.MenuItem, f func()) {
	go func() {
		for range m.ClickedCh {
			if f != nil {
				f()
			}
		}
	}()
}

func (t *Tray) build(runtimes []Runtime) {
	systray.SetTitle("dittoSPACE")
	t.header = systray.AddMenuItem("dittoSPACE", "")
	t.header.Disable()
	t.last = systray.AddMenuItem("No wakes yet", "")
	t.last.Disable()
	t.agents = systray.AddMenuItem("Coordinators handled here", "")
	t.agents.Disable()
	systray.AddSeparator()

	t.pair = systray.AddMenuItem("Pair this PC…", "Sign in and pair this PC with dittoSPACE")
	click(t.pair, t.a.Pair)

	q := systray.AddMenuItem("Quiet mode", "")
	click(q.AddSubMenuItem("Off", ""), t.a.QuietOff)
	click(q.AddSubMenuItem("On until I turn it off", ""), t.a.QuietOn)
	click(q.AddSubMenuItem("On for 1 h", ""), func() { t.a.QuietFor(time.Hour) })
	click(q.AddSubMenuItem("On for 3 h", ""), func() { t.a.QuietFor(3 * time.Hour) })
	t.auto = q.AddSubMenuItemCheckbox("Automatic (Steam games)", "", true)
	click(t.auto, func() { t.a.QuietAuto(!t.auto.Checked()) })
	click(q.AddSubMenuItem("Edit game list…", ""), t.a.EditGames)

	t.pause = systray.AddMenuItemCheckbox("Pause wakes", "Local wakes stop; cloud Claude wakes continue", false)
	click(t.pause, func() { t.a.Pause(!t.pause.Checked()) })

	rts := systray.AddMenuItem("Runtimes", "")
	for _, r := range runtimes {
		id := r.ID
		sub := rts.AddSubMenuItem(r.Name, id)
		st := sub.AddSubMenuItem(r.State, "")
		st.Disable()
		keep := sub.AddSubMenuItemCheckbox("Keep running", "", r.Keep)
		click(keep, func() { t.a.KeepRunning(id, !keep.Checked()) })
		click(sub.AddSubMenuItem("Start now", ""), func() { t.a.StartNow(id) })
		t.rtKeep[id], t.rtState[id] = keep, st
	}
	if len(runtimes) == 0 {
		none := rts.AddSubMenuItem("None configured (edit companion.yaml)", "")
		none.Disable()
	}
	systray.AddSeparator()
	click(systray.AddMenuItem("Open dittoSPACE", ""), t.a.OpenWeb)
	click(systray.AddMenuItem("Open logs", ""), t.a.OpenLogs)
	t.unpair = systray.AddMenuItem("Unpair…", "")
	click(t.unpair, t.a.Unpair)
	click(systray.AddMenuItem("Quit", ""), t.a.Quit)

	t.mu.Lock()
	t.ready = true
	v := t.view
	t.mu.Unlock()
	t.apply(v)
}

// Update redraws the icon, tooltip and menu.
func (t *Tray) Update(v View) {
	t.mu.Lock()
	t.view = v
	ready := t.ready
	t.mu.Unlock()
	if ready {
		t.apply(v)
	}
}

// State picks the icon for a view.
func State(v View) IconState {
	switch {
	case v.Err != "":
		return Error
	case !v.Paired || !v.Connected:
		return Offline
	case v.Paused:
		return Paused
	case v.QuietOn:
		return Quiet
	}
	return Connected
}

// Tooltip renders e.g.
// "dittoSPACE · connected · quiet: steam · last wake 10:42 cad-coord".
func Tooltip(v View) string {
	parts := []string{"dittoSPACE"}
	switch {
	case !v.Paired:
		parts = append(parts, "not paired")
	case v.Connected:
		parts = append(parts, "connected")
	default:
		parts = append(parts, "offline")
	}
	if v.Paused {
		parts = append(parts, "paused")
	}
	if v.QuietOn {
		parts = append(parts, "quiet: "+v.QuietReason)
	}
	if v.Err != "" {
		parts = append(parts, "error, see menu")
	}
	// Windows 11 cuts tray tooltips at about 60 characters, so the tooltip
	// is the state only; details (last wake, the error) are in the menu.
	s := strings.Join(parts, " · ")
	if r := []rune(s); len(r) > 60 {
		s = string(r[:57]) + "..."
	}
	return s
}

// Header is the first menu line, skipping empty parts.
func Header(v View) string {
	status := "offline"
	if v.Connected {
		status = "connected"
	}
	if !v.Paired {
		status = "not paired"
	}
	parts := []string{"dittoSPACE", status}
	if v.Device != "" {
		parts = append(parts, v.Device)
	}
	if v.Version != "" {
		parts = append(parts, "v"+strings.TrimPrefix(v.Version, "v"))
	}
	return strings.Join(parts, " · ")
}

func (t *Tray) apply(v View) {
	theme := DarkSurface
	if v.LightTaskbar {
		theme = LightSurface
	}
	if runtime.GOOS == "windows" {
		systray.SetIcon(ICO(State(v), theme))
	} else {
		systray.SetIcon(PNG(State(v), 32, theme))
	}
	systray.SetTooltip(Tooltip(v))
	t.header.SetTitle(Header(v))
	if v.Err != "" {
		t.last.SetTitle("Error: " + v.Err)
	} else if v.LastWake != "" {
		t.last.SetTitle("Last wake " + v.LastWake)
	}
	if len(v.Coordinators) > 0 {
		t.agents.SetTitle("Coordinators here: " + strings.Join(v.Coordinators, ", "))
	}
	if v.Paired {
		t.pair.Hide()
		t.unpair.Show()
	} else {
		t.pair.Show()
		t.unpair.Hide()
	}
	setCheck(t.pause, v.Paused)
	setCheck(t.auto, v.QuietAuto)
	for _, r := range v.Runtimes {
		if m := t.rtState[r.ID]; m != nil {
			m.SetTitle(r.State)
		}
		if m := t.rtKeep[r.ID]; m != nil {
			setCheck(m, r.Keep)
		}
	}
}

func setCheck(m *systray.MenuItem, on bool) {
	if on {
		m.Check()
	} else {
		m.Uncheck()
	}
}
