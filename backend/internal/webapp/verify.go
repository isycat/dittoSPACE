package webapp

import (
	"context"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

// SessionKeysURL serves the certificates that sign Firebase session cookies
// (https://firebase.google.com/docs/auth/admin/manage-cookies, "Verify
// session cookies using a third-party JWT library").
const SessionKeysURL = "https://www.googleapis.com/identitytoolkit/v3/relyingparty/publicKeys"

// ErrNoSession means the request has no valid session cookie of a member.
var ErrNoSession = errors.New("not signed in")

// Verifier checks the __session cookie that POST /api/session set, and maps
// it to a member of members.yaml. Shared by every /api route and by
// /items/*.md.
type Verifier struct {
	Project string // Firebase project id: the cookie's audience
	Members []config.Member
	KeysURL string // default SessionKeysURL; tests override it
	HTTP    *http.Client
	Now     func() time.Time

	mu      sync.Mutex
	keys    map[string]*rsa.PublicKey
	expires time.Time
}

func (v *Verifier) now() time.Time {
	if v.Now != nil {
		return v.Now()
	}
	return time.Now()
}

type sessionClaims struct {
	jwt.RegisteredClaims
	Email         string `json:"email"`
	EmailVerified bool   `json:"email_verified"`
	Picture       string `json:"picture"`
	Firebase      struct {
		Identities map[string][]any `json:"identities"`
	} `json:"firebase"`
}

// Member returns the signed-in member behind a request.
func (v *Verifier) Member(r *http.Request) (config.Member, error) {
	m, _, err := v.signIn(r)
	return m, err
}

// SignIn is what the session says about how the member signed in. It is
// never used for the display name: that comes from the member record.
type SignIn struct {
	Providers []string // e.g. google.com, github.com
	Email     string
	Picture   string // provider photo URL, if any
}

func (v *Verifier) signIn(r *http.Request) (config.Member, SignIn, error) {
	c, err := r.Cookie("__session")
	if err != nil || c.Value == "" {
		return config.Member{}, SignIn{}, ErrNoSession
	}
	var cl sessionClaims
	_, err = jwt.ParseWithClaims(c.Value, &cl, func(t *jwt.Token) (any, error) {
		kid, _ := t.Header["kid"].(string)
		return v.key(r.Context(), kid)
	}, jwt.WithValidMethods([]string{"RS256"}), jwt.WithAudience(v.Project),
		jwt.WithIssuer("https://session.firebase.google.com/"+v.Project), jwt.WithExpirationRequired(),
		jwt.WithIssuedAt(), jwt.WithTimeFunc(v.now), jwt.WithLeeway(time.Minute))
	if err != nil {
		return config.Member{}, SignIn{}, fmt.Errorf("%w: %v", ErrNoSession, err)
	}
	if m, ok := matchMember(v.Members, cl); ok {
		si := SignIn{Email: cl.Email, Picture: cl.Picture}
		for p := range cl.Firebase.Identities {
			if p != "email" {
				si.Providers = append(si.Providers, p)
			}
		}
		slices.Sort(si.Providers)
		return m, si, nil
	}
	return config.Member{}, SignIn{}, fmt.Errorf("%w: not a member", ErrNoSession)
}

// matchMember uses the same rules as sign-in: verified email from a Google or
// GitHub sign-in, or GitHub by numeric id.
func matchMember(ms []config.Member, cl sessionClaims) (config.Member, bool) {
	gh := map[string]bool{}
	for _, x := range cl.Firebase.Identities["github.com"] {
		gh[fmt.Sprint(x)] = true
	}
	for _, m := range ms {
		if m.Google != "" && cl.EmailVerified && strings.EqualFold(m.Google, cl.Email) && (len(cl.Firebase.Identities["google.com"]) > 0 || len(gh) > 0) {
			return m, true
		}
		if m.GitHubID != 0 && gh[strconv.FormatInt(m.GitHubID, 10)] {
			return m, true
		}
	}
	return config.Member{}, false
}

var maxAgeRe = regexp.MustCompile(`max-age=(\d+)`)

func (v *Verifier) key(ctx context.Context, kid string) (*rsa.PublicKey, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if k := v.keys[kid]; k != nil && v.now().Before(v.expires) {
		return k, nil
	}
	if err := v.fetchLocked(ctx); err != nil {
		return nil, err
	}
	if k := v.keys[kid]; k != nil {
		return k, nil
	}
	return nil, errors.New("unknown key id")
}

func (v *Verifier) fetchLocked(ctx context.Context) error {
	u := v.KeysURL
	if u == "" {
		u = SessionKeysURL
	}
	hc := v.HTTP
	if hc == nil {
		hc = &http.Client{Timeout: 10 * time.Second}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return err
	}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("session keys: HTTP %d", resp.StatusCode)
	}
	var certs map[string]string
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&certs); err != nil {
		return err
	}
	keys := map[string]*rsa.PublicKey{}
	for kid, p := range certs {
		b, _ := pem.Decode([]byte(p))
		if b == nil {
			continue
		}
		cert, err := x509.ParseCertificate(b.Bytes)
		if err != nil {
			continue
		}
		if k, ok := cert.PublicKey.(*rsa.PublicKey); ok {
			keys[kid] = k
		}
	}
	ttl := time.Hour
	if m := maxAgeRe.FindStringSubmatch(resp.Header.Get("Cache-Control")); m != nil {
		if s, err := strconv.Atoi(m[1]); err == nil && s > 0 {
			ttl = time.Duration(s) * time.Second
		}
	}
	v.keys, v.expires = keys, v.now().Add(ttl)
	return nil
}

type memberKey struct{}

// MemberFrom returns the member that Require put in the context.
func MemberFrom(ctx context.Context) (config.Member, bool) {
	m, ok := ctx.Value(memberKey{}).(config.Member)
	return m, ok
}

// Require lets only signed-in members through. Writes must also send
// Content-Type: application/json, which a cross-site form cannot.
func (v *Verifier) Require(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		m, si, err := v.signIn(r)
		if err != nil {
			reply(w, http.StatusUnauthorized, map[string]any{"error": "not_signed_in"})
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead &&
			!slices.Contains([]string{"application/json"}, strings.TrimSpace(strings.Split(r.Header.Get("Content-Type"), ";")[0])) {
			reply(w, http.StatusUnsupportedMediaType, map[string]any{"error": "json_only"})
			return
		}
		ctx := context.WithValue(r.Context(), memberKey{}, m)
		h.ServeHTTP(w, r.WithContext(context.WithValue(ctx, signInKey{}, si)))
	})
}

// IDTokenKeysURL serves the certificates that sign Firebase ID tokens
// (https://firebase.google.com/docs/auth/admin/verify-id-tokens, "Verify ID
// tokens using a third-party JWT library").
const IDTokenKeysURL = "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com"

// ParseIDToken checks a Firebase ID token (RS256, issuer
// https://securetoken.google.com/<project>, audience <project>) into cl.
// Use a Verifier whose KeysURL is IDTokenKeysURL.
func (v *Verifier) ParseIDToken(ctx context.Context, raw string, cl jwt.Claims) error {
	_, err := jwt.ParseWithClaims(raw, cl, func(t *jwt.Token) (any, error) {
		kid, _ := t.Header["kid"].(string)
		return v.key(ctx, kid)
	}, jwt.WithValidMethods([]string{"RS256"}), jwt.WithAudience(v.Project),
		jwt.WithIssuer("https://securetoken.google.com/"+v.Project), jwt.WithExpirationRequired(),
		jwt.WithIssuedAt(), jwt.WithTimeFunc(v.now), jwt.WithLeeway(time.Minute))
	return err
}

type signInKey struct{}

// SignInFrom returns how the member that Require let through signed in.
func SignInFrom(ctx context.Context) SignIn {
	si, _ := ctx.Value(signInKey{}).(SignIn)
	return si
}

// WithMember puts a member in the context as Require does (tests and
// handlers composed outside Require).
func WithMember(ctx context.Context, m config.Member) context.Context {
	return context.WithValue(ctx, memberKey{}, m)
}

// WithSignIn puts sign-in details in the context as Require does (tests).
func WithSignIn(ctx context.Context, si SignIn) context.Context {
	return context.WithValue(ctx, signInKey{}, si)
}
