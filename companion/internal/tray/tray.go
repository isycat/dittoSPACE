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
	QuietReason  string    // manual, web, steam, game, cooldown
	QuietDetail  string    // game exe or Steam app id
	QuietUntil   time.Time // zero = until turned off
	AutoSteam    bool
	AutoGames    bool
	Paused       bool
	Err          string
	LastWake     string // "10:42 cad-coord"
	Coordinators []Coordinator
	// CoordErr: the coordinator list couldn't be loaded from the server.
	CoordErr     bool
	Runtimes     []Runtime
	LightTaskbar bool // draw the dark mark variant
}

// Coordinator is one row in the menu: a coordinator this PC wakes.
type Coordinator struct {
	Name    string // e.g. code-coord
	Runtime string // e.g. Codex, Antigravity, Claude 2
	Status  string // idle | woken | working | paused | disabled ("" = idle)
}

// NoCoordinators is shown when this PC's apps have no coordinators yet.
const (
	NoCoordinators     = "No coordinators on this PC yet."
	NoCoordinatorsHint = "Add one: /dittospace:own <project>"
	CoordinatorsFailed = "Couldn't load coordinators"
)

// state is what a coordinator row shows on its right.
func (c Coordinator) state(paused bool) string {
	if paused && c.Status != "disabled" {
		return "paused"
	}
	if c.Status == "" {
		return "idle"
	}
	return c.Status
}

// Actions are called from menu clicks.
type Actions struct {
	Pair, ConnectApps, OpenWeb, OpenLogs, EditGames, Unpair, Quit func()
	CheckUpdates, Restart                                         func()
	// Opened runs each time the menu opens (fetch fresh data).
	Opened               func()
	QuietOff, QuietOn    func()
	QuietFor             func(time.Duration)
	AutoSteam, AutoGames func(bool)
	Pause                func(bool)
	KeepRunning          func(id string, on bool)
	StartNow             func(id string)
}

// Tray owns the systray menu.
type Tray struct {
	a       Actions
	pop     Popup
	mu      sync.Mutex
	view    View
	ready   bool
	header  *systray.MenuItem
	status  *systray.MenuItem
	last    *systray.MenuItem
	coords  []*systray.MenuItem
	noCoord *systray.MenuItem
	pair    *systray.MenuItem
	quiet   *systray.MenuItem
	qOff    *systray.MenuItem
	qOn     *systray.MenuItem
	q1, q3  *systray.MenuItem
	steam   *systray.MenuItem
	games   *systray.MenuItem
	pause   *systray.MenuItem
	unpair  *systray.MenuItem
	rtKeep  map[string]*systray.MenuItem
	rtState map[string]*systray.MenuItem
}

// Run blocks running the tray on the calling goroutine (the main thread).
// runtimes fixes the Runtimes submenu.
// pop, when supported, replaces the native menu with the custom popup.
func Run(a Actions, runtimes []Runtime, pop Popup, onReady func(*Tray)) {
	t := &Tray{a: a, rtKeep: map[string]*systray.MenuItem{}, rtState: map[string]*systray.MenuItem{}}
	systray.Run(func() {
		t.build(runtimes)
		if pop != nil && pop.Supported() {
			show := func() {
				t.mu.Lock()
				v := t.view
				t.mu.Unlock()
				main, fly := PopupMenus(v, time.Now())
				_ = pop.Show(main, fly, t.dispatch)
				if a.Opened != nil {
					go a.Opened()
				}
			}
			t.pop = pop
			systray.SetOnTapped(show)
			systray.SetOnSecondaryTapped(show)
		}
		onReady(t)
	}, func() {})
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

// maxCoordRows is how many coordinator rows the menu holds; Win32 tray
// menus built by systray cannot add items later, so rows are made up front
// and hidden until used.
const maxCoordRows = 12

func (t *Tray) build(runtimes []Runtime) {
	systray.SetTitle("dittoSPACE")
	t.header = systray.AddMenuItem("dittoSPACE", "")
	t.header.SetIcon(menuIcon(Connected))
	t.header.Disable()
	t.status = systray.AddMenuItem("Not paired", "")
	t.status.Disable()
	t.last = systray.AddMenuItem("No wakes yet", "")
	t.last.Disable()
	t.last.Hide()
	systray.AddSeparator()

	t.noCoord = systray.AddMenuItem(NoCoordinators, NoCoordinatorsHint)
	t.noCoord.Disable()
	for i := 0; i < maxCoordRows; i++ {
		m := systray.AddMenuItem("", "")
		m.Disable()
		m.Hide()
		t.coords = append(t.coords, m)
	}
	systray.AddSeparator()

	t.pair = systray.AddMenuItem("Pair this PC…", "Pair this PC with your dittoSPACE")
	click(t.pair, t.a.Pair)

	t.quiet = systray.AddMenuItem("Quiet mode", "No local wakes while you game")
	t.qOff = t.quiet.AddSubMenuItemCheckbox("Off", "", false)
	click(t.qOff, t.a.QuietOff)
	t.qOn = t.quiet.AddSubMenuItemCheckbox("On until I turn it off", "", false)
	click(t.qOn, t.a.QuietOn)
	t.q1 = t.quiet.AddSubMenuItemCheckbox("On for 1 hour", "", false)
	click(t.q1, func() { t.a.QuietFor(time.Hour) })
	t.q3 = t.quiet.AddSubMenuItemCheckbox("On for 3 hours", "", false)
	click(t.q3, func() { t.a.QuietFor(3 * time.Hour) })
	t.steam = t.quiet.AddSubMenuItemCheckbox("When a Steam game runs", "", true)
	click(t.steam, func() { t.a.AutoSteam(!t.steam.Checked()) })
	t.games = t.quiet.AddSubMenuItemCheckbox("When my listed games run", "", true)
	click(t.games, func() { t.a.AutoGames(!t.games.Checked()) })
	click(t.quiet.AddSubMenuItem("Edit game list…", ""), t.a.EditGames)

	t.pause = systray.AddMenuItemCheckbox("Pause local wakes", "Local wakes stop; cloud Claude wakes continue", false)
	click(t.pause, func() { t.a.Pause(!t.pause.Checked()) })

	rts := systray.AddMenuItem("Apps", "Apps this PC keeps running")
	click(rts.AddSubMenuItem("Connect apps…", "Set up Claude Code, Codex and Antigravity"), t.a.ConnectApps)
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
	systray.AddSeparator()
	click(systray.AddMenuItem("Open dittoSPACE", ""), t.a.OpenWeb)
	click(systray.AddMenuItem("Open logs", ""), t.a.OpenLogs)
	click(systray.AddMenuItem("Check for updates", ""), t.a.CheckUpdates)
	click(systray.AddMenuItem("Restart", ""), t.a.Restart)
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
	ready, pop := t.ready, t.pop
	t.mu.Unlock()
	if ready {
		t.apply(v)
	}
	if pop != nil {
		main, fly := PopupMenus(v, time.Now())
		pop.Refresh(main, fly)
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

// StatusLine is the line under the header: "● Connected · BABYBUNNY".
func StatusLine(v View) string {
	s := "○ Not paired"
	switch {
	case v.Paired && v.Connected:
		s = "● Connected"
	case v.Paired:
		s = "○ Offline"
	}
	if v.Device != "" {
		s += " · " + strings.TrimPrefix(v.Device, "pc-")
	}
	if v.Version != "" {
		s += "\tv" + strings.TrimPrefix(v.Version, "v")
	}
	return s
}

// CoordRow is "code-coord<TAB>Codex · idle"; Win32 menus right-align the
// text after a tab.
func CoordRow(c Coordinator, paused bool) string {
	state := c.state(paused)
	if c.Runtime == "" {
		return c.Name + "\t" + state
	}
	return c.Name + "\t" + c.Runtime + " · " + state
}

// QuietLabel is what the Quiet mode row shows on its right: "Off",
// "On", "On · Factorio", "On until 15:30".
func QuietLabel(v View, now time.Time) string {
	if !v.QuietOn {
		return "Off"
	}
	switch v.QuietReason {
	case "game":
		if n := gameName(v.QuietDetail); n != "" {
			return "On · " + n
		}
		return "On · game"
	case "steam":
		return "On · Steam game"
	case "cooldown":
		return "On · cooling down"
	}
	if !v.QuietUntil.IsZero() && v.QuietUntil.After(now) {
		return "On until " + v.QuietUntil.Local().Format("15:04")
	}
	return "On"
}

// gameName turns "factorio.exe" into "Factorio".
func gameName(exe string) string {
	n := strings.TrimSuffix(strings.ToLower(exe), ".exe")
	if n == "" {
		return ""
	}
	return strings.ToUpper(n[:1]) + n[1:]
}

func withNote(label string, active bool) string {
	if active {
		return label + "\tActive"
	}
	return label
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
	t.header.SetTitle(mt("dittoSPACE"))
	t.header.SetIcon(menuIcon(State(v)))
	t.status.SetTitle(mt(StatusLine(v)))
	switch {
	case v.Err != "":
		t.last.SetTitle(mt("Error: " + v.Err))
		t.last.Show()
	case v.LastWake != "":
		t.last.SetTitle(mt("Last wake " + v.LastWake))
		t.last.Show()
	default:
		t.last.Hide()
	}
	for i, m := range t.coords {
		if i < len(v.Coordinators) {
			m.SetTitle(mt(CoordRow(v.Coordinators[i], v.Paused)))
			m.Show()
		} else {
			m.Hide()
		}
	}
	if len(v.Coordinators) == 0 {
		if v.CoordErr {
			t.noCoord.SetTitle(CoordinatorsFailed)
		} else {
			t.noCoord.SetTitle(NoCoordinators)
		}
		t.noCoord.Show()
	} else {
		t.noCoord.Hide()
	}
	if v.Paired {
		t.pair.Hide()
		t.unpair.Show()
	} else {
		t.pair.Show()
		t.unpair.Hide()
	}
	t.quiet.SetTitle(mt("Quiet mode\t" + QuietLabel(v, time.Now())))
	manual := v.QuietOn && (v.QuietReason == "manual" || v.QuietReason == "web")
	setCheck(t.qOff, !v.QuietOn)
	setCheck(t.qOn, manual && v.QuietUntil.IsZero())
	setCheck(t.q1, false)
	setCheck(t.q3, false)
	t.steam.SetTitle(mt(withNote("When a Steam game runs", v.QuietOn && v.QuietReason == "steam")))
	t.games.SetTitle(mt(withNote("When my listed games run", v.QuietOn && v.QuietReason == "game")))
	setCheck(t.steam, v.AutoSteam)
	setCheck(t.games, v.AutoGames)
	setCheck(t.pause, v.Paused)
	for _, r := range v.Runtimes {
		if m := t.rtState[r.ID]; m != nil {
			m.SetTitle(mt(r.State))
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

// mt keeps the tab (right-aligned column) in Win32 menus; other desktops
// show a tab literally, so it becomes spaces there.
func mt(s string) string {
	if runtime.GOOS == "windows" {
		return s
	}
	return strings.ReplaceAll(s, "\t", "   ")
}
