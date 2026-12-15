package authz

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"fmt"
	"os"
)

// Keys holds the ES256 signing key (access tokens, DCR client ids) and an
// AES-GCM key for secrets at rest (Claude wake-task tokens). In production
// both come from the one Secret Manager YAML secret (spec §2.1); the stub
// reads or creates a PEM file.
type Keys struct {
	Sign *ecdsa.PrivateKey
	aead cipher.AEAD
}

// LoadOrCreateKeys reads a PKCS#8 PEM EC key from path, creating it (0600)
// if missing.
func LoadOrCreateKeys(path string) (*Keys, error) {
	b, err := os.ReadFile(path)
	if os.IsNotExist(err) {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, err
		}
		der, err := x509.MarshalPKCS8PrivateKey(k)
		if err != nil {
			return nil, err
		}
		pemb := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
		if err := os.WriteFile(path, pemb, 0o600); err != nil {
			return nil, err
		}
		return NewKeys(k)
	}
	if err != nil {
		return nil, err
	}
	return ParseKeysPEM(b)
}

// ParseKeysPEM reads a PKCS#8 PEM P-256 key (e.g. from the Secret Manager
// YAML secret).
func ParseKeysPEM(b []byte) (*Keys, error) {
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, errors.New("signing key: no PEM block")
	}
	pk, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		return nil, err
	}
	k, ok := pk.(*ecdsa.PrivateKey)
	if !ok || k.Curve != elliptic.P256() {
		return nil, errors.New("signing key: want P-256 EC key")
	}
	return NewKeys(k)
}

func NewKeys(k *ecdsa.PrivateKey) (*Keys, error) {
	d, err := k.Bytes()
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(append([]byte("dittospace-enc-v1:"), d...))
	blk, err := aes.NewCipher(sum[:])
	if err != nil {
		return nil, err
	}
	g, err := cipher.NewGCM(blk)
	if err != nil {
		return nil, err
	}
	return &Keys{Sign: k, aead: g}, nil
}

func (k *Keys) Encrypt(plain string) (string, error) {
	nonce := make([]byte, k.aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	out := k.aead.Seal(nonce, nonce, []byte(plain), nil)
	return base64.RawStdEncoding.EncodeToString(out), nil
}

func (k *Keys) Decrypt(enc string) (string, error) {
	b, err := base64.RawStdEncoding.DecodeString(enc)
	if err != nil {
		return "", err
	}
	n := k.aead.NonceSize()
	if len(b) < n {
		return "", fmt.Errorf("ciphertext too short")
	}
	p, err := k.aead.Open(nil, b[:n], b[n:], nil)
	return string(p), err
}
