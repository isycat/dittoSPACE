// Package credstore keeps the companion's Firebase refresh token on disk
// (spec §3.4 step 5, §6.6): %APPDATA%\dittoSPACE\cred.bin, encrypted with
// Windows DPAPI in user scope so only this Windows user can read it.
//
// [V] CryptProtectData:
// https://learn.microsoft.com/en-us/windows/win32/api/dpapi/nf-dpapi-cryptprotectdata
//
// On other systems (Linux CI, tests) the bytes are stored unencrypted with
// mode 0600. That build is for development only; the release is Windows.
package credstore

import (
	"errors"
	"os"
	"path/filepath"
)

// ErrNotPaired means no credential is stored yet.
var ErrNotPaired = errors.New("credstore: not paired")

// Store reads and writes one secret file.
type Store struct{ Path string }

// Save encrypts and writes secret atomically.
func (s Store) Save(secret []byte) error {
	enc, err := protect(secret)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(s.Path), 0o700); err != nil {
		return err
	}
	tmp := s.Path + ".tmp"
	if err := os.WriteFile(tmp, enc, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.Path)
}

// Load reads and decrypts the secret.
func (s Store) Load() ([]byte, error) {
	b, err := os.ReadFile(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, ErrNotPaired
	}
	if err != nil {
		return nil, err
	}
	return unprotect(b)
}

// Delete removes the secret (unpair).
func (s Store) Delete() error {
	err := os.Remove(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}
