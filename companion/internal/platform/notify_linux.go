//go:build linux

package platform

import "github.com/godbus/dbus/v5"

// dbusNotifier uses org.freedesktop.Notifications on the session bus.
// [V] https://specifications.freedesktop.org/notification-spec/latest/protocol.html
type dbusNotifier struct{}

func (dbusNotifier) Register(string, []byte) error { return nil }

func (dbusNotifier) Toast(title, body string) error {
	conn, err := dbus.SessionBus()
	if err != nil {
		return err
	}
	obj := conn.Object("org.freedesktop.Notifications", "/org/freedesktop/Notifications")
	return obj.Call("org.freedesktop.Notifications.Notify", 0,
		"dittoSPACE", uint32(0), "", title, body, []string{}, map[string]dbus.Variant{}, int32(-1)).Err
}
