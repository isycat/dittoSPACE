package platform

import (
	"errors"
	"fmt"

	"github.com/zalando/go-keyring"
)

// keyringStore uses the OS credential store through go-keyring:
//   - Windows: Credential Manager (CredWrite/CredRead, generic credentials,
//     per user). [V] https://learn.microsoft.com/en-us/windows/win32/api/wincred/nf-wincred-credwritew
//     Each value is at most 2560 bytes (CRED_MAX_CREDENTIAL_BLOB_SIZE), so
//     every secret has its own key.
//   - Linux: Secret Service API over D-Bus (GNOME Keyring, KWallet).
//     [V] https://specifications.freedesktop.org/secret-service-spec/latest/
//   - macOS: Keychain.
//
// There is no file fallback: with no credential store the companion does
// not pair (owner, 2026-12-15).
type keyringStore struct{}

const keyringService = "dittoSPACE companion"

const probeKey = "probe"

func (keyringStore) Set(key, value string) error {
	if err := keyring.Set(keyringService, key, value); err != nil {
		return fmt.Errorf("credential store: %w", err)
	}
	return nil
}

func (keyringStore) Get(key string) (string, error) {
	v, err := keyring.Get(keyringService, key)
	if errors.Is(err, keyring.ErrNotFound) {
		return "", ErrNoSecret
	}
	if err != nil {
		return "", fmt.Errorf("credential store: %w", err)
	}
	return v, nil
}

func (keyringStore) Delete(key string) error {
	err := keyring.Delete(keyringService, key)
	if err == nil || errors.Is(err, keyring.ErrNotFound) {
		return nil
	}
	return fmt.Errorf("credential store: %w", err)
}

// Available writes and removes a probe entry.
func (k keyringStore) Available() error {
	if err := keyring.Set(keyringService, probeKey, "ok"); err != nil {
		return fmt.Errorf("no OS credential store available (on Linux, start GNOME Keyring or KWallet): %w", err)
	}
	return k.Delete(probeKey)
}
