// Package app wires the companion together: tray, pairing, the delivery
// listener, routes, supervisor, quiet mode and presence (spec §6).
package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/companion/internal/antigravity"
	"github.com/isycat/dittoSPACE/companion/internal/backend"
	"github.com/isycat/dittoSPACE/companion/internal/codex"
	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/connect"
	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/fbauth"
	"github.com/isycat/dittoSPACE/companion/internal/pairing"
	"github.com/isycat/dittoSPACE/companion/internal/platform"
	"github.com/isycat/dittoSPACE/companion/internal/quiet"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
	"github.com/isycat/dittoSPACE/companion/internal/tray"
)

// Runtime ids that the companion pairs (Claude is never paired, R17).
const (
	RuntimeCodex       = "codex-local"
	RuntimeAntigravity = "antigravity"
)

// App is the tray process.
type App struct {
	// AfterUpdate is set when a self-update started this process: it waits
	// for the old version to let go of the single-instance lock.
	AfterUpdate bool
	// Replace asks a running companion to quit so this one takes over.
	Replace bool
	Version string
	Exe     string
	CfgPath string
	Log     *slog.Logger
	LogDir  string

	cfg config.Config
	os  platform.Platform

	mu           sync.Mutex
	ctx          context.Context
	creds        Creds
	ts           *fbauth.TokenSource
	be           *backend.Client
	fs           *firestore.Client
	listener     *deliveries.Listener
	stopListn    context.CancelFunc
	codexProc    *codex.Process
	pending      *pairing.Pending
	paused       bool
	connected    bool
	lastWake     string
	lastErr      string
	coordinators []tray.Coordinator // from the server, with live status
	coordErr     bool               // the last fetch failed
	lastQuiet    quiet.State        // for the "Quiet mode on" card
	cliFound     map[string]string  // CLI name -> found path

	quiet *quiet.Machine
	sup   *supervisor.Supervisor
	tray  *tray.Tray
}

// Load reads config and prepares the app on the given platform
// (platform.Native() in the real binary, fakes in tests).
func Load(p platform.Platform, version, exe string, log *slog.Logger, logDir string) (*App, error) {
	dir, err := p.Paths.ConfigDir()
	if err != nil {
		return nil, err
	}
	a := &App{Version: version, Exe: exe, Log: log, LogDir: logDir, os: p,
		CfgPath: filepath.Join(dir, "companion.yaml")}
	if a.cfg, err = config.Load(a.CfgPath); err != nil {
		return nil, err
	}
	if _, err := os.Stat(a.CfgPath); errors.Is(err, os.ErrNotExist) {
		_ = config.Save(a.CfgPath, a.cfg) // so "Edit game list…" has a file to open
	}
	return a, nil
}

// ---------------------------------------------------------------- tray mode

// RunTray runs the tray process until Quit. args are the command-line
// arguments (a dittospace:// URI when Windows starts us for the scheme).
func (a *App) RunTray(args []string) error {
	inst, err := a.os.Instance.Acquire()
	if a.Replace && errors.Is(err, platform.ErrRunning) {
		_ = a.os.Instance.Handoff("quit") // the running one quits; we take over
	}
	for i := 0; (a.AfterUpdate || a.Replace) && errors.Is(err, platform.ErrRunning) && i < 60; i++ {
		time.Sleep(250 * time.Millisecond) // the old version is still quitting
		inst, err = a.os.Instance.Acquire()
	}
	if errors.Is(err, platform.ErrRunning) {
		line := "show"
		if len(args) > 0 {
			line = args[0]
		}
		return a.os.Instance.Handoff(line)
	}
	if err != nil {
		return err
	}
	defer inst.Close()
	if err := inst.Listen(a.handleLine); err != nil {
		return fmt.Errorf("pipe: %w", err)
	}
	if err := a.os.URIScheme.Register(a.Exe); err != nil {
		a.Log.Warn("register URI scheme", "err", err)
	}
	if err := a.os.Autostart.Set(a.Exe, true); err != nil {
		a.Log.Warn("autostart", "err", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a.init(ctx)

	var rts []tray.Runtime
	for _, r := range a.cfg.Runtimes {
		rts = append(rts, tray.Runtime{ID: r.ID, Name: r.Name, State: "stopped", Keep: r.KeepRunning})
	}
	tray.Run(a.actions(), rts, a.os.Popup, func(t *tray.Tray) {
		a.tray = t
		a.refresh()
		go a.start(ctx, args)
	})
	return nil
}

// init builds the platform-free core (quiet mode, supervisor).
func (a *App) init(ctx context.Context) {
	a.ctx = ctx
	a.quiet = quiet.New(a.cfg.Quiet.Cooldown, a.cfg.Quiet.AFKAfter, nil, func(s quiet.State) {
		a.quietCard(s)
		a.refresh()
		a.postPresence("online")
	})
	a.sup = supervisor.New(a.os.Launcher, a.cfg.Runtimes)
	a.sup.Log = a.Log
	a.sup.Quiet = func() bool { return a.quiet.State().On }
	a.sup.OnEvent = a.runtimeEvent
}

func (a *App) start(ctx context.Context, args []string) {
	if err := a.os.Notifier.Register("dittoSPACE", tray.PNG(tray.Connected, 256, tray.AppIcon)); err != nil {
		a.Log.Warn("notifier register", "err", err)
	}
	if a.cfg.Quiet.AutoSteam {
		if err := a.os.Steam.Watch(ctx, a.quiet.SetSteamApp); err != nil {
			a.Log.Info("steam watch off", "err", err)
		}
	}
	if err := a.os.Foreground.Watch(ctx, a.watchedGames(), a.quiet.SetGame); err != nil {
		a.Log.Info("game list watch off", "err", err)
	}
	if err := a.os.Power.Subscribe(a.onSuspend, a.onResume); err != nil {
		a.Log.Warn("power events", "err", err)
	}
	if err := a.os.Idle.Subscribe(a.quiet.SetIdle); err != nil {
		a.Log.Info("idle detection off", "err", err)
	}
	a.sup.Start(ctx)
	go a.selfUpdateLoop(ctx)
	if c, err := loadCreds(a.os.Secrets); err == nil {
		a.connect(c)
		a.reapplyApps()
	} else if !errors.Is(err, platform.ErrNoSecret) {
		a.setErr("credential store: " + err.Error())
	}
	for _, l := range args {
		a.handleLine(l)
	}
}

func (a *App) actions() tray.Actions {
	return tray.Actions{
		Pair:         a.beginPairing,
		ConnectApps:  func() { go a.connectApps(false) },
		Opened:       func() { a.fetchCoordinators(a.ctx) },
		OpenWeb:      func() { _ = a.openWebURL(a.cfg.Backend) },
		OpenLogs:     func() { _ = a.os.Desktop.Open(a.LogDir) },
		EditGames:    func() { _ = a.os.Desktop.Open(a.CfgPath) },
		Unpair:       a.unpair,
		Quit:         a.quit,
		QuietOff:     a.quietOff,
		CheckUpdates: func() { go a.checkUpdateNow() },
		Restart: func() {
			if err := a.restart("--after-update"); err != nil {
				a.setErr("restart: " + err.Error())
			}
		},
		QuietOn:  func() { a.quiet.SetManual(true, 0, quiet.ReasonManual) },
		QuietFor: func(d time.Duration) { a.quiet.SetManual(true, d, quiet.ReasonManual) },
		AutoSteam: func(on bool) {
			a.cfg.Quiet.AutoSteam = on
			_ = config.Save(a.CfgPath, a.cfg)
			if on {
				_ = a.os.Steam.Watch(a.ctx, a.quiet.SetSteamApp)
			} else {
				a.quiet.SetSteamApp(0)
			}
			a.refresh()
		},
		AutoGames: func(on bool) {
			a.cfg.Quiet.NoGameWatch = !on
			_ = config.Save(a.CfgPath, a.cfg)
			a.os.Foreground.SetGames(a.watchedGames())
			a.refresh()
		},
		Pause:       a.setPaused,
		KeepRunning: func(id string, on bool) { a.sup.SetKeepRunning(a.ctx, id, on); a.refresh() },
		StartNow:    func(id string) { _ = a.sup.EnsureRunning(a.ctx, id) },
	}
}

// handleLine processes a line from the pipe (second instance).
func (a *App) handleLine(line string) {
	if strings.TrimSpace(line) == "quit" {
		// A newer copy (--replace) takes over. A plain line on the local
		// pipe, never a dittospace:// link, which a web page could open.
		a.Log.Info("handing over to a newer copy")
		go a.quit()
		return
	}
	// Route by the URI's host, not by a string prefix: Windows and browsers
	// may hand the link over as dittospace://pair/?backend=... (with a slash).
	if u, err := url.Parse(strings.TrimSpace(line)); err == nil && u.Scheme == pairing.Scheme {
		switch u.Host {
		case "pair":
			go a.pairFromLink(line)
		case "paired":
			go a.finishPairing(line)
		default:
			a.setErr("unknown dittoSPACE link: " + u.Host)
		}
		return
	}
	a.Log.Info("pipe", "line", line)
}

// ---------------------------------------------------------------- pairing

func (a *App) beginPairing() {
	a.mu.Lock()
	backend := a.cfg.Backend
	a.mu.Unlock()
	a.beginPairingFor(backend)
}

func (a *App) beginPairingFor(backend string) {
	if backend == "" {
		// Nothing about a deployment is built in: the web app's "Connect this
		// PC" button sends a dittospace://pair link that names the backend.
		a.toast("dittoSPACE", "Open your dittoSPACE in the browser and press \"Connect this PC\".")
		return
	}
	backend, err := pairing.NormalizeBackend(backend)
	if err != nil {
		a.setErr(err.Error())
		return
	}
	if err := a.os.Secrets.Available(); err != nil {
		a.setErr("cannot pair: " + err.Error())
		return
	}
	cfg, err := a.discoverFor(backend)
	if errors.Is(err, pairing.ErrNotReady) {
		a.toast("dittoSPACE", err.Error()) // not this PC's fault: no error icon
		return
	} else if err != nil {
		a.setErr("backend not reachable: " + err.Error())
		return
	}
	a.mu.Lock()
	device := ""
	if backend == a.cfg.Backend {
		device = a.cfg.Device
	}
	a.mu.Unlock()
	p, err := pairing.Begin(backend, device, a.os.Desktop.ComputerName())
	if err != nil {
		a.setErr(err.Error())
		return
	}
	p.Config = cfg
	a.mu.Lock()
	a.pending = &p
	a.mu.Unlock()
	if err := a.openWebURL(p.URL); err != nil {
		a.setErr("open browser: " + err.Error())
	}
}

// pairFromLink handles dittospace://pair?backend=... from the web app. A web
// page can open that link, so a backend the companion is not already using
// is confirmed in a native dialog first, and a paired companion never
// switches backend from a link (Unpair first). The candidate backend is kept
// only in memory until finishPairing succeeds, so an abandoned link never
// persists a backend or enables self-updates from it.
func (a *App) pairFromLink(uri string) {
	backend, err := pairing.ParsePairLink(uri)
	if err != nil {
		a.setErr(err.Error())
		return
	}
	a.mu.Lock()
	cur, paired := a.cfg.Backend, a.cfg.Device != "" || a.creds.RefreshToken != ""
	a.mu.Unlock()
	if backend != cur {
		if paired {
			a.setErr("this PC is paired with " + cur + "; choose Unpair in the tray first")
			return
		}
		host := backend
		if u, err := url.Parse(backend); err == nil {
			host = u.Host
		}
		if !a.os.Desktop.Confirm("dittoSPACE", "Connect this PC to the dittoSPACE at "+host+"?\n\n"+
			"This server will be trusted to wake local agents and deliver companion updates.\n"+
			"Only say yes if you just pressed \"Connect this PC\" on your own dittoSPACE.") {
			a.Log.Info("pair link declined", "backend", backend)
			return
		}
	}
	a.beginPairingFor(backend)
}

// firestoreDB falls back to the standard dittoSPACE database id for configs
// written before /companion/config named one.
func firestoreDB(db string) string {
	if db == "" {
		return pairing.DefaultDatabase
	}
	return db
}

func (a *App) finishPairing(uri string) {
	a.mu.Lock()
	p := a.pending
	a.mu.Unlock()
	if p == nil || time.Since(p.Started) > 15*time.Minute {
		a.setErr("pairing link arrived but no pairing is in progress; press Pair again")
		return
	}
	code, err := pairing.ParseCallback(uri)
	if err != nil {
		a.setErr(err.Error())
		return
	}
	backend := p.Backend
	if backend == "" {
		a.mu.Lock()
		backend = a.cfg.Backend
		a.mu.Unlock()
	}
	ctx, cancel := context.WithTimeout(a.ctx, time.Minute)
	defer cancel()
	res, err := pairing.Finish(ctx, nil, backend, *p, code)
	if err != nil {
		a.setErr(err.Error())
		return
	}
	authCli := a.authClient()
	if p.Config.APIKey != "" {
		authCli = &fbauth.Client{APIKey: p.Config.APIKey, Emulator: a.cfg.Firebase.AuthEmulator}
	}
	tok, err := authCli.SignInWithCustomToken(ctx, res.CustomToken)
	if err != nil {
		a.setErr("sign-in: " + err.Error())
		return
	}
	c := Creds{RefreshToken: tok.RefreshToken, Device: res.Device, Runtimes: res.Runtimes, Tokens: map[string]string{}}
	if err := saveCreds(a.os.Secrets, c); err != nil {
		a.setErr(err.Error())
		return
	}
	a.mu.Lock()
	if a.cfg.Backend != backend {
		a.cfg.Backend = backend
		a.cfg.UpdateKey = ""
	}
	if p.Config.ProjectID != "" && p.Config.APIKey != "" {
		a.cfg.Firebase.ProjectID = p.Config.ProjectID
		a.cfg.Firebase.APIKey = p.Config.APIKey
		a.cfg.Firebase.Database = p.Config.Database
	}
	a.cfg.Device = res.Device
	a.pending = nil
	cfgCopy := a.cfg
	a.mu.Unlock()
	_ = config.Save(a.CfgPath, cfgCopy)
	a.connect(c)
	a.toast("dittoSPACE", "This PC is paired as "+res.Device+". Connecting your apps…")
	go a.connectApps(false)
}

// connectApps sets up every app found on this PC (Claude Code in each
// config dir, Codex, Antigravity) to use this dittoSPACE, then starts each
// app's own sign-in so the user only clicks Approve. Each app keeps its
// OAuth tokens in its own store; the companion holds none. quiet (after a
// self-update) refreshes the files only: no sign-in pages, no toast unless
// something failed.
func (a *App) connectApps(quiet bool) {
	a.mu.Lock()
	backendURL := a.cfg.Backend
	known := a.cfg.ClaudeDirs
	a.mu.Unlock()
	if backendURL == "" {
		a.toast("dittoSPACE", "Pair this PC first: open your dittoSPACE and press \"Connect this PC\".")
		return
	}
	home, err := os.UserHomeDir()
	if err != nil {
		a.setErr("connect apps: " + err.Error())
		return
	}
	data, err := a.os.Paths.ConfigDir()
	if err != nil {
		a.setErr("connect apps: " + err.Error())
		return
	}
	dirs := connect.DetectClaudeDirs(home, known)
	env := connect.Env{
		Home:           home,
		MCPBase:        strings.TrimRight(backendURL, "/") + "/mcp",
		Data:           data,
		Assets:         connect.Assets(),
		ClaudeCLI:      a.cliPath("claude"),
		CodexCLI:       a.codexExe(),
		ClaudeRuntimes: dirs,
		CodexRuntime:   RuntimeCodex,
		AGRuntime:      RuntimeAntigravity,
		Prepare:        a.os.Desktop.HideConsole,
		Background:     a.background,
	}
	if quiet {
		env.Background = nil
	} else {
		env.OpenURL = a.openWebURL
		env.AGSignIn = func(server string) (string, error) {
			daemon, _ := antigravity.Dirs(home)
			hub, err := antigravity.FindHub(daemon, a.os.Launcher.Alive)
			if err != nil {
				return "", connect.ErrAppNotRunning
			}
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			defer cancel()
			u, err := antigravity.StartSignIn(ctx, hub, server)
			if err == nil {
				go a.finishAntigravitySignIn(hub, server, u)
			}
			return u, err
		}
	}
	res := connect.Run(context.Background(), env)
	for _, r := range res {
		a.Log.Info("connect", "app", r.App, "ok", r.OK, "detail", r.Detail)
	}
	failed := false
	for _, r := range res {
		failed = failed || !r.OK
	}
	a.mu.Lock()
	a.cfg.ClaudeDirs = dirs
	if !failed || quiet { // a quiet retry would only fail the same way each start
		a.cfg.AppliedAssets = connect.AssetsHash(env.Assets)
	}
	cfg := a.cfg
	a.mu.Unlock()
	if err := config.Save(a.CfgPath, cfg); err != nil {
		a.Log.Warn("save config", "err", err)
	}
	if !quiet || failed {
		a.toast("dittoSPACE: apps connected", connect.Summary(res))
	}
}

// finishAntigravitySignIn waits for the owner to approve on the dittoSPACE
// page, collects the code from the server and hands it to Antigravity, so
// nobody pastes it.
func (a *App) finishAntigravitySignIn(hub antigravity.Hub, server, authURL string) {
	u, err := url.Parse(authURL)
	state := ""
	if err == nil {
		state = u.Query().Get("state")
	}
	if state == "" {
		a.Log.Warn("antigravity sign-in: no state in the sign-in link")
		return
	}
	deadline := time.Now().Add(10 * time.Minute)
	for time.Now().Before(deadline) {
		time.Sleep(2 * time.Second)
		a.mu.Lock()
		be := a.be
		a.mu.Unlock()
		if be == nil {
			return
		}
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		code, err := be.OAuthCode(ctx, RuntimeAntigravity, state)
		cancel()
		if errors.Is(err, backend.ErrNotYet) {
			continue
		}
		if err != nil {
			a.Log.Warn("antigravity sign-in: collect code", "err", err)
			continue
		}
		ctx, cancel = context.WithTimeout(context.Background(), 20*time.Second)
		err = antigravity.CompleteSignIn(ctx, hub, server, code)
		cancel()
		if err != nil {
			a.Log.Warn("antigravity sign-in: complete", "err", err)
			a.toast("dittoSPACE", "Antigravity didn't accept the sign-in: "+err.Error())
			return
		}
		a.Log.Info("antigravity sign-in: done")
		a.toast("dittoSPACE", "Antigravity is signed in to dittoSPACE.")
		return
	}
	a.Log.Info("antigravity sign-in: not approved within 10 minutes")
}

// background runs a sign-in command that waits for the browser, and kills
// it if nobody approves within ten minutes.
func (a *App) background(c *exec.Cmd) error {
	if err := c.Start(); err != nil {
		return err
	}
	go func() {
		t := time.AfterFunc(10*time.Minute, func() { _ = c.Process.Kill() })
		err := c.Wait()
		t.Stop()
		a.Log.Info("sign-in finished", "cmd", filepath.Base(c.Path), "err", err)
	}()
	return nil
}

func (a *App) openWebURL(raw string) error {
	if err := platform.ValidateWebURL(raw); err != nil {
		return err
	}
	return a.os.Desktop.Open(raw)
}

func firstNonEmpty(v ...string) string {
	for _, s := range v {
		if s != "" {
			return s
		}
	}
	return ""
}

func (a *App) unpair() {
	a.postPresenceSync("offline")
	a.disconnect()
	_ = deleteCreds(a.os.Secrets)
	if dir, err := a.os.Paths.GeminiConfigDir(); err == nil {
		_ = antigravity.RemoveMCPServer(filepath.Join(dir, "mcp_config.json"))
	}
	a.mu.Lock()
	a.creds = Creds{}
	a.pending = nil
	a.cfg.Device = ""
	a.cfg.UpdateKey = ""
	cfgCopy := a.cfg
	a.mu.Unlock()
	_ = config.Save(a.CfgPath, cfgCopy)
	a.refresh()
	a.toast("dittoSPACE", "This PC is unpaired. Revoke it in Settings → Devices to drop its tokens on the server.")
}

// discoverFor fetches the Firebase web config for backend without mutating
// companion.yaml. Reuses the cached config when backend matches a.cfg.Backend.
func (a *App) discoverFor(backend string) (pairing.ClientConfig, error) {
	a.mu.Lock()
	cur, fb := a.cfg.Backend, a.cfg.Firebase
	a.mu.Unlock()
	if backend == cur && fb.ProjectID != "" && fb.APIKey != "" {
		return pairing.ClientConfig{ProjectID: fb.ProjectID, APIKey: fb.APIKey, Database: firestoreDB(fb.Database)}, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return pairing.Discover(ctx, nil, backend)
}

// discover fills the Firebase web config from the backend if it is not set
// yet, and saves it, so the owner never edits companion.yaml.
func (a *App) discover() error {
	a.mu.Lock()
	backend := a.cfg.Backend
	hasFB := a.cfg.Firebase.ProjectID != "" && a.cfg.Firebase.APIKey != ""
	a.mu.Unlock()
	if hasFB {
		return nil
	}
	c, err := a.discoverFor(backend)
	if err != nil {
		return err
	}
	a.mu.Lock()
	a.cfg.Firebase.ProjectID, a.cfg.Firebase.APIKey, a.cfg.Firebase.Database = c.ProjectID, c.APIKey, c.Database
	cfgCopy := a.cfg
	a.mu.Unlock()
	return config.Save(a.CfgPath, cfgCopy)
}

// ---------------------------------------------------------------- connection

func (a *App) authClient() *fbauth.Client {
	return &fbauth.Client{APIKey: a.cfg.Firebase.APIKey, Emulator: a.cfg.Firebase.AuthEmulator}
}

func (a *App) connect(c Creds) {
	if err := a.discover(); err != nil {
		a.Log.Warn("client config discovery", "err", err)
	}
	ts := fbauth.NewTokenSource(a.authClient(), c.RefreshToken, func(r string) error {
		return a.os.Secrets.Set(keyRefresh, r)
	})
	be := &backend.Client{Base: a.cfg.Backend, Bearer: func(ctx context.Context) (string, error) {
		t, err := ts.IDToken(ctx)
		return t.IDToken, err
	}}
	fs, err := deliveries.Connect(a.ctx, a.cfg.Firebase.ProjectID, firestoreDB(a.cfg.Firebase.Database), a.cfg.Firebase.FirestoreEmulator, ts)
	if err != nil {
		a.setErr("firestore: " + err.Error())
		return
	}
	lctx, cancel := context.WithCancel(a.ctx)
	l := &deliveries.Listener{
		Client: fs, Device: c.Device, Log: a.Log,
		Routes:  []string{deliveries.RouteCodex, deliveries.RouteAntigravity, deliveries.RouteControl, deliveries.RouteNotify, deliveries.RouteStartThread},
		Handler: a.handleDelivery,
		OnAuthError: func(err error) {
			ts.Invalidate()
			if _, err := ts.IDToken(a.ctx); errors.Is(err, fbauth.ErrRevoked) {
				a.setErr("this PC was unpaired on the server; pair again")
				cancel()
			}
		},
		OnState: func(ok bool, err error) {
			a.mu.Lock()
			changed := a.connected != ok
			a.connected = ok
			a.mu.Unlock()
			if changed {
				a.refresh()
				if ok {
					a.postPresence("online")
				}
			}
		},
	}
	a.mu.Lock()
	a.creds, a.ts, a.be, a.fs, a.listener, a.stopListn = c, ts, be, fs, l, cancel
	a.mu.Unlock()
	go l.Run(lctx)
	go a.coordinatorLoop(lctx)
	a.refresh()
}

// coordinatorLoop keeps the tray's coordinator list (every coordinator on
// this PC's apps, Claude installs included) and their status current.
func (a *App) coordinatorLoop(ctx context.Context) {
	for {
		a.fetchCoordinators(ctx)
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
	}
}

func (a *App) fetchCoordinators(ctx context.Context) {
	a.mu.Lock()
	be := a.be
	var claude []string
	for _, rt := range a.cfg.ClaudeDirs {
		claude = append(claude, rt)
	}
	a.mu.Unlock()
	if be == nil {
		return
	}
	sort.Strings(claude)
	cs, err := be.Coordinators(ctx, claude)
	if err != nil {
		a.Log.Warn("coordinator list", "err", err)
		a.mu.Lock()
		a.coordErr = true
		a.mu.Unlock()
		a.refresh()
		return
	}
	list := make([]tray.Coordinator, 0, len(cs))
	for _, c := range cs {
		label := c.Label
		if label == "" {
			label = c.Runtime
		}
		list = append(list, tray.Coordinator{Name: c.ID, Runtime: label, Status: c.Status})
	}
	sort.Slice(list, func(i, j int) bool { return list[i].Name < list[j].Name })
	a.mu.Lock()
	a.coordinators, a.coordErr = list, false
	a.mu.Unlock()
	a.refresh()
}

func (a *App) disconnect() {
	a.mu.Lock()
	if a.stopListn != nil {
		a.stopListn()
	}
	if a.fs != nil {
		a.fs.Close()
	}
	if a.codexProc != nil {
		_ = a.codexProc.Stop()
	}
	a.ts, a.be, a.fs, a.listener, a.stopListn, a.codexProc = nil, nil, nil, nil, nil, nil
	a.connected = false
	a.coordinators = nil
	a.mu.Unlock()
}

func (a *App) currentCreds() Creds {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.creds
}

// ---------------------------------------------------------------- deliveries

// WakeMessage is what a wake sends to the agent: the backend's wake text
// (Delivery.Digest: one line of instruction, then the events, fenced as
// untrusted), built once on the backend for every runtime. A wake without
// stored events gets only the instruction.
func WakeMessage(d deliveries.Delivery) string {
	if d.Digest != "" {
		return d.Digest
	}
	return "dittoSPACE wake " + d.WakeID + " for " + d.Coordinator + ". Call inbox_read with this wake id to confirm it."
}

func (a *App) handleDelivery(ctx context.Context, d deliveries.Delivery) {
	// Handle each delivery on its own goroutine so a slow Codex start does
	// not hold up the listener.
	go func() {
		ack := backend.Ack{WakeID: d.WakeID, Result: "sent"}
		var err error
		switch d.Route {
		case deliveries.RouteControl:
			err = a.control(ctx, d.Cmd)
		case deliveries.RouteCodex:
			ack.Address, err = a.wakeCodex(ctx, d)
		case deliveries.RouteAntigravity:
			err = a.wakeAntigravity(ctx, d)
		case deliveries.RouteNotify:
			err = a.showNotice(d)
		case deliveries.RouteStartThread:
			ack.Address, err = a.startThread(ctx, d)
		default:
			err = fmt.Errorf("route %q not handled by the tray", d.Route)
		}
		if err != nil {
			ack.Result, ack.Error = "failed", err.Error()
			a.Log.Warn("delivery failed", "wake", d.WakeID, "route", d.Route, "err", err)
		}
		p := a.presenceNow("online")
		ack.Presence = &p
		a.mu.Lock()
		be := a.be
		a.mu.Unlock()
		if be == nil {
			return
		}
		actx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		if err := be.Ack(actx, ack); err != nil {
			a.Log.Warn("ack failed; the backend re-sends on the next event", "wake", d.WakeID, "err", err)
		}
	}()
}

func (a *App) wakeCodex(ctx context.Context, d deliveries.Delivery) (string, error) {
	a.mu.Lock()
	paused := a.paused
	a.mu.Unlock()
	if paused {
		return "", errors.New("device_paused")
	}
	if err := a.ensureCodex(ctx); err != nil {
		return "", fmt.Errorf("runtime_not_ready: %w", err)
	}
	a.mu.Lock()
	p := a.codexProc
	a.mu.Unlock()
	wctx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()
	thread, err := p.Wake(wctx, d.Session, WakeMessage(d), d.WakeID,
		codex.ThreadOptions{Cwd: a.cfg.Codex.Cwd, ApprovalPolicy: a.cfg.Codex.ApprovalPolicy})
	if err == nil {
		a.mu.Lock()
		a.lastWake = time.Now().Format("15:04") + " " + d.Coordinator
		a.mu.Unlock()
		go a.fetchCoordinators(a.ctx)
	}
	return thread, err
}

// wakeAntigravity sends the owner's fixed line to the coordinator's own thread.
// A wake for a closed app starts it first (spec §6.3).
func (a *App) wakeAntigravity(ctx context.Context, d deliveries.Delivery) error {
	a.mu.Lock()
	paused := a.paused
	a.mu.Unlock()
	if paused {
		return errors.New("device_paused")
	}
	if err := a.sup.EnsureRunning(ctx, RuntimeAntigravity); err != nil && !strings.Contains(err.Error(), "unknown runtime") {
		return fmt.Errorf("runtime_not_ready: %w", err)
	}
	if err := (antigravity.Sender{AgentAPI: a.cfg.Antigravity.AgentAPI, Home: userHome(), Alive: a.os.Launcher.Alive}).Send(ctx, d.Session, WakeMessage(d)); err != nil {
		return err
	}
	a.mu.Lock()
	a.lastWake = time.Now().Format("15:04") + " " + d.Coordinator
	a.mu.Unlock()
	a.refresh()
	return nil
}

// codexExe is the Codex CLI to run: companion.yaml codex.exe if set, else
// PATH, else the Microsoft Store app's alias or package (found once).
func (a *App) codexExe() string {
	a.mu.Lock()
	exe := a.cfg.Codex.Exe
	a.mu.Unlock()
	if exe != "" {
		return exe
	}
	return a.cliPath("codex")
}

// cliPath finds an app's CLI: companion.yaml cli.<name> if set, else every
// common install location for this OS (platform FindCLI). Found paths are
// remembered until the next start.
func (a *App) cliPath(name string) string {
	a.mu.Lock()
	defer a.mu.Unlock()
	if p := a.cfg.CLI[name]; p != "" {
		return p
	}
	if p, ok := a.cliFound[name]; ok && p != "" {
		return p
	}
	p := a.os.Desktop.FindCLI(name)
	if a.cliFound == nil {
		a.cliFound = map[string]string{}
	}
	a.cliFound[name] = p
	a.Log.Info("app CLI lookup", "name", name, "path", p)
	return p
}

// ensureCodex keeps one `codex app-server` child (spec §6.1). It is light,
// so it runs in quiet mode too.
func (a *App) ensureCodex(ctx context.Context) error {
	exe := a.codexExe()
	if exe == "" {
		return errors.New("Codex isn't installed on this PC (no codex on PATH or from the Microsoft Store)")
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.codexProc != nil {
		select {
		case <-a.codexProc.Done():
			a.codexProc = nil
		default:
			return nil
		}
	}
	sctx, cancel := context.WithTimeout(ctx, 120*time.Second) // spec §6.3 ready timeout
	defer cancel()
	p, err := codex.Start(sctx, exe, a.Version, a.Log, a.os.Desktop.HideConsole)
	if err != nil {
		return err
	}
	a.codexProc = p
	return nil
}

// control applies a web → companion command (spec §5.4 Control, R15).
func (a *App) control(ctx context.Context, cmd string) error {
	switch cmd {
	case "quiet_on":
		a.quiet.SetManual(true, 0, quiet.ReasonWeb)
	case "quiet_off":
		a.quiet.SetManual(false, 0, quiet.ReasonWeb)
	case "pause":
		a.setPaused(true)
	case "resume":
		a.setPaused(false)
	case "connect_apps", "rotate":
		go a.connectApps(false)
	case "update":
		go a.updateNow(a.ctx)
	default:
		return fmt.Errorf("unknown control %q", cmd)
	}
	return nil
}

func (a *App) setPaused(on bool) {
	a.mu.Lock()
	a.paused = on
	a.mu.Unlock()
	a.refresh()
	a.postPresence("online")
}

// ---------------------------------------------------------------- presence

func (a *App) presenceNow(state string) backend.Presence {
	q := a.quiet.State()
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.paused && state == "online" {
		state = "paused"
	}
	return backend.Presence{
		State: state, Version: a.Version, LastError: a.lastErr,
		Quiet:    backend.QuietState{On: q.On, Reason: q.Reason, Since: q.Since, Until: q.Until},
		Runtimes: a.sup.States(),
	}
}

// postPresence is event-based (spec §6.5, Q2 default): connect, suspend,
// resume, pause, quit, quiet change, runtime change, and on every ack.
func (a *App) postPresence(state string) {
	go a.postPresenceSync(state)
}

func (a *App) postPresenceSync(state string) {
	a.mu.Lock()
	be := a.be
	a.mu.Unlock()
	if be == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := be.Presence(ctx, a.presenceNow(state)); err != nil {
		a.Log.Info("presence not sent", "state", state, "err", err)
	}
}

func (a *App) onSuspend() {
	a.postPresenceSync("asleep") // best effort: the network may already be down
}

func (a *App) onResume() {
	a.mu.Lock()
	ts, l := a.ts, a.listener
	a.mu.Unlock()
	if ts != nil {
		ts.Invalidate()
	}
	if l != nil {
		l.Restart() // proof 3: reconnect without user action
	}
	a.sup.Start(a.ctx)
	a.postPresence("online")
}

func (a *App) runtimeEvent(e supervisor.Event) {
	switch e.Kind {
	case supervisor.EvGaveUp, supervisor.EvFailed:
		msg := e.Kind
		if e.Err != nil {
			msg = e.Err.Error()
		}
		a.toast("dittoSPACE: "+e.Runtime+" would not start", msg)
	}
	a.refresh()
	a.postPresence("online")
}

func (a *App) quit() {
	a.postPresenceSync("offline")
	a.disconnect()
	tray.Quit()
}

// ---------------------------------------------------------------- tray view

func (a *App) setErr(s string) {
	a.Log.Warn("companion error", "err", s)
	a.mu.Lock()
	a.lastErr = s
	a.mu.Unlock()
	a.refresh()
	a.toast("dittoSPACE", s)
}

func (a *App) refresh() {
	if a.tray == nil {
		return
	}
	q := a.quiet.State()
	states := a.sup.States()
	a.mu.Lock()
	v := tray.View{LightTaskbar: a.os.Desktop.LightTaskbar(),
		Paired: a.creds.RefreshToken != "", Connected: a.connected, Device: a.creds.Device, Version: a.Version,
		QuietOn: q.On, QuietReason: q.Reason, QuietDetail: q.Detail, QuietUntil: q.Until,
		AutoSteam: a.cfg.Quiet.AutoSteam, AutoGames: !a.cfg.Quiet.NoGameWatch,
		Paused: a.paused, Err: a.lastErr, LastWake: a.lastWake,
	}
	v.Coordinators = append(v.Coordinators, a.coordinators...)
	v.CoordErr = a.coordErr && len(a.coordinators) == 0
	a.mu.Unlock()
	for _, r := range a.sup.Runtimes() {
		v.Runtimes = append(v.Runtimes, tray.Runtime{ID: r.ID, Name: r.Name, State: states[r.ID], Keep: r.KeepRunning})
	}
	a.tray.Update(v)
}

func (a *App) toast(title, body string) {
	a.Log.Info("toast", "title", title, "body", body)
	if err := a.os.Notifier.Toast(title, body); err != nil {
		a.Log.Info("toast not shown", "err", err)
	}
}

func userHome() string {
	h, _ := os.UserHomeDir()
	return h
}

// watchedGames is the game list, or none when "When my listed games run"
// is off.
func (a *App) watchedGames() []string {
	if a.cfg.Quiet.NoGameWatch {
		return nil
	}
	return a.cfg.Quiet.Games
}
