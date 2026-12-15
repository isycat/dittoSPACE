// Package fbauth signs the companion in to Firebase Auth as a scoped user and
// keeps a fresh ID token (spec §3.4 step 5).
//
// It uses the Firebase Auth REST API, so no service account key is ever on
// the PC (review G2):
//   - custom token -> ID + refresh token:
//     POST https://identitytoolkit.googleapis.com/v1/accounts:signInWithCustomToken?key=API_KEY
//   - refresh token -> new ID token:
//     POST https://securetoken.googleapis.com/v1/token?key=API_KEY
//
// [V] https://firebase.google.com/docs/reference/rest/auth (sections "Exchange
// custom token for an ID and refresh token" and "Exchange a refresh token for
// an ID token"). ID tokens last one hour.
//
// The emulator serves the same paths under http://HOST:PORT/ (e.g.
// http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/...).
// [V] https://firebase.google.com/docs/emulator-suite/connect_auth (REST).
package fbauth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/oauth2"
)

// Client talks to Firebase Auth.
type Client struct {
	APIKey string
	// Emulator is host:port of the Auth emulator; empty means production.
	Emulator string
	HTTP     *http.Client
	Now      func() time.Time
}

// Token is one ID token with its refresh token.
type Token struct {
	IDToken      string
	RefreshToken string
	UID          string
	Expiry       time.Time
}

// ErrRevoked means the refresh token no longer works (unpaired, user
// disabled or tokens revoked). The companion must be paired again.
var ErrRevoked = errors.New("fbauth: refresh token revoked or invalid; pair again")

func (c *Client) base(host string) string {
	if c.Emulator != "" {
		return "http://" + c.Emulator + "/" + host
	}
	return "https://" + host
}

func (c *Client) httpc() *http.Client {
	if c.HTTP != nil {
		return c.HTTP
	}
	return &http.Client{Timeout: 20 * time.Second}
}

func (c *Client) now() time.Time {
	if c.Now != nil {
		return c.Now()
	}
	return time.Now()
}

// SignInWithCustomToken exchanges a custom token minted by the backend for an
// ID token and a refresh token.
func (c *Client) SignInWithCustomToken(ctx context.Context, customToken string) (Token, error) {
	body, _ := json.Marshal(map[string]any{"token": customToken, "returnSecureToken": true})
	u := c.base("identitytoolkit.googleapis.com") + "/v1/accounts:signInWithCustomToken?key=" + url.QueryEscape(c.APIKey)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, strings.NewReader(string(body)))
	if err != nil {
		return Token{}, err
	}
	req.Header.Set("Content-Type", "application/json")
	var out struct {
		IDToken      string `json:"idToken"`
		RefreshToken string `json:"refreshToken"`
		ExpiresIn    string `json:"expiresIn"`
	}
	if err := c.do(req, &out); err != nil {
		return Token{}, err
	}
	t := Token{IDToken: out.IDToken, RefreshToken: out.RefreshToken, Expiry: c.expiry(out.ExpiresIn)}
	t.UID = uidFromJWT(out.IDToken)
	return t, nil
}

// Refresh exchanges a refresh token for a new ID token.
func (c *Client) Refresh(ctx context.Context, refreshToken string) (Token, error) {
	form := url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refreshToken}}
	u := c.base("securetoken.googleapis.com") + "/v1/token?key=" + url.QueryEscape(c.APIKey)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, strings.NewReader(form.Encode()))
	if err != nil {
		return Token{}, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	var out struct {
		IDToken      string `json:"id_token"`
		RefreshToken string `json:"refresh_token"`
		ExpiresIn    string `json:"expires_in"`
		UserID       string `json:"user_id"`
	}
	if err := c.do(req, &out); err != nil {
		return Token{}, err
	}
	return Token{IDToken: out.IDToken, RefreshToken: out.RefreshToken, UID: out.UserID, Expiry: c.expiry(out.ExpiresIn)}, nil
}

func (c *Client) expiry(s string) time.Time {
	n, err := strconv.Atoi(s)
	if err != nil || n <= 0 {
		n = 3600
	}
	return c.now().Add(time.Duration(n) * time.Second)
}

func (c *Client) do(req *http.Request, out any) error {
	resp, err := c.httpc().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		var e struct {
			Error struct {
				Message string `json:"message"`
			} `json:"error"`
		}
		_ = json.Unmarshal(b, &e)
		switch e.Error.Message {
		// Error codes listed on the REST reference page above.
		case "TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN":
			return fmt.Errorf("%w (%s)", ErrRevoked, e.Error.Message)
		}
		return fmt.Errorf("fbauth: HTTP %d: %s", resp.StatusCode, e.Error.Message)
	}
	return json.Unmarshal(b, out)
}

// TokenSource is an oauth2.TokenSource that hands out the Firebase ID token
// as the bearer token, refreshing it 5 minutes before it expires. The
// Firestore client sends it on every RPC; Firestore checks it against the
// security rules like any signed-in web user [I: proof 3].
type TokenSource struct {
	c       *Client
	mu      sync.Mutex
	tok     Token
	onSaved func(refreshToken string) error
}

// NewTokenSource starts from a refresh token (read from the credential
// store). onRotate, if set, is called whenever Firebase returns a new refresh
// token so it can be saved again.
func NewTokenSource(c *Client, refreshToken string, onRotate func(string) error) *TokenSource {
	return &TokenSource{c: c, tok: Token{RefreshToken: refreshToken}, onSaved: onRotate}
}

// Token implements oauth2.TokenSource.
func (s *TokenSource) Token() (*oauth2.Token, error) {
	t, err := s.IDToken(context.Background())
	if err != nil {
		return nil, err
	}
	return &oauth2.Token{AccessToken: t.IDToken, TokenType: "Bearer", Expiry: t.Expiry}, nil
}

// IDToken returns a valid ID token, refreshing when needed.
func (s *TokenSource) IDToken(ctx context.Context) (Token, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.tok.IDToken != "" && s.c.now().Before(s.tok.Expiry.Add(-5*time.Minute)) {
		return s.tok, nil
	}
	nt, err := s.c.Refresh(ctx, s.tok.RefreshToken)
	if err != nil {
		return Token{}, err
	}
	if nt.RefreshToken != "" && nt.RefreshToken != s.tok.RefreshToken && s.onSaved != nil {
		if err := s.onSaved(nt.RefreshToken); err != nil {
			return Token{}, fmt.Errorf("fbauth: save rotated refresh token: %w", err)
		}
	}
	if nt.RefreshToken == "" {
		nt.RefreshToken = s.tok.RefreshToken
	}
	s.tok = nt
	return nt, nil
}

// Invalidate forces a refresh on the next call (e.g. after resume from sleep
// or after an UNAUTHENTICATED error).
func (s *TokenSource) Invalidate() {
	s.mu.Lock()
	s.tok.IDToken = ""
	s.mu.Unlock()
}

// uidFromJWT reads the user_id/sub claim without verifying the token; the
// value is only used for logs and display.
func uidFromJWT(tok string) string {
	claims, err := Claims(tok)
	if err != nil {
		return ""
	}
	if s, ok := claims["user_id"].(string); ok {
		return s
	}
	s, _ := claims["sub"].(string)
	return s
}
