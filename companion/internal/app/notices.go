package app

import (
	"context"
	"errors"
	"net/url"
	"path"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/companion/internal/deliveries"
	"github.com/isycat/dittoSPACE/companion/internal/popup"
	"github.com/isycat/dittoSPACE/companion/internal/quiet"
)

// Notification cards (spec §6.4, docs/mockups/companion.html
// "Notifications"): an announcement, a mention of the owner, or a
// coordinator dittoSPACE paused, sent by the server as a "notify"
// delivery; and "Quiet mode on" when a game starts, made here.

// badge is the tray icon's state badge, shown on the card's [ ] mark.
func (a *App) badge() popup.Badge {
	q := a.quiet.State()
	a.mu.Lock()
	defer a.mu.Unlock()
	switch {
	case a.lastErr != "":
		return popup.BadgeProblem
	case a.creds.RefreshToken == "" || !a.connected:
		return popup.BadgeOffline
	case a.paused:
		return popup.BadgePaused
	case q.On:
		return popup.BadgeQuiet
	}
	return popup.NoBadge
}

// noticeCard turns a notify delivery into its card. It returns an error
// for a kind this version doesn't know, so the server sees it failed.
func noticeCard(d deliveries.Delivery) (popup.Toast, error) {
	t := popup.Toast{Age: "now", Title: d.Title, Body: d.Body}
	if d.Coordinator != "" {
		t.Avatar = '🤖'
	}
	switch d.Kind {
	case "announcement":
		if d.Detail == "ack" {
			t.Buttons = append(t.Buttons, popup.Button{ID: "ack", Label: "Acknowledge"})
			t.Linger = 30 * time.Second
		}
		t.Buttons = append(t.Buttons, popup.Button{ID: "open", Label: "Open"})
	case "mention":
		t.Buttons = []popup.Button{{ID: "approve", Emoji: '👍', Label: "Approve"}, {ID: "open", Label: "Open chat"}}
		t.Linger = 20 * time.Second
	case "paused":
		t.Buttons = []popup.Button{{ID: "resume", Label: "Resume"}, {ID: "open", Label: "Open coordinator"}}
		t.Linger = 20 * time.Second
	case "wake_problem":
		t.Buttons = []popup.Button{{ID: "open", Label: "Open coordinator"}}
		t.Linger = 30 * time.Second
	case "lawbook_rejected":
		t.Buttons = []popup.Button{{ID: "open", Label: "Open lawbook"}}
		t.Linger = 30 * time.Second
	default:
		return t, errors.New("unknown notice kind " + d.Kind)
	}
	return t, nil
}

func (a *App) showNotice(d deliveries.Delivery) error {
	t, err := noticeCard(d)
	if err != nil {
		return err
	}
	t.Badge = a.badge()
	a.Log.Info("card", "kind", d.Kind, "wake", d.WakeID, "title", d.Title)
	return a.os.Cards.Show(t, func(id string) { a.noticeClick(d, id) })
}

// webLink joins the server's web address and a path from a notice. Only a
// plain path on the same site is opened.
func (a *App) webLink(p string) (string, bool) {
	a.mu.Lock()
	base := a.cfg.Backend
	a.mu.Unlock()
	if base == "" || !strings.HasPrefix(p, "/") || strings.HasPrefix(p, "//") || strings.ContainsAny(p, "\\\r\n") {
		return "", false
	}
	u, err := url.Parse(base)
	if err != nil || u.Scheme != "https" && u.Scheme != "http" {
		return "", false
	}
	q, err := url.Parse(p)
	if err != nil || q.Scheme != "" || q.Host != "" {
		return "", false
	}
	u.Path = path.Join(u.Path, q.Path)
	u.RawQuery, u.Fragment = q.RawQuery, q.Fragment
	return u.String(), true
}

func (a *App) noticeClick(d deliveries.Delivery, id string) {
	if id == "" || id == "open" {
		if link, ok := a.webLink(d.Link); ok {
			if err := a.os.Desktop.Open(link); err != nil {
				a.Log.Warn("open link", "err", err)
			}
		}
		return
	}
	a.mu.Lock()
	be := a.be
	a.mu.Unlock()
	if be == nil {
		a.toast("dittoSPACE", "This PC isn't connected right now, so that didn't go through.")
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := be.Action(ctx, d.WakeID, id); err != nil {
		a.Log.Warn("card action", "wake", d.WakeID, "action", id, "err", err)
		a.toast("dittoSPACE", "That didn't go through: "+err.Error())
		return
	}
	a.Log.Info("card action", "wake", d.WakeID, "action", id)
	if id == "resume" {
		go a.fetchCoordinators(a.ctx)
	}
}

// quietCard shows "Quiet mode on" when a game turns quiet mode on by
// itself. A card that can't show at once (the game is full screen) is
// dropped: the tray icon says it anyway.
func (a *App) quietCard(s quiet.State) {
	a.mu.Lock()
	was := a.lastQuiet
	a.lastQuiet = s
	a.mu.Unlock()
	if !s.On || (was.On && was.Reason == s.Reason && was.Detail == s.Detail) {
		return
	}
	var what string
	switch s.Reason {
	case quiet.ReasonGame:
		what = gameName(s.Detail) + " is running."
	case quiet.ReasonSteam:
		what = "A Steam game is running."
	default:
		return // turned on by hand: no card
	}
	t := popup.Toast{Badge: popup.BadgeQuiet, Age: "now", Title: "Quiet mode on",
		Body:    what + " Coordinators skip heavy local builds.",
		Buttons: []popup.Button{{ID: "off", Label: "Turn off"}}, DropIfHeld: true}
	if a.os.Cards == nil {
		return
	}
	_ = a.os.Cards.Show(t, func(id string) {
		if id == "off" {
			a.quietOff()
		}
	})
}

// quietOff is the owner turning quiet mode off: manual quiet ends, and a
// running game no longer keeps it on (until the next game starts).
func (a *App) quietOff() {
	a.quiet.Dismiss()
}

// gameName turns "factorio.exe" into "Factorio".
func gameName(exe string) string {
	n := strings.TrimSuffix(path.Base(strings.ReplaceAll(exe, "\\", "/")), ".exe")
	n = strings.TrimSuffix(n, ".EXE")
	if n == "" {
		return "A game"
	}
	return strings.ToUpper(n[:1]) + n[1:]
}
