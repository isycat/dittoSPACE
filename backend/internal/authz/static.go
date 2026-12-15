package authz

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"math/big"
	"strings"
)

const base62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

// MintStatic makes a static token `dsp_<runtime>_<32 base62>` (spec §3.3).
// Only its hash is ever stored; in production the companion mints it and
// sends only the hash.
func MintStatic(runtime string) (string, error) {
	if runtime == "" || strings.ContainsAny(runtime, " _") {
		return "", errors.New("runtime id must be non-empty with no '_' or spaces")
	}
	var sb strings.Builder
	max := big.NewInt(int64(len(base62)))
	for i := 0; i < 32; i++ {
		n, err := rand.Int(rand.Reader, max)
		if err != nil {
			return "", err
		}
		sb.WriteByte(base62[n.Int64()])
	}
	return "dsp_" + runtime + "_" + sb.String(), nil
}

// HashToken is the stored form of any bearer secret (static or refresh).
func HashToken(tok string) string {
	s := sha256.Sum256([]byte(tok))
	return hex.EncodeToString(s[:])
}

// StaticRuntime returns the runtime named inside a static token (unverified).
func StaticRuntime(tok string) (string, bool) {
	if !strings.HasPrefix(tok, "dsp_") {
		return "", false
	}
	rest := tok[4:]
	i := strings.LastIndexByte(rest, '_')
	if i <= 0 || len(rest)-i-1 != 32 {
		return "", false
	}
	return rest[:i], true
}
