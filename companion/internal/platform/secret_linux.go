//go:build linux

package platform

import (
	"encoding/base64"
	"errors"
	"log/slog"
	"os"

	"github.com/zalando/go-keyring"
)

// keyringStore uses the Secret Service API (GNOME Keyring, KWallet) over
// D-Bus, and falls back to a 0600 file when no keyring is running (spec
// §6.0).
// [V] https://specifications.freedesktop.org/secret-service-spec/latest/
type keyringStore struct{ file *FileSecretStore }

const keyringService, keyringUser = "dittoSPACE companion", "device"

func (k keyringStore) available() bool { return os.Getenv("DBUS_SESSION_BUS_ADDRESS") != "" }

func (k keyringStore) Save(secret []byte) error {
	if k.available() {
		err := keyring.Set(keyringService, keyringUser, base64.StdEncoding.EncodeToString(secret))
		if err == nil {
			_ = k.file.Delete()
			return nil
		}
		slog.Warn("secret service unavailable, using a 0600 file", "err", err)
	}
	return k.file.Save(secret)
}

func (k keyringStore) Load() ([]byte, error) {
	if k.available() {
		s, err := keyring.Get(keyringService, keyringUser)
		if err == nil {
			return base64.StdEncoding.DecodeString(s)
		}
		if !errors.Is(err, keyring.ErrNotFound) {
			slog.Warn("secret service read failed, trying the file", "err", err)
		}
	}
	return k.file.Load()
}

func (k keyringStore) Delete() error {
	if k.available() {
		if err := keyring.Delete(keyringService, keyringUser); err != nil && !errors.Is(err, keyring.ErrNotFound) {
			slog.Warn("secret service delete failed", "err", err)
		}
	}
	return k.file.Delete()
}
