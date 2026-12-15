package platform

import (
	"errors"
	"os"
	"path/filepath"
)

// stdPaths uses Go's per-OS user dirs: %APPDATA% / %LOCALAPPDATA% on
// Windows, $XDG_CONFIG_HOME / $XDG_CACHE_HOME on Linux.
type stdPaths struct{}

func (stdPaths) ConfigDir() (string, error) {
	d, err := os.UserConfigDir()
	return filepath.Join(d, "dittoSPACE"), err
}

func (stdPaths) LogDir() (string, error) {
	d, err := os.UserCacheDir()
	return filepath.Join(d, "dittoSPACE", "logs"), err
}

// CodexConfig is ~/.codex/config.toml (CODEX_HOME overrides the folder).
func (stdPaths) CodexConfig() (string, error) {
	if h := os.Getenv("CODEX_HOME"); h != "" {
		return filepath.Join(h, "config.toml"), nil
	}
	home, err := os.UserHomeDir()
	return filepath.Join(home, ".codex", "config.toml"), err
}

// GeminiConfigDir is ~/.gemini/config on every OS [V sidecars page].
func (stdPaths) GeminiConfigDir() (string, error) {
	home, err := os.UserHomeDir()
	return filepath.Join(home, ".gemini", "config"), err
}

// FileSecretStore keeps the secret in a file, passed through protect and
// unprotect (DPAPI on Windows; identity elsewhere, where the file's 0600
// mode is the only protection and it is used only as a fallback).
type FileSecretStore struct {
	Path               string
	protect, unprotect func([]byte) ([]byte, error)
}

func identity(b []byte) ([]byte, error) { return append([]byte(nil), b...), nil }

// NewPlainFileStore is the unencrypted 0600 fallback.
func NewPlainFileStore(path string) *FileSecretStore {
	return &FileSecretStore{Path: path, protect: identity, unprotect: identity}
}

func (s *FileSecretStore) Save(secret []byte) error {
	enc, err := s.protect(secret)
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

func (s *FileSecretStore) Load() ([]byte, error) {
	b, err := os.ReadFile(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, ErrNoSecret
	}
	if err != nil {
		return nil, err
	}
	return s.unprotect(b)
}

func (s *FileSecretStore) Delete() error {
	err := os.Remove(s.Path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

func secretPath() string {
	d, err := (stdPaths{}).ConfigDir()
	if err != nil {
		d = "."
	}
	return filepath.Join(d, "cred.bin")
}
