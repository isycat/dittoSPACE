package fbauth

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
)

// Claims decodes a JWT payload WITHOUT verifying the signature. Use it only
// for display and for local checks of tokens we received over HTTPS from
// Google; never to make a trust decision.
func Claims(tok string) (map[string]any, error) {
	parts := strings.Split(tok, ".")
	if len(parts) < 2 {
		return nil, errors.New("fbauth: not a JWT")
	}
	b, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return nil, err
	}
	var m map[string]any
	return m, json.Unmarshal(b, &m)
}

// UnsignedJWT builds an alg "none" JWT. The Firebase emulators accept such
// tokens; production never does. Tests use it to play the backend's part
// (minting a custom token) without a service account.
func UnsignedJWT(claims map[string]any) string {
	h, _ := json.Marshal(map[string]string{"alg": "none", "typ": "JWT"})
	p, _ := json.Marshal(claims)
	return base64.RawURLEncoding.EncodeToString(h) + "." + base64.RawURLEncoding.EncodeToString(p) + "."
}
