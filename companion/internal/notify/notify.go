// Package notify shows toasts (spec §6.2): wake failed, agent paused by the
// loop guard, a member mention, a runtime that would not start.
package notify

import "log/slog"

// Toast shows a notification. Title and body come from our own code or from
// ids and enums in deliveries; never from event text.
func Toast(title, body string) {
	slog.Info("toast", "title", title, "body", body)
	if err := show(title, body); err != nil {
		slog.Warn("toast failed", "err", err)
	}
}
