package popup

// Demo is the mockup's own content (docs/mockups/companion.html), used to
// judge the look and in tests.
func Demo() (*Menu, map[string]*Menu) {
	t, f := true, false
	main := &Menu{ID: "main", Width: 308, Rows: []Row{
		{Kind: Header, Label: "dittoSPACE", Status: "Connected · DESKTOP-ERIN", StatusColor: Green, Badge: BadgeQuiet},
		{Kind: Sep},
		{Icon: "robot", Label: "code-coord", Mono: true, Right: "Codex · idle"},
		{Icon: "robot", Label: "d3d-coord", Mono: true, Right: "Antigravity · paused", RColor: Red},
		{Kind: Sep},
		{ID: "quiet", Icon: "bedtime-f", Label: "Quiet mode", Right: "On · Factorio ›", Sub: "quiet"},
		{ID: "pause", Icon: "pause", Label: "Pause local wakes"},
		{ID: "apps", Icon: "computer", Label: "Apps", Right: "›", Sub: "apps"},
		{Kind: Sep},
		{ID: "open", Icon: "open_in_new", Label: "Open dittoSPACE"},
		{ID: "logs", Label: "Open logs"},
		{ID: "unpair", Label: "Unpair…"},
		{ID: "quit", Label: "Quit"},
	}}
	quiet := &Menu{ID: "quiet", Width: 280, Rows: []Row{
		{ID: "quiet:off", Check: &f, Label: "Off"},
		{ID: "quiet:on", Check: &f, Label: "On until I turn it off"},
		{ID: "quiet:1h", Check: &f, Label: "On for 1 hour"},
		{ID: "quiet:3h", Check: &f, Label: "On for 3 hours"},
		{Kind: Sep},
		{ID: "auto:steam", Check: &t, Label: "When a Steam game runs", Right: "Active", On: true},
		{ID: "auto:games", Check: &t, Label: "When my listed games run"},
		{ID: "games:edit", Check: &f, Label: "Edit game list…"},
	}}
	apps := &Menu{ID: "apps", Width: 280, Rows: []Row{
		{ID: "app:claude-1", Dot: Green, Label: "Claude 1", Right: "✓ Keep running"},
		{ID: "app:claude-2", Dot: Grey, Label: "Claude 2", Right: "Start"},
		{ID: "app:codex", Dot: Green, Label: "Codex", Right: "✓ Keep running"},
		{ID: "app:antigravity", Dot: Green, Label: "Antigravity", Right: "✓ Keep running"},
	}}
	return main, map[string]*Menu{"quiet": quiet, "apps": apps}
}
