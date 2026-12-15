// Package fake has in-memory implementations of every platform interface,
// so core code is tested without any OS (spec §6.0).
package fake

import (
	"context"
	"errors"
	"github.com/isycat/dittoSPACE/companion/internal/popup"
	"os/exec"
	"sync"

	"github.com/isycat/dittoSPACE/companion/internal/config"
	"github.com/isycat/dittoSPACE/companion/internal/platform"
	"github.com/isycat/dittoSPACE/companion/internal/supervisor"
)

// OS is a fake machine. Tests drive it with the Fire* methods and read what
// the app did from its fields.
type OS struct {
	Asked         []string // questions passed to Desktop.Confirm
	ConfirmAnswer bool     // what Desktop.Confirm answers
	mu            sync.Mutex
	Dir           string
	held          bool
	listener      func(string)
	Handoffs      []string
	URIExe        string
	Autostart     bool
	Toasts        [][2]string
	Cards         []popup.Toast
	CardClicks    []func(string) // onClick of each card, to press its buttons in tests
	Opened        []string
	secrets       map[string]string
	onSuspend     func()
	onResume      func()
	onAway        func(bool)
	onSteam       func(uint32)
	onGame        func(string, bool)
	Games         []string
	Started       []string
}

// New returns a fake whose config and logs live under dir.
func New(dir string) *OS { return &OS{Dir: dir} }

// Platform returns the bundle backed by this fake.
func (o *OS) Platform() platform.Platform {
	return platform.Platform{
		Instance: single{o}, URIScheme: uri{o}, Autostart: auto{o},
		Power: power{o}, Idle: idle{o}, Steam: steam{o}, Foreground: fg{o},
		Notifier: notifier{o}, Secrets: secrets{o}, Launcher: launcher{o}, Popup: noPopupFake{}, Cards: cards{o},
		Paths: paths{o}, Desktop: desktop{o},
	}
}

type single struct{ o *OS }
type instance struct{ o *OS }

func (s single) Acquire() (platform.Instance, error) {
	s.o.mu.Lock()
	defer s.o.mu.Unlock()
	if s.o.held {
		return nil, platform.ErrRunning
	}
	s.o.held = true
	return instance{s.o}, nil
}

func (s single) Handoff(line string) error {
	s.o.mu.Lock()
	l := s.o.listener
	s.o.Handoffs = append(s.o.Handoffs, line)
	s.o.mu.Unlock()
	if l == nil {
		return errors.New("fake: no listener")
	}
	l(line)
	return nil
}

func (i instance) Listen(h func(string)) error {
	i.o.mu.Lock()
	i.o.listener = h
	i.o.mu.Unlock()
	return nil
}
func (i instance) Close() { i.o.mu.Lock(); i.o.held = false; i.o.listener = nil; i.o.mu.Unlock() }

type uri struct{ o *OS }

func (u uri) Register(exe string) error { u.o.mu.Lock(); u.o.URIExe = exe; u.o.mu.Unlock(); return nil }

type auto struct{ o *OS }

func (a auto) Set(_ string, on bool) error {
	a.o.mu.Lock()
	a.o.Autostart = on
	a.o.mu.Unlock()
	return nil
}

type power struct{ o *OS }

func (p power) Subscribe(s, r func()) error {
	p.o.mu.Lock()
	p.o.onSuspend, p.o.onResume = s, r
	p.o.mu.Unlock()
	return nil
}

type idle struct{ o *OS }

func (i idle) Subscribe(f func(bool)) error {
	i.o.mu.Lock()
	i.o.onAway = f
	i.o.mu.Unlock()
	return nil
}

type steam struct{ o *OS }

func (s steam) Watch(_ context.Context, f func(uint32)) error {
	s.o.mu.Lock()
	s.o.onSteam = f
	s.o.mu.Unlock()
	f(0)
	return nil
}

type fg struct{ o *OS }

func (f fg) Watch(_ context.Context, games []string, on func(string, bool)) error {
	f.o.mu.Lock()
	f.o.Games, f.o.onGame = games, on
	f.o.mu.Unlock()
	return nil
}
func (f fg) SetGames(g []string) { f.o.mu.Lock(); f.o.Games = g; f.o.mu.Unlock() }

type notifier struct{ o *OS }

func (notifier) Register(string, []byte) error { return nil }

func (n notifier) Toast(t, b string) error {
	n.o.mu.Lock()
	n.o.Toasts = append(n.o.Toasts, [2]string{t, b})
	n.o.mu.Unlock()
	return nil
}

type secrets struct{ o *OS }

func (s secrets) Set(k, v string) error {
	s.o.mu.Lock()
	defer s.o.mu.Unlock()
	if s.o.secrets == nil {
		s.o.secrets = map[string]string{}
	}
	s.o.secrets[k] = v
	return nil
}

func (s secrets) Get(k string) (string, error) {
	s.o.mu.Lock()
	defer s.o.mu.Unlock()
	v, ok := s.o.secrets[k]
	if !ok {
		return "", platform.ErrNoSecret
	}
	return v, nil
}

func (s secrets) Delete(k string) error {
	s.o.mu.Lock()
	delete(s.o.secrets, k)
	s.o.mu.Unlock()
	return nil
}

func (secrets) Available() error { return nil }

// Proc is a fake process; End makes Wait return.
type Proc struct {
	ID   int
	done chan struct{}
	once sync.Once
}

func (p *Proc) Pid() int    { return p.ID }
func (p *Proc) Wait() error { <-p.done; return nil }
func (p *Proc) End()        { p.once.Do(func() { close(p.done) }) }

type launcher struct{ o *OS }

func (l launcher) Start(r config.Runtime) (supervisor.Process, error) {
	l.o.mu.Lock()
	defer l.o.mu.Unlock()
	l.o.Started = append(l.o.Started, r.ID)
	return &Proc{ID: len(l.o.Started), done: make(chan struct{})}, nil
}
func (launcher) Find(config.Runtime) (supervisor.Process, error) { return nil, nil }
func (launcher) Alive(int) bool                                  { return true }

type paths struct{ o *OS }

func (p paths) ConfigDir() (string, error)       { return p.o.Dir + "/config", nil }
func (p paths) LogDir() (string, error)          { return p.o.Dir + "/logs", nil }
func (p paths) CodexConfig() (string, error)     { return p.o.Dir + "/codex/config.toml", nil }
func (p paths) GeminiConfigDir() (string, error) { return p.o.Dir + "/gemini/config", nil }

type desktop struct{ o *OS }

func (d desktop) Open(t string) error {
	d.o.mu.Lock()
	d.o.Opened = append(d.o.Opened, t)
	d.o.mu.Unlock()
	return nil
}
func (desktop) ComputerName() string  { return "FAKE-PC" }
func (desktop) HideConsole(*exec.Cmd) {}
func (desktop) LightTaskbar() bool    { return false }
func (desktop) FindCLI(string) string { return "" }
func (d desktop) Confirm(title, q string) bool {
	d.o.mu.Lock()
	defer d.o.mu.Unlock()
	d.o.Asked = append(d.o.Asked, q)
	return d.o.ConfirmAnswer
}

// FireSuspend, FireResume, FireAway, FireSteam and FireGame play OS events.
func (o *OS) FireSuspend()                { o.mu.Lock(); f := o.onSuspend; o.mu.Unlock(); f() }
func (o *OS) FireResume()                 { o.mu.Lock(); f := o.onResume; o.mu.Unlock(); f() }
func (o *OS) FireAway(away bool)          { o.mu.Lock(); f := o.onAway; o.mu.Unlock(); f(away) }
func (o *OS) FireSteam(id uint32)         { o.mu.Lock(); f := o.onSteam; o.mu.Unlock(); f(id) }
func (o *OS) FireGame(exe string, r bool) { o.mu.Lock(); f := o.onGame; o.mu.Unlock(); f(exe, r) }

type noPopupFake struct{}

func (noPopupFake) Supported() bool                             { return false }
func (noPopupFake) Refresh(*popup.Menu, map[string]*popup.Menu) {}
func (noPopupFake) Show(*popup.Menu, map[string]*popup.Menu, func(string)) error {
	return platform.ErrUnsupported
}

type cards struct{ o *OS }

func (c cards) Show(t popup.Toast, onClick func(string)) error {
	c.o.mu.Lock()
	c.o.Cards = append(c.o.Cards, t)
	c.o.CardClicks = append(c.o.CardClicks, onClick)
	c.o.mu.Unlock()
	return nil
}
