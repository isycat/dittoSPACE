// Package pairing implements companion pairing with no open ports (spec §3.4).
//
//  1. Begin makes a PKCE verifier and the browser URL
//     https://<host>/pair?device=<id>&challenge=<S256>&name=<PC name>.
//  2. The owner approves in the browser, which redirects to
//     dittospace://paired?code=<one-time code>. Windows starts a second
//     companion instance for that URI; it hands the URI to the running one
//     over a named pipe (package single) and exits.
//  3. Finish POSTs code + verifier to /pair/token and gets a Firebase custom
//     token with claims {companion, device, runtimes}.
//
// PKCE S256 as in RFC 7636 §4.2 [V https://www.rfc-editor.org/rfc/rfc7636#section-4.2].
// The pairing API shape is ours (spec §3.4, §11); the backend side is not
// built yet, so its JSON field names here are the proposal.
package pairing

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Scheme is the URI scheme registered under HKCU at install.
const Scheme = "dittospace"

// Pending is a pairing in progress. It lives only in memory: if the
// companion restarts mid-pairing, the owner starts again.
type Pending struct {
	Backend  string
	Config   ClientConfig
	Device   string
	Verifier string
	URL      string
	Started  time.Time
}

// Begin creates a pending pairing for this PC.
func Begin(backend, device, pcName string) (Pending, error) {
	backend, err := NormalizeBackend(backend)
	if err != nil {
		return Pending{}, err
	}
	if device == "" {
		device = DeviceFromName(pcName)
	}
	if device == "" {
		d, err := randomID(12)
		if err != nil {
			return Pending{}, err
		}
		device = "pc-" + d
	}
	v, err := randomVerifier()
	if err != nil {
		return Pending{}, err
	}
	q := url.Values{"device": {device}, "challenge": {Challenge(v)}, "name": {pcName}}
	return Pending{
		Backend:  backend,
		Device:   device,
		Verifier: v,
		URL:      strings.TrimRight(backend, "/") + "/pair?" + q.Encode(),
		Started:  time.Now(),
	}, nil
}

// DeviceFromName turns the PC name into a stable, readable device id
// ("BABYBUNNY" -> "pc-babybunny"), so runtimes in the backend config can
// name it. companion.yaml `device:` overrides it. Empty if nothing usable.
func DeviceFromName(name string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(name) {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			b.WriteRune(r)
		case r == '-' || r == '_' || r == ' ' || r == '.':
			if b.Len() > 0 {
				b.WriteByte('-')
			}
		}
		if b.Len() >= 48 {
			break
		}
	}
	s := strings.Trim(b.String(), "-")
	if s == "" {
		return ""
	}
	return "pc-" + s
}

// Challenge returns the S256 code challenge for a verifier.
func Challenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func randomVerifier() (string, error) {
	b := make([]byte, 32) // 43 chars after base64url, the RFC 7636 minimum
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

func randomID(n int) (string, error) {
	b := make([]byte, n/2)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// ParseCallback validates a dittospace://paired?code=... URI handed over by
// the second instance. The URI comes from the browser, so it is untrusted:
// only the exact scheme and host are accepted and the code must be short and
// plain.
func ParseCallback(raw string) (code string, err error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return "", err
	}
	if u.Scheme != Scheme || u.Host != "paired" || (u.Path != "" && u.Path != "/") {
		return "", fmt.Errorf("pairing: unexpected URI %q", u.Scheme+"://"+u.Host)
	}
	code = u.Query().Get("code")
	if code == "" || len(code) > 128 {
		return "", errors.New("pairing: missing or oversized code")
	}
	for _, r := range code {
		if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_') {
			return "", errors.New("pairing: code has unexpected characters")
		}
	}
	return code, nil
}

// ParsePairLink validates a dittospace://pair?backend=https://... link, which
// the dittoSPACE web app opens from its "Connect this PC" button. It tells
// the companion which dittoSPACE to pair with, so nothing about a deployment
// is built into the binary. The link comes from a web page, so it is
// untrusted: the caller must still ask the person before using a new backend.
func ParsePairLink(raw string) (backend string, err error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return "", err
	}
	if u.Scheme != Scheme || u.Host != "pair" || (u.Path != "" && u.Path != "/") {
		return "", fmt.Errorf("pairing: unexpected URI %q", u.Scheme+"://"+u.Host)
	}
	return NormalizeBackend(u.Query().Get("backend"))
}

// NormalizeBackend accepts an https origin (plus optional path) and returns
// it without a trailing slash. Plain http is allowed only for localhost.
func NormalizeBackend(raw string) (string, error) {
	if raw == "" || len(raw) > 512 {
		return "", errors.New("pairing: missing or oversized backend")
	}
	b, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	local := b.Hostname() == "localhost" || b.Hostname() == "127.0.0.1"
	if b.Host == "" || b.User != nil || b.RawQuery != "" || b.Fragment != "" ||
		!(b.Scheme == "https" || b.Scheme == "http" && local) {
		return "", fmt.Errorf("pairing: backend must be an https URL, got %q", raw)
	}
	return strings.TrimRight(b.Scheme+"://"+b.Host+b.EscapedPath(), "/"), nil
}

// Result is what /pair/token returns.
type Result struct {
	CustomToken string   `json:"custom_token"`
	Device      string   `json:"device"`
	Runtimes    []string `json:"runtimes"`
}

// Finish exchanges the one-time code for a custom token. Codes expire after
// 15 minutes on the backend (pairings TTL, spec §2.5).
func Finish(ctx context.Context, hc *http.Client, backend string, p Pending, code string) (Result, error) {
	body, _ := json.Marshal(map[string]string{"code": code, "verifier": p.Verifier, "device": p.Device})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(backend, "/")+"/pair/token", bytes.NewReader(body))
	if err != nil {
		return Result{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	if hc == nil {
		hc = &http.Client{Timeout: 20 * time.Second}
	}
	resp, err := hc.Do(req)
	if err != nil {
		return Result{}, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if resp.StatusCode != http.StatusOK {
		return Result{}, fmt.Errorf("pairing: /pair/token HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(b)))
	}
	var r Result
	if err := json.Unmarshal(b, &r); err != nil {
		return Result{}, err
	}
	if r.CustomToken == "" || r.Device != p.Device {
		return Result{}, errors.New("pairing: response missing token or for another device")
	}
	return r, nil
}

const base62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

// NewStaticToken makes a runtime token dsp_<runtime>_<32 base62> (spec §3.3).
// The plaintext goes only into the runtime's config; the backend gets Hash.
func NewStaticToken(runtime string) (string, error) {
	var sb strings.Builder
	sb.WriteString("dsp_" + runtime + "_")
	max := big.NewInt(int64(len(base62)))
	for i := 0; i < 32; i++ {
		n, err := rand.Int(rand.Reader, max)
		if err != nil {
			return "", err
		}
		sb.WriteByte(base62[n.Int64()])
	}
	return sb.String(), nil
}

// Hash is the SHA-256 hex digest stored by the backend in sys/auth.
func Hash(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}
