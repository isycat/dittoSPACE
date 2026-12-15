package tray

import (
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

// Popup is the custom-drawn tray popup (platform.Popup).
type Popup interface {
	Supported() bool
	Show(main *popup.Menu, flyouts map[string]*popup.Menu, onClick func(id string)) error
	Refresh(main *popup.Menu, flyouts map[string]*popup.Menu)
}

// demoCoordinators fill the coordinator rows while the PC is not paired,
// so the popup can be judged against the mockup (owner, 2026-12-15).
var demoCoordinators = []Coordinator{{Name: "code-coord", Runtime: "Codex"}, {Name: "d3d-coord", Runtime: "Antigravity"}}

// PopupMenus builds the popup from the view, row for row as in
// docs/mockups/companion.html.
func PopupMenus(v View, now time.Time) (*popup.Menu, map[string]*popup.Menu) {
	// The whole header opens dittoSPACE (owner, 2026-12-15).
	hdr := popup.Row{Kind: popup.Header, ID: "open", Label: "dittoSPACE", Badge: badge(v)}
	switch {
	case v.Paired && v.Connected:
		hdr.Status, hdr.StatusColor = "Connected", popup.Green
	case v.Paired:
		hdr.Status, hdr.StatusColor = "Offline", popup.Grey
	default:
		hdr.Status, hdr.StatusColor = "Not paired · demo rows", popup.Grey
	}
	if v.Device != "" {
		hdr.Status += " · " + strings.ToUpper(strings.TrimPrefix(v.Device, "pc-"))
	}
	if v.Err != "" {
		hdr.Status, hdr.StatusColor = "Problem · "+v.Err, popup.Red
	}
	rows := []popup.Row{hdr, {Kind: popup.Sep}}

	coords, paused := v.Coordinators, v.Paused
	if !v.Paired {
		coords = demoCoordinators
		paused = false
	}
	for i, c := range coords {
		if !v.Paired && i == 1 { // demo: show the paused look too
			c.Status = "paused"
		}
		state := c.state(paused)
		var col = popup.Row{}.RColor
		switch state {
		case "paused":
			col = popup.Red
		case "woken", "working":
			col = popup.Green
		case "disabled":
			col = popup.Grey
		}
		right := state
		if c.Runtime != "" {
			right = c.Runtime + " · " + state
		}
		rows = append(rows, popup.Row{Icon: "robot", Label: c.Name, Mono: true, Right: right, RColor: col})
	}
	if len(coords) == 0 && v.CoordErr {
		rows = append(rows, popup.Row{Label: CoordinatorsFailed, RColor: popup.Grey})
	} else if len(coords) == 0 {
		rows = append(rows, popup.Row{Label: NoCoordinators},
			popup.Row{Label: NoCoordinatorsHint})
	}
	rows = append(rows, popup.Row{Kind: popup.Sep})
	if !v.Paired {
		rows = append(rows, popup.Row{ID: "pair", Icon: "open_in_new", Label: "Pair this PC…"})
	}
	rows = append(rows,
		popup.Row{ID: "quiet", Icon: "bedtime-f", Label: "Quiet mode", Right: QuietLabel(v, now) + " ›", Sub: "quiet"},
		popup.Row{ID: "pause", Icon: "pause", Label: pauseLabel(v.Paused)},
		popup.Row{ID: "apps", Icon: "computer", Label: "Apps", Right: "›", Sub: "apps"},
		popup.Row{Kind: popup.Sep},
		popup.Row{ID: "logs", Label: "Open logs"},
		popup.Row{ID: "update", Label: "Check for updates", Right: v.Version},
		popup.Row{ID: "restart", Label: "Restart"},
	)
	if v.Paired {
		rows = append(rows, popup.Row{ID: "unpair", Label: "Unpair…"})
	}
	rows = append(rows, popup.Row{ID: "quit", Label: "Quit"})
	main := &popup.Menu{ID: "main", Width: 308, Rows: rows}

	b := func(on bool) *bool { return &on }
	manual := v.QuietOn && (v.QuietReason == "manual" || v.QuietReason == "web")
	timed := manual && !v.QuietUntil.IsZero()
	quiet := &popup.Menu{ID: "quiet", Width: 280, Rows: []popup.Row{
		{ID: "quiet:off", Check: b(!v.QuietOn), Label: "Off"},
		{ID: "quiet:on", Check: b(manual && !timed), Label: "On until I turn it off"},
		{ID: "quiet:1h", Check: b(false), Label: "On for 1 hour"},
		{ID: "quiet:3h", Check: b(false), Label: "On for 3 hours"},
		{Kind: popup.Sep},
		active(popup.Row{ID: "auto:steam", Check: b(v.AutoSteam), Label: "When a Steam game runs"}, v.QuietOn && v.QuietReason == "steam"),
		active(popup.Row{ID: "auto:games", Check: b(v.AutoGames), Label: "When my listed games run"}, v.QuietOn && v.QuietReason == "game"),
		{ID: "games:edit", Check: b(false), Label: "Edit game list…"},
	}}
	if timed {
		quiet.Rows[1].Right = ""
		quiet.Rows[0].Right = ""
		quiet.Rows[2].Right = "until " + v.QuietUntil.Local().Format("15:04")
	}

	apps := &popup.Menu{ID: "apps", Width: 280}
	if v.Paired {
		apps.Rows = append(apps.Rows, popup.Row{ID: "connect", Icon: "open_in_new", Label: "Connect apps…"})
	}
	var kept []popup.Row
	for _, r := range v.Runtimes {
		row := popup.Row{ID: "app:" + r.ID, Label: r.Name, Dot: popup.Grey, Right: "Start"}
		if r.State == "running" {
			row.Dot = popup.Green
		}
		if r.Keep {
			row.Right = "✓ Keep running"
		}
		kept = append(kept, row)
	}
	if len(kept) > 0 {
		if len(apps.Rows) > 0 {
			apps.Rows = append(apps.Rows, popup.Row{Kind: popup.Sep})
		}
		apps.Rows = append(apps.Rows, kept...)
	}
	if len(apps.Rows) == 0 {
		apps.Rows = append(apps.Rows, popup.Row{Label: "Pair this PC first", RColor: popup.Grey})
	}
	return main, map[string]*popup.Menu{"quiet": quiet, "apps": apps}
}

func active(r popup.Row, on bool) popup.Row {
	if on {
		r.Right, r.On = "Active", true
	}
	return r
}

func pauseLabel(p bool) string {
	if p {
		return "Resume local wakes"
	}
	return "Pause local wakes"
}

func badge(v View) popup.Badge {
	switch State(v) {
	case Error:
		return popup.BadgeProblem
	case Offline:
		if !v.Paired {
			return popup.NoBadge
		}
		return popup.BadgeOffline
	case Paused:
		return popup.BadgePaused
	case Quiet:
		return popup.BadgeQuiet
	}
	return popup.NoBadge
}

// dispatch runs the action for a popup row id.
func (t *Tray) dispatch(id string) {
	a := t.a
	t.mu.Lock()
	v := t.view
	t.mu.Unlock()
	call := func(f func()) {
		if f != nil {
			f()
		}
	}
	switch id {
	case "pair":
		call(a.Pair)
	case "connect":
		call(a.ConnectApps)
	case "pause":
		if a.Pause != nil {
			a.Pause(!v.Paused)
		}
	case "open":
		call(a.OpenWeb)
	case "logs":
		call(a.OpenLogs)
	case "update":
		call(a.CheckUpdates)
	case "restart":
		call(a.Restart)
	case "unpair":
		call(a.Unpair)
	case "quit":
		call(a.Quit)
	case "quiet:off":
		call(a.QuietOff)
	case "quiet:on":
		call(a.QuietOn)
	case "quiet:1h":
		if a.QuietFor != nil {
			a.QuietFor(time.Hour)
		}
	case "quiet:3h":
		if a.QuietFor != nil {
			a.QuietFor(3 * time.Hour)
		}
	case "auto:steam":
		if a.AutoSteam != nil {
			a.AutoSteam(!v.AutoSteam)
		}
	case "auto:games":
		if a.AutoGames != nil {
			a.AutoGames(!v.AutoGames)
		}
	case "games:edit":
		call(a.EditGames)
	default:
		if rt, ok := strings.CutPrefix(id, "app:"); ok {
			for _, r := range v.Runtimes {
				if r.ID != rt {
					continue
				}
				if r.State != "running" && a.StartNow != nil {
					a.StartNow(rt)
				} else if a.KeepRunning != nil {
					a.KeepRunning(rt, !r.Keep)
				}
			}
		}
	}
}
