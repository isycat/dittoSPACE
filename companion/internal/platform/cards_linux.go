//go:build linux

package platform

import (
	"sync"

	"github.com/godbus/dbus/v5"
	"github.com/isycat/dittoSPACE/companion/internal/popup"
)

// dbusCards shows cards as desktop notifications with action buttons
// (org.freedesktop.Notifications "actions"); the notification server
// draws them. ActionInvoked brings the button press back.
// [V] https://specifications.freedesktop.org/notification-spec/latest/protocol.html
type dbusCards struct{}

var (
	cardsMu   sync.Mutex
	cardsConn *dbus.Conn
	cardsCB   = map[uint32]func(string){}
)

func cardsBus() (*dbus.Conn, error) {
	cardsMu.Lock()
	defer cardsMu.Unlock()
	if cardsConn != nil {
		return cardsConn, nil
	}
	conn, err := dbus.ConnectSessionBus()
	if err != nil {
		return nil, err
	}
	if err := conn.AddMatchSignal(dbus.WithMatchInterface("org.freedesktop.Notifications")); err != nil {
		conn.Close()
		return nil, err
	}
	ch := make(chan *dbus.Signal, 16)
	conn.Signal(ch)
	go func() {
		for sig := range ch {
			if len(sig.Body) < 2 {
				continue
			}
			id, _ := sig.Body[0].(uint32)
			cardsMu.Lock()
			cb := cardsCB[id]
			switch sig.Name {
			case "org.freedesktop.Notifications.ActionInvoked", "org.freedesktop.Notifications.NotificationClosed":
				delete(cardsCB, id)
			}
			cardsMu.Unlock()
			if sig.Name == "org.freedesktop.Notifications.ActionInvoked" && cb != nil {
				key, _ := sig.Body[1].(string)
				if key == "default" {
					key = ""
				}
				go cb(key)
			}
		}
	}()
	cardsConn = conn
	return conn, nil
}

func (dbusCards) Show(t popup.Toast, onClick func(string)) error {
	conn, err := cardsBus()
	if err != nil {
		return err
	}
	actions := []string{"default", "Open"}
	for _, b := range t.Buttons {
		label := b.Label
		if b.Emoji != 0 {
			label = string(b.Emoji) + " " + label
		}
		actions = append(actions, b.ID, label)
	}
	title := t.Title
	if t.Avatar != 0 {
		title = string(t.Avatar) + " " + title
	}
	var id uint32
	err = conn.Object("org.freedesktop.Notifications", "/org/freedesktop/Notifications").Call(
		"org.freedesktop.Notifications.Notify", 0, "dittoSPACE", uint32(0), "", title, t.Body, actions,
		map[string]dbus.Variant{}, int32(-1)).Store(&id)
	if err != nil {
		return err
	}
	if onClick != nil {
		cardsMu.Lock()
		cardsCB[id] = onClick
		cardsMu.Unlock()
	}
	return nil
}
