package app

import (
	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

// Creds is everything secret the companion keeps, stored as one DPAPI blob
// (cred.bin). Runtime tokens are plaintext only here and in the runtime's
// own config; the backend has only their hashes (spec §3.3).
type Creds struct {
	RefreshToken string            `yaml:"refresh_token"`
	Device       string            `yaml:"device"`
	Runtimes     []string          `yaml:"runtimes,omitempty"`
	Tokens       map[string]string `yaml:"tokens,omitempty"` // runtime -> dsp_ token
}

func loadCreds(s platform.SecretStore) (Creds, error) {
	b, err := s.Load()
	if err != nil {
		return Creds{}, err
	}
	var c Creds
	return c, yaml.Unmarshal(b, &c)
}

func saveCreds(s platform.SecretStore, c Creds) error {
	b, err := yaml.Marshal(c)
	if err != nil {
		return err
	}
	return s.Save(b)
}
