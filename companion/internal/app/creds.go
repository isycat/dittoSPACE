package app

import (
	"strings"

	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

// Creds is what pairing leaves behind. It lives only in the OS credential
// store, one entry per value, never in a file (owner, 2026-12-15). Runtime
// tokens are plaintext only there and in the runtime's own config; the
// backend has only their hashes (spec §3.3).
type Creds struct {
	RefreshToken string
	Device       string
	Runtimes     []string
	Tokens       map[string]string // runtime -> dsp_ token
}

const (
	keyRefresh  = "refresh_token"
	keyDevice   = "device"
	keyRuntimes = "runtimes"
	keyTokenPfx = "token:"
)

// pairedRuntimes are the runtimes that hold a static token. Antigravity
// signs in over OAuth instead.
var pairedRuntimes = []string{RuntimeCodex}

func loadCreds(s platform.SecretStore) (Creds, error) {
	r, err := s.Get(keyRefresh)
	if err != nil {
		return Creds{}, err
	}
	c := Creds{RefreshToken: r, Tokens: map[string]string{}}
	c.Device, _ = s.Get(keyDevice)
	if rts, _ := s.Get(keyRuntimes); rts != "" {
		c.Runtimes = strings.Split(rts, ",")
	}
	for _, rt := range pairedRuntimes {
		if t, err := s.Get(keyTokenPfx + rt); err == nil {
			c.Tokens[rt] = t
		}
	}
	return c, nil
}

func saveCreds(s platform.SecretStore, c Creds) error {
	for k, v := range map[string]string{keyRefresh: c.RefreshToken, keyDevice: c.Device, keyRuntimes: strings.Join(c.Runtimes, ",")} {
		if err := s.Set(k, v); err != nil {
			return err
		}
	}
	for rt, t := range c.Tokens {
		if err := s.Set(keyTokenPfx+rt, t); err != nil {
			return err
		}
	}
	return nil
}

func deleteCreds(s platform.SecretStore) error {
	var first error
	for _, k := range []string{keyRefresh, keyDevice, keyRuntimes, keyTokenPfx + RuntimeCodex, keyTokenPfx + RuntimeAntigravity} {
		if err := s.Delete(k); err != nil && first == nil {
			first = err
		}
	}
	return first
}
