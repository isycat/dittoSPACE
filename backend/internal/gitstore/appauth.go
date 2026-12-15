package gitstore

import (
	"context"
	"crypto/rsa"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

// AppAuth mints installation access tokens for the dittospace-data GitHub
// App (spec §7). The installation is looked up from the repo, so only the
// App id and its private key are configured. Tokens last an hour; one is
// reused until 5 minutes before it expires.
type AppAuth struct {
	AppID       int64
	Key         *rsa.PrivateKey
	Owner, Repo string
	BaseURL     string // default https://api.github.com
	HTTP        *http.Client
	Now         func() time.Time

	mu      sync.Mutex
	inst    int64
	token   string
	expires time.Time
}

// ParseAppKey reads the App's PEM private key (PKCS#1, as GitHub issues it).
func ParseAppKey(pem []byte) (*rsa.PrivateKey, error) {
	return jwt.ParseRSAPrivateKeyFromPEM(pem)
}

func (a *AppAuth) now() time.Time {
	if a.Now != nil {
		return a.Now()
	}
	return time.Now()
}

func (a *AppAuth) appJWT() (string, error) {
	n := a.now()
	return jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.RegisteredClaims{
		Issuer:    strconv.FormatInt(a.AppID, 10),
		IssuedAt:  jwt.NewNumericDate(n.Add(-60 * time.Second)),
		ExpiresAt: jwt.NewNumericDate(n.Add(9 * time.Minute)),
	}).SignedString(a.Key)
}

func (a *AppAuth) call(ctx context.Context, method, path, bearer string, out any) error {
	base := a.BaseURL
	if base == "" {
		base = "https://api.github.com"
	}
	req, err := http.NewRequestWithContext(ctx, method, base+path, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("X-GitHub-Api-Version", "2022-11-28")
	req.Header.Set("Authorization", "Bearer "+bearer)
	hc := a.HTTP
	if hc == nil {
		hc = &http.Client{Timeout: 15 * time.Second}
	}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode >= 300 {
		return &ghError{resp.StatusCode, strings.TrimSpace(string(b))}
	}
	return json.Unmarshal(b, out)
}

// Token returns a valid installation token (GitHub.Token).
func (a *AppAuth) Token(ctx context.Context) (string, error) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.token != "" && a.now().Before(a.expires.Add(-5*time.Minute)) {
		return a.token, nil
	}
	j, err := a.appJWT()
	if err != nil {
		return "", err
	}
	if a.inst == 0 {
		var in struct {
			ID int64 `json:"id"`
		}
		if err := a.call(ctx, http.MethodGet, "/repos/"+a.Owner+"/"+a.Repo+"/installation", j, &in); err != nil {
			return "", fmt.Errorf("data app is not installed on %s/%s: %w", a.Owner, a.Repo, err)
		}
		a.inst = in.ID
	}
	var t struct {
		Token     string    `json:"token"`
		ExpiresAt time.Time `json:"expires_at"`
	}
	if err := a.call(ctx, http.MethodPost, "/app/installations/"+strconv.FormatInt(a.inst, 10)+"/access_tokens", j, &t); err != nil {
		return "", err
	}
	a.token, a.expires = t.Token, t.ExpiresAt
	return a.token, nil
}
