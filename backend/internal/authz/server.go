// Package authz is the backend's own small OAuth 2.1 authorization server
// for MCP clients (spec §3.2) plus static tokens (§3.3).
//
// Stub limits, on purpose:
//   - The owner signs in on the consent page with DS_OWNER_KEY instead of
//     Firebase (no Firebase project exists yet). Replace with the Firebase
//     session cookie check when §3.1 is built.
//   - Grants and static token hashes live in internal/store, not Firestore.
package authz

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/modelcontextprotocol/go-sdk/auth"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/seen"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

const (
	AccessTTL      = 60 * time.Minute
	CodeTTL        = 60 * time.Second
	RefreshIdleTTL = 90 * 24 * time.Hour
	cimdTimeout    = 2 * time.Second
	cimdMaxBytes   = 64 << 10
	cimdCacheTTL   = 10 * time.Minute
)

// Fixed redirect URIs (spec §3.2). Loopback callbacks (any port, any path,
// RFC 8252 §7.3) cover Claude Code and Codex. Antigravity signs in with its
// CIMD client id https://antigravity.google/oauth/client-metadata.json, whose
// only redirect is its hosted callback (https://antigravity.google/docs/mcp).
var fixedRedirects = []string{
	"https://claude.ai/api/mcp/auth_callback",
	"https://chatgpt.com/connector_platform_oauth_redirect",
	"https://antigravity.google/oauth-callback",
}

// CIMD documents are fetched only from these hosts (SSRF guard).
var DefaultCIMDHosts = []string{"claude.ai", "chatgpt.com", "antigravity.google"}

type Server struct {
	Base      string // public origin, no trailing slash, e.g. https://ds.example
	Keys      *Keys
	Store     *store.Store
	Config    *config.Config
	OwnerKey  string // stub stand-in for Firebase owner sign-in
	CIMDHosts []string
	HTTP      *http.Client // for CIMD; nil = default with timeout
	Log       *slog.Logger
	Now       func() time.Time
	// Seen records each verified call as a real use of the runtime.
	Seen *seen.Tracker
	// Member returns the signed-in dittoSPACE member (web session cookie).
	// nil: no web sign-in configured; the consent page then asks for the
	// owner key (headless/local use).
	Member func(r *http.Request) (id, role string, err error)

	mu      sync.Mutex
	codes   map[string]*authCode
	cimd    map[string]cimdEntry
	handoff map[string]handoffCode // runtime + "\x00" + state -> code
}

// handoffCode is a just-issued code that the paired companion may collect
// once, for apps that make the user paste the code (Antigravity): the
// companion passes it to the app so the user only approves. Exchanging it
// still needs the app's own PKCE verifier.
type handoffCode struct {
	code string
	exp  time.Time
}

// TakeCode returns, once, the code issued for runtime with this OAuth
// state in the last CodeTTL.
func (s *Server) TakeCode(runtime, state string) (string, bool) {
	if state == "" {
		return "", false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	k := runtime + "\x00" + state
	h, ok := s.handoff[k]
	delete(s.handoff, k)
	if !ok || s.now().After(h.exp) {
		return "", false
	}
	return h.code, true
}

type authCode struct {
	ClientID, ClientName, Redirect, Challenge, Runtime, Resource string
	Exp                                                          time.Time
}

type cimdEntry struct {
	c   client
	exp time.Time
}

type client struct {
	ID        string
	Name      string
	Redirects []string
}

func (s *Server) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Server) Resource() string { return s.Base + "/mcp" }

// ResourceMetadataURL is what an unauthenticated /mcp call points at.
func (s *Server) ResourceMetadataURL() string {
	return s.Base + "/.well-known/oauth-protected-resource"
}

// Register mounts all OAuth routes on mux.
func (s *Server) Register(mux *http.ServeMux) {
	s.codes = map[string]*authCode{}
	s.cimd = map[string]cimdEntry{}
	prm := http.HandlerFunc(s.protectedResource)
	mux.Handle("GET /.well-known/oauth-protected-resource", prm)
	// RFC 9728 §3.1: path-suffixed form for a resource with a path.
	mux.Handle("GET /.well-known/oauth-protected-resource/mcp", prm)
	mux.Handle("GET /.well-known/oauth-protected-resource/mcp/{rt}", prm)
	mux.HandleFunc("GET /.well-known/oauth-authorization-server", s.asMetadata)
	mux.HandleFunc("POST /oauth/register", s.register)
	mux.HandleFunc("GET /oauth/authorize", s.authorizeGet)
	mux.HandleFunc("POST /oauth/authorize", s.authorizePost)
	mux.HandleFunc("POST /oauth/token", s.token)
	mux.HandleFunc("POST /oauth/revoke", s.revoke)
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func oauthErr(w http.ResponseWriter, code int, e, desc string) {
	writeJSON(w, code, map[string]string{"error": e, "error_description": desc})
}

func (s *Server) protectedResource(w http.ResponseWriter, r *http.Request) {
	res := s.Resource()
	if rt := r.PathValue("rt"); rt != "" {
		if _, ok := s.resourceRuntime(s.ResourceFor(rt)); !ok {
			http.NotFound(w, r)
			return
		}
		res = s.ResourceFor(rt)
	}
	writeJSON(w, 200, map[string]any{
		"resource":                 res,
		"authorization_servers":    []string{s.Base},
		"bearer_methods_supported": []string{"header"},
		"scopes_supported":         []string{"offline_access"},
		"resource_name":            "dittoSPACE",
	})
}

func (s *Server) asMetadata(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]any{
		"issuer":                                         s.Base,
		"authorization_endpoint":                         s.Base + "/oauth/authorize",
		"token_endpoint":                                 s.Base + "/oauth/token",
		"registration_endpoint":                          s.Base + "/oauth/register",
		"revocation_endpoint":                            s.Base + "/oauth/revoke",
		"response_types_supported":                       []string{"code"},
		"grant_types_supported":                          []string{"authorization_code", "refresh_token"},
		"code_challenge_methods_supported":               []string{"S256"},
		"token_endpoint_auth_methods_supported":          []string{"none"},
		"revocation_endpoint_auth_methods_supported":     []string{"none"},
		"scopes_supported":                               []string{"offline_access"},
		"client_id_metadata_document_supported":          true,
		"authorization_response_iss_parameter_supported": true,
	})
}

// RedirectAllowed reports whether uri is on the global allow-list.
func RedirectAllowed(uri string) bool {
	for _, f := range fixedRedirects {
		if uri == f {
			return true
		}
	}
	u, err := url.Parse(uri)
	if err != nil || u.Scheme != "http" || u.RawQuery != "" || u.Fragment != "" || u.User != nil {
		return false
	}
	h := u.Hostname()
	return h == "localhost" || h == "127.0.0.1" || h == "::1"
}

// redirectMatches compares a requested redirect with a registered one,
// ignoring the port for loopback callbacks (RFC 8252 §7.3).
func redirectMatches(registered, requested string) bool {
	if registered == requested {
		return true
	}
	a, err1 := url.Parse(registered)
	b, err2 := url.Parse(requested)
	if err1 != nil || err2 != nil || a.Scheme != "http" || b.Scheme != "http" {
		return false
	}
	return a.Hostname() == b.Hostname() && a.Path == b.Path &&
		(a.Hostname() == "localhost" || a.Hostname() == "127.0.0.1" || a.Hostname() == "::1")
}

// --- Dynamic client registration (RFC 7591), stateless ---

type dcrClaims struct {
	jwt.RegisteredClaims
	Name      string   `json:"cn,omitempty"`
	Redirects []string `json:"ru"`
}

func (s *Server) register(w http.ResponseWriter, r *http.Request) {
	var req struct {
		RedirectURIs            []string `json:"redirect_uris"`
		ClientName              string   `json:"client_name"`
		TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
		GrantTypes              []string `json:"grant_types"`
		ResponseTypes           []string `json:"response_types"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<10)).Decode(&req); err != nil {
		oauthErr(w, 400, "invalid_client_metadata", "body is not valid JSON")
		return
	}
	if len(req.RedirectURIs) == 0 || len(req.RedirectURIs) > 5 {
		oauthErr(w, 400, "invalid_redirect_uri", "1 to 5 redirect_uris required")
		return
	}
	for _, u := range req.RedirectURIs {
		if !RedirectAllowed(u) {
			oauthErr(w, 400, "invalid_redirect_uri", "redirect_uri not on the allow-list: "+u)
			return
		}
	}
	if m := req.TokenEndpointAuthMethod; m != "" && m != "none" {
		oauthErr(w, 400, "invalid_client_metadata", "only public clients (token_endpoint_auth_method none)")
		return
	}
	if len(req.ClientName) > 100 {
		req.ClientName = req.ClientName[:100]
	}
	now := s.now()
	c := dcrClaims{
		RegisteredClaims: jwt.RegisteredClaims{Issuer: s.Base, Subject: "dcr", IssuedAt: jwt.NewNumericDate(now)},
		Name:             req.ClientName,
		Redirects:        req.RedirectURIs,
	}
	id, err := jwt.NewWithClaims(jwt.SigningMethodES256, c).SignedString(s.Keys.Sign)
	if err != nil {
		oauthErr(w, 500, "server_error", "sign")
		return
	}
	writeJSON(w, 201, map[string]any{
		"client_id":                  "dcr." + id,
		"client_id_issued_at":        now.Unix(),
		"client_name":                req.ClientName,
		"redirect_uris":              req.RedirectURIs,
		"token_endpoint_auth_method": "none",
		"grant_types":                []string{"authorization_code", "refresh_token"},
		"response_types":             []string{"code"},
	})
}

var errBadClient = errors.New("unknown or invalid client_id")

func (s *Server) resolveClient(ctx context.Context, id string) (client, error) {
	if strings.HasPrefix(id, "dcr.") {
		var c dcrClaims
		_, err := jwt.ParseWithClaims(id[4:], &c, func(t *jwt.Token) (any, error) { return &s.Keys.Sign.PublicKey, nil },
			jwt.WithValidMethods([]string{"ES256"}), jwt.WithIssuer(s.Base), jwt.WithSubject("dcr"))
		if err != nil {
			return client{}, errBadClient
		}
		return client{ID: id, Name: c.Name, Redirects: c.Redirects}, nil
	}
	if strings.HasPrefix(id, "https://") {
		return s.fetchCIMD(ctx, id)
	}
	return client{}, errBadClient
}

// fetchCIMD loads a Client ID Metadata Document from an allow-listed host.
func (s *Server) fetchCIMD(ctx context.Context, id string) (client, error) {
	s.mu.Lock()
	if e, ok := s.cimd[id]; ok && s.now().Before(e.exp) {
		s.mu.Unlock()
		return e.c, nil
	}
	s.mu.Unlock()

	u, err := url.Parse(id)
	if err != nil || u.Scheme != "https" || u.User != nil || u.Fragment != "" {
		return client{}, errBadClient
	}
	hosts := s.CIMDHosts
	if hosts == nil {
		hosts = DefaultCIMDHosts
	}
	okHost := false
	for _, h := range hosts {
		if u.Hostname() == h {
			okHost = true
		}
	}
	if !okHost {
		return client{}, fmt.Errorf("%w: CIMD host %q not allowed", errBadClient, u.Hostname())
	}
	hc := s.HTTP
	if hc == nil {
		hc = &http.Client{Timeout: cimdTimeout, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	}
	ctx, cancel := context.WithTimeout(ctx, cimdTimeout)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", id, nil)
	req.Header.Set("Accept", "application/json")
	resp, err := hc.Do(req)
	if err != nil {
		return client{}, fmt.Errorf("%w: fetch: %v", errBadClient, err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return client{}, fmt.Errorf("%w: CIMD status %d", errBadClient, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, cimdMaxBytes+1))
	if err != nil || len(body) > cimdMaxBytes {
		return client{}, fmt.Errorf("%w: CIMD too large or unreadable", errBadClient)
	}
	var doc struct {
		ClientID     string   `json:"client_id"`
		ClientName   string   `json:"client_name"`
		RedirectURIs []string `json:"redirect_uris"`
	}
	if err := json.Unmarshal(body, &doc); err != nil || doc.ClientID != id || len(doc.RedirectURIs) == 0 {
		return client{}, fmt.Errorf("%w: CIMD document invalid or client_id mismatch", errBadClient)
	}
	var keep []string
	for _, ru := range doc.RedirectURIs {
		if RedirectAllowed(ru) {
			keep = append(keep, ru)
		}
	}
	if len(keep) == 0 {
		return client{}, fmt.Errorf("%w: no allowed redirect_uris", errBadClient)
	}
	c := client{ID: id, Name: doc.ClientName, Redirects: keep}
	s.mu.Lock()
	s.cimd[id] = cimdEntry{c: c, exp: s.now().Add(cimdCacheTTL)}
	s.mu.Unlock()
	return c, nil
}

// --- Authorization endpoint ---

type authzParams struct {
	ClientID, Redirect, Challenge, State, Resource, Scope string
}

func (s *Server) parseAuthz(r *http.Request, v url.Values) (authzParams, client, error) {
	p := authzParams{
		ClientID: v.Get("client_id"), Redirect: v.Get("redirect_uri"), Challenge: v.Get("code_challenge"),
		State: v.Get("state"), Resource: v.Get("resource"), Scope: v.Get("scope"),
	}
	c, err := s.resolveClient(r.Context(), p.ClientID)
	if err != nil {
		return p, c, err
	}
	ok := false
	for _, ru := range c.Redirects {
		if redirectMatches(ru, p.Redirect) {
			ok = true
		}
	}
	if !ok || !RedirectAllowed(p.Redirect) {
		return p, c, errors.New("redirect_uri not registered for this client")
	}
	return p, c, nil
}

// redirectErr sends an OAuth error to a validated redirect URI.
func (s *Server) redirectErr(w http.ResponseWriter, r *http.Request, p authzParams, e, desc string) {
	q := url.Values{"error": {e}, "error_description": {desc}, "iss": {s.Base}}
	if p.State != "" {
		q.Set("state", p.State)
	}
	http.Redirect(w, r, addQuery(p.Redirect, q), http.StatusFound)
}

func addQuery(u string, q url.Values) string {
	if strings.Contains(u, "?") {
		return u + "&" + q.Encode()
	}
	return u + "?" + q.Encode()
}

func (s *Server) authorizeGet(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	p, c, err := s.parseAuthz(r, q)
	if err != nil {
		// Never redirect to an unvalidated URI.
		http.Error(w, "Invalid authorization request: "+err.Error(), 400)
		return
	}
	if q.Get("response_type") != "code" {
		s.redirectErr(w, r, p, "unsupported_response_type", "response_type must be code")
		return
	}
	if q.Get("code_challenge_method") != "S256" || len(p.Challenge) < 43 {
		s.redirectErr(w, r, p, "invalid_request", "PKCE S256 required")
		return
	}
	if _, ok := s.resourceRuntime(p.Resource); !ok {
		s.redirectErr(w, r, p, "invalid_target", "unknown resource")
		return
	}
	s.renderConsent(w, r, p, c, "", 200)
}

// formActionHosts lets the browser follow the post-submit redirect (Chrome
// applies form-action to redirects).
func formActionHosts(redirect string) string {
	u, err := url.Parse(redirect)
	if err != nil {
		return ""
	}
	return u.Scheme + "://" + u.Host
}

func short(s string) string {
	if len(s) > 60 {
		return s[:57] + "..."
	}
	return s
}

// CheckOwnerKey compares in constant time. Empty configured key never matches.
func CheckOwnerKey(configured, got string) bool {
	if configured == "" {
		return false
	}
	a := sha256.Sum256([]byte(configured))
	b := sha256.Sum256([]byte(got))
	return subtle.ConstantTimeCompare(a[:], b[:]) == 1
}

func (s *Server) log() *slog.Logger {
	if s.Log != nil {
		return s.Log
	}
	return slog.Default()
}

func randToken() string {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

func randID(prefix string, n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return prefix + base64.RawURLEncoding.EncodeToString(b)
}

// --- Token endpoint ---

type accessClaims struct {
	jwt.RegisteredClaims
	GID   string `json:"gid"`
	Scope string `json:"scope,omitempty"`
}

func (s *Server) issue(w http.ResponseWriter, g *store.Grant, refresh string) {
	now := s.now()
	c := accessClaims{
		RegisteredClaims: jwt.RegisteredClaims{
			Issuer: s.Base, Subject: g.Runtime, Audience: jwt.ClaimStrings{s.Resource()},
			IssuedAt: jwt.NewNumericDate(now), ExpiresAt: jwt.NewNumericDate(now.Add(AccessTTL)),
		},
		GID: g.ID, Scope: "offline_access",
	}
	at, err := jwt.NewWithClaims(jwt.SigningMethodES256, c).SignedString(s.Keys.Sign)
	if err != nil {
		oauthErr(w, 500, "server_error", "sign")
		return
	}
	writeJSON(w, 200, map[string]any{
		"access_token": at, "token_type": "Bearer", "expires_in": int(AccessTTL.Seconds()),
		"refresh_token": refresh, "scope": "offline_access",
	})
}

func pkceOK(verifier, challenge string) bool {
	if len(verifier) < 43 || len(verifier) > 128 {
		return false
	}
	sum := sha256.Sum256([]byte(verifier))
	got := base64.RawURLEncoding.EncodeToString(sum[:])
	return subtle.ConstantTimeCompare([]byte(got), []byte(challenge)) == 1
}

func (s *Server) token(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		oauthErr(w, 400, "invalid_request", "bad form body")
		return
	}
	f := r.PostForm
	switch f.Get("grant_type") {
	case "authorization_code":
		s.tokenFromCode(w, f)
	case "refresh_token":
		s.tokenFromRefresh(w, f)
	default:
		oauthErr(w, 400, "unsupported_grant_type", "authorization_code or refresh_token")
	}
}

func (s *Server) tokenFromCode(w http.ResponseWriter, f url.Values) {
	h := HashToken(f.Get("code"))
	s.mu.Lock()
	ac := s.codes[h]
	delete(s.codes, h) // single use, even on failure
	s.mu.Unlock()
	if ac == nil || s.now().After(ac.Exp) {
		oauthErr(w, 400, "invalid_grant", "code unknown, used or expired")
		return
	}
	if f.Get("client_id") != ac.ClientID || f.Get("redirect_uri") != ac.Redirect {
		oauthErr(w, 400, "invalid_grant", "client_id or redirect_uri mismatch")
		return
	}
	if !pkceOK(f.Get("code_verifier"), ac.Challenge) {
		oauthErr(w, 400, "invalid_grant", "PKCE verification failed")
		return
	}
	if _, ok := s.resourceRuntime(f.Get("resource")); !ok {
		oauthErr(w, 400, "invalid_target", "unknown resource")
		return
	}
	refresh := randToken()
	now := s.now()
	g := &store.Grant{
		ID: randID("g_", 9), ClientID: ac.ClientID, ClientName: ac.ClientName, Runtime: ac.Runtime,
		RefreshHash: HashToken(refresh), Created: now, LastUsed: now,
	}
	if err := s.Store.Update(func(st *store.State) error { st.Grants[g.ID] = g; return nil }); err != nil {
		oauthErr(w, 500, "server_error", "store")
		return
	}
	s.log().Info("oauth grant created", "grant", g.ID, "runtime", g.Runtime)
	cp := *g
	s.issue(w, &cp, refresh)
}

func (s *Server) tokenFromRefresh(w http.ResponseWriter, f url.Values) {
	h := HashToken(f.Get("refresh_token"))
	clientID := f.Get("client_id")
	refresh := randToken()
	var out store.Grant
	var reuse bool
	err := s.Store.Update(func(st *store.State) error {
		for _, g := range st.Grants {
			if g.RefreshHash == h {
				if g.Revoked || s.now().Sub(g.LastUsed) > RefreshIdleTTL {
					return errors.New("grant revoked or idle-expired")
				}
				if clientID != "" && clientID != g.ClientID {
					return errors.New("client_id mismatch")
				}
				g.OldHashes = append(g.OldHashes, g.RefreshHash)
				if len(g.OldHashes) > 20 {
					g.OldHashes = g.OldHashes[len(g.OldHashes)-20:]
				}
				g.RefreshHash = HashToken(refresh)
				g.LastUsed = s.now()
				out = *g
				return nil
			}
			for _, old := range g.OldHashes {
				if old == h {
					// Reuse of a rotated token: revoke the whole grant (spec §3.2).
					g.Revoked = true
					reuse = true
					return nil
				}
			}
		}
		return errors.New("unknown refresh token")
	})
	if reuse {
		s.log().Warn("refresh token reuse: grant revoked")
		oauthErr(w, 400, "invalid_grant", "refresh token reuse; grant revoked")
		return
	}
	if err != nil {
		oauthErr(w, 400, "invalid_grant", err.Error())
		return
	}
	if _, ok := s.Config.Runtime(out.Runtime); !ok {
		oauthErr(w, 400, "invalid_grant", "runtime no longer configured")
		return
	}
	s.issue(w, &out, refresh)
}

// revoke implements RFC 7009 for refresh and access tokens. It always
// answers 200, as the RFC asks.
func (s *Server) revoke(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	_ = r.ParseForm()
	tok := r.PostForm.Get("token")
	gid := ""
	if c, err := s.parseAccess(tok, true); err == nil {
		gid = c.GID
	}
	h := HashToken(tok)
	_ = s.Store.Update(func(st *store.State) error {
		for _, g := range st.Grants {
			if g.ID == gid || g.RefreshHash == h {
				g.Revoked = true
			}
		}
		return nil
	})
	w.WriteHeader(200)
}

// RevokeRuntime revokes every grant of one runtime (owner action; proof 2
// "revoke the claude-2 grant"). Returns how many were revoked.
func (s *Server) RevokeRuntime(runtime string) int {
	n := 0
	_ = s.Store.Update(func(st *store.State) error {
		for _, g := range st.Grants {
			if g.Runtime == runtime && !g.Revoked {
				g.Revoked = true
				n++
			}
		}
		return nil
	})
	return n
}

func (s *Server) parseAccess(tok string, ignoreExpiry bool) (*accessClaims, error) {
	var c accessClaims
	opts := []jwt.ParserOption{
		jwt.WithValidMethods([]string{"ES256"}), jwt.WithIssuer(s.Base), jwt.WithAudience(s.Resource()),
		jwt.WithTimeFunc(s.now), jwt.WithExpirationRequired(),
	}
	if ignoreExpiry {
		opts = append(opts, jwt.WithoutClaimsValidation())
	}
	_, err := jwt.ParseWithClaims(tok, &c, func(t *jwt.Token) (any, error) { return &s.Keys.Sign.PublicKey, nil }, opts...)
	if err != nil {
		return nil, err
	}
	return &c, nil
}

// Identity is what a verified bearer token says about the caller.
type Identity struct {
	Runtime string
	Auth    string // oauth | static
	Grant   string
}

// IdentityFrom reads the identity that Verify put into TokenInfo.
func IdentityFrom(ti *auth.TokenInfo) (Identity, bool) {
	if ti == nil {
		return Identity{}, false
	}
	id, ok := ti.Extra["identity"].(Identity)
	return id, ok
}

// Verify is the MCP SDK TokenVerifier: static tokens and our access JWTs.
// No store read for JWTs except the in-memory revocation check (spec §3.2).
func (s *Server) Verify(_ context.Context, tok string, _ *http.Request) (*auth.TokenInfo, error) {
	if rt, ok := StaticRuntime(tok); ok {
		h := HashToken(tok)
		var got string
		s.Store.View(func(st *store.State) { got = st.StaticTokens[h] })
		if got == "" || got != rt {
			return nil, auth.ErrInvalidToken
		}
		if r, ok := s.Config.Runtime(rt); !ok || !r.Static() {
			return nil, auth.ErrInvalidToken
		}
		s.Seen.Runtime(rt)
		return &auth.TokenInfo{
			UserID: rt, Expiration: s.now().Add(24 * time.Hour), // static tokens do not expire; satisfies the SDK check
			Extra: map[string]any{"identity": Identity{Runtime: rt, Auth: "static"}},
		}, nil
	}
	c, err := s.parseAccess(tok, false)
	if err != nil {
		return nil, auth.ErrInvalidToken
	}
	revoked := true
	s.Store.View(func(st *store.State) {
		if g := st.Grants[c.GID]; g != nil {
			revoked = g.Revoked
		}
	})
	if revoked {
		return nil, auth.ErrInvalidToken
	}
	if r, ok := s.Config.Runtime(c.Subject); !ok || !r.OAuth() {
		return nil, auth.ErrInvalidToken
	}
	s.Seen.Runtime(c.Subject)
	return &auth.TokenInfo{
		UserID: c.Subject, Scopes: strings.Fields(c.Scope), Expiration: c.ExpiresAt.Time,
		Extra: map[string]any{"identity": Identity{Runtime: c.Subject, Auth: "oauth", Grant: c.GID}},
	}, nil
}

// AddStatic stores the hash of a static token for its runtime.
func (s *Server) AddStatic(tok string) error {
	rt, ok := StaticRuntime(tok)
	if !ok {
		return errors.New("not a static token")
	}
	if r, ok := s.Config.Runtime(rt); !ok || !r.Static() {
		return fmt.Errorf("runtime %q is not a static-token runtime", rt)
	}
	return s.Store.Update(func(st *store.State) error {
		// One token per runtime: rotation drops the old hash (spec §3.3).
		for h, r := range st.StaticTokens {
			if r == rt {
				delete(st.StaticTokens, h)
			}
		}
		st.StaticTokens[HashToken(tok)] = rt
		return nil
	})
}

// ClientIP is used for per-IP limits; Cloud Run puts the client first in
// X-Forwarded-For [I: confirm for Cloud Run's front end].
func ClientIP(r *http.Request) string {
	if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
		return strings.TrimSpace(strings.Split(xff, ",")[0])
	}
	h, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return h
}
