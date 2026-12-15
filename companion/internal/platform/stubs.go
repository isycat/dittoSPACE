package platform

import (
	"context"
	"github.com/isycat/dittoSPACE/companion/internal/popup"
	"log/slog"
)

// Stubs used where an OS has no implementation yet (spec §6.0: the feature
// is off and the app carries on).

type noURIScheme struct{}

func (noURIScheme) Register(string) error { return ErrUnsupported }

type noAutostart struct{}

func (noAutostart) Set(string, bool) error { return ErrUnsupported }

type noPower struct{}

func (noPower) Subscribe(func(), func()) error { return ErrUnsupported }

type noIdle struct{}

func (noIdle) Subscribe(func(bool)) error { return ErrUnsupported }

type noSteam struct{}

func (noSteam) Watch(context.Context, func(uint32)) error { return ErrUnsupported }

type noForeground struct{}

func (noForeground) Watch(context.Context, []string, func(string, bool)) error {
	return ErrUnsupported
}
func (noForeground) SetGames([]string) {}

// logNotifier writes toasts to the log only (the "log line" fallback).
type logNotifier struct{}

func (logNotifier) Register(string, []byte) error { return nil }

func (logNotifier) Toast(title, body string) error {
	slog.Info("toast", "title", title, "body", body)
	return nil
}

// noPopup: the tray keeps its native menu.
type noPopup struct{}

func (noPopup) Supported() bool                             { return false }
func (noPopup) Refresh(*popup.Menu, map[string]*popup.Menu) {}
func (noPopup) Show(*popup.Menu, map[string]*popup.Menu, func(string)) error {
	return ErrUnsupported
}

// logCards logs cards where there is no card window yet.
type logCards struct{}

func (logCards) Show(t popup.Toast, _ func(string)) error {
	slog.Info("card", "title", t.Title, "body", t.Body)
	return nil
}
