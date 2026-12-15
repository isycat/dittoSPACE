package authz

import (
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

func consentServer(t *testing.T, member func(*http.Request) (string, string, error)) (*Server, string) {
	s := newServer(t, nil, nil)
	s.OwnerKey = "owner-key-0123456789"
	s.Config = &config.Config{Runtimes: []config.Runtime{
		{ID: "claude-1", Label: "Claude account 1", Auth: "oauth"},
		{ID: "claude-2", Label: "Claude account 2", Auth: "oauth"},
		{ID: "codex-local", Label: "Codex", Auth: "both"},
		{ID: "static-only", Label: "Static", Auth: "static"},
	}}
	s.Member = member
	rec := httptest.NewRecorder()
	s.register(rec, httptest.NewRequest("POST", "/oauth/register", strings.NewReader(`{"client_name":"Claude","redirect_uris":["http://localhost:5/callback"]}`)))
	id := rec.Body.String()
	id = id[strings.Index(id, `"dcr.`)+1:]
	return s, id[:strings.Index(id, `"`)]
}

var chal = func() string {
	s := sha256.Sum256([]byte(strings.Repeat("v", 50)))
	return base64.RawURLEncoding.EncodeToString(s[:])
}()

func authzQuery(client, resource string) url.Values {
	return url.Values{"response_type": {"code"}, "client_id": {client}, "redirect_uri": {"http://localhost:7/callback"},
		"code_challenge": {chal}, "code_challenge_method": {"S256"}, "state": {"st"}, "resource": {resource}}
}

func TestConsentSignedOutOffersSignIn(t *testing.T) {
	s, id := consentServer(t, func(*http.Request) (string, string, error) { return "", "", errors.New("no session") })
	rec := httptest.NewRecorder()
	s.authorizeGet(rec, httptest.NewRequest("GET", "/oauth/authorize?"+authzQuery(id, s.ResourceFor("claude-2")).Encode(), nil))
	b := rec.Body.String()
	if rec.Code != 200 || !strings.Contains(b, "Sign in to connect Claude") || !strings.Contains(b, `href="/?next=%2Foauth%2Fauthorize%3F`) {
		t.Fatalf("%d %s", rec.Code, b)
	}
}

func TestConsentOwnerOneClickWithHint(t *testing.T) {
	s, id := consentServer(t, func(*http.Request) (string, string, error) { return "erin", "owner", nil })
	res := s.ResourceFor("claude-2")
	rec := httptest.NewRecorder()
	s.authorizeGet(rec, httptest.NewRequest("GET", "/oauth/authorize?"+authzQuery(id, res).Encode(), nil))
	b := rec.Body.String()
	if !strings.Contains(b, "Signed in as erin") || !strings.Contains(b, "Claude account 2") || strings.Contains(b, `name="owner_key"`) ||
		!strings.Contains(b, "Codex") || strings.Contains(b, ">Static<") {
		t.Fatalf("page: %s", b)
	}
	post := func(form url.Values, site string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", "/oauth/authorize", strings.NewReader(form.Encode()))
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		r.Header.Set("Sec-Fetch-Site", site)
		w := httptest.NewRecorder()
		s.authorizePost(w, r)
		return w
	}
	form := url.Values{"client_id": {id}, "redirect_uri": {"http://localhost:7/callback"}, "code_challenge": {chal}, "state": {"st"}, "resource": {res}}
	if w := post(form, "cross-site"); w.Code != 403 {
		t.Fatalf("cross-site: %d", w.Code)
	}
	w := post(form, "same-origin") // no runtime field: the URL's hint decides
	if w.Code != 302 {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	loc, _ := url.Parse(w.Header().Get("Location"))
	code := loc.Query().Get("code")
	if ac := s.codes[HashToken(code)]; ac == nil || ac.Runtime != "claude-2" {
		t.Fatalf("code runtime: %+v", ac)
	}
	// The paired companion can collect it once, for its runtime only.
	if _, ok := s.TakeCode("codex-local", "st"); ok {
		t.Fatal("handoff to another runtime")
	}
	if c, ok := s.TakeCode("claude-2", "st"); !ok || c != code {
		t.Fatal("handoff", c, ok)
	}
	if _, ok := s.TakeCode("claude-2", "st"); ok {
		t.Fatal("handoff twice")
	}
	// Override to Codex (auth both).
	form.Set("runtime", "codex-local")
	if w := post(form, "same-origin"); w.Code != 302 {
		t.Fatalf("override: %d", w.Code)
	}
}

func TestConsentNonOwnerAndBadResource(t *testing.T) {
	s, id := consentServer(t, func(*http.Request) (string, string, error) { return "corin", "member", nil })
	rec := httptest.NewRecorder()
	s.authorizeGet(rec, httptest.NewRequest("GET", "/oauth/authorize?"+authzQuery(id, s.Resource()).Encode(), nil))
	if !strings.Contains(rec.Body.String(), "Only the owner") {
		t.Fatal(rec.Body.String())
	}
	rec = httptest.NewRecorder()
	s.authorizeGet(rec, httptest.NewRequest("GET", "/oauth/authorize?"+authzQuery(id, s.ResourceFor("static-only")).Encode(), nil))
	if rec.Code != 302 || !strings.Contains(rec.Header().Get("Location"), "invalid_target") {
		t.Fatalf("static-only hint: %d %s", rec.Code, rec.Header().Get("Location"))
	}
}

func TestPerRuntimeResourceMetadata(t *testing.T) {
	s, _ := consentServer(t, nil)
	mux := http.NewServeMux()
	s.Register(mux)
	rec := httptest.NewRecorder()
	mux.ServeHTTP(rec, httptest.NewRequest("GET", "/.well-known/oauth-protected-resource/mcp/claude-2", nil))
	if !strings.Contains(rec.Body.String(), `"resource":"https://ds.test/mcp/claude-2"`) {
		t.Fatal(rec.Body.String())
	}
	rec = httptest.NewRecorder()
	mux.ServeHTTP(rec, httptest.NewRequest("GET", "/.well-known/oauth-protected-resource/mcp/nope", nil))
	if rec.Code != 404 {
		t.Fatal(rec.Code)
	}
}

// A per-runtime resource (/mcp/<runtime>) must also pass at the token endpoint,
// not only on the approve page (bug 2026-12-15: "unknown resource" after Approve).
func TestPerRuntimeResourceTokenExchange(t *testing.T) {
	s, id := consentServer(t, func(*http.Request) (string, string, error) { return "erin", "owner", nil })
	res := s.ResourceFor("claude-2")
	form := url.Values{"client_id": {id}, "redirect_uri": {"http://localhost:7/callback"}, "code_challenge": {chal}, "state": {"st"}, "resource": {res}}
	r := httptest.NewRequest("POST", "/oauth/authorize", strings.NewReader(form.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	r.Header.Set("Sec-Fetch-Site", "same-origin")
	w := httptest.NewRecorder()
	s.authorizePost(w, r)
	if w.Code != 302 {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	loc, _ := url.Parse(w.Header().Get("Location"))
	tok := url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "client_id": {id},
		"redirect_uri": {"http://localhost:7/callback"}, "code_verifier": {strings.Repeat("v", 50)}, "resource": {res}}
	r = httptest.NewRequest("POST", "/oauth/token", strings.NewReader(tok.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	w = httptest.NewRecorder()
	s.token(w, r)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "access_token") {
		t.Fatalf("token: %d %s", w.Code, w.Body.String())
	}
	// An unknown runtime is still refused.
	if _, ok := s.resourceRuntime(s.Resource() + "/nope"); ok {
		t.Fatal("unknown runtime accepted")
	}
}

// rewriteRT sends every request to a local test server, so the default CIMD
// allow-list can be exercised with Antigravity's real client id.
type rewriteRT struct {
	to *url.URL
	rt http.RoundTripper
}

func (r rewriteRT) RoundTrip(req *http.Request) (*http.Response, error) {
	req = req.Clone(req.Context())
	req.URL.Scheme, req.URL.Host = r.to.Scheme, r.to.Host
	return r.rt.RoundTrip(req)
}

func TestAntigravityCIMDToToken(t *testing.T) {
	const agID = "https://antigravity.google/oauth/client-metadata.json"
	const agCB = "https://antigravity.google/oauth-callback"
	ts := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/oauth/client-metadata.json" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"client_id":%q,"client_name":"Antigravity","redirect_uris":[%q]}`, agID, agCB)
	}))
	defer ts.Close()
	to, _ := url.Parse(ts.URL)
	s, _ := consentServer(t, func(*http.Request) (string, string, error) { return "erin", "owner", nil })
	s.CIMDHosts = nil // use DefaultCIMDHosts
	s.HTTP = &http.Client{Transport: rewriteRT{to: to, rt: ts.Client().Transport}}
	s.Config.Runtimes = append(s.Config.Runtimes, config.Runtime{ID: "antigravity", Label: "Antigravity", Auth: "oauth"})

	// DCR with the hosted callback is accepted too.
	rec := httptest.NewRecorder()
	s.register(rec, httptest.NewRequest("POST", "/oauth/register", strings.NewReader(`{"client_name":"Antigravity","redirect_uris":["`+agCB+`"]}`)))
	if rec.Code != 201 {
		t.Fatalf("register: %d %s", rec.Code, rec.Body.String())
	}

	res := s.ResourceFor("antigravity")
	form := url.Values{"client_id": {agID}, "redirect_uri": {agCB}, "code_challenge": {chal}, "state": {"st"}, "resource": {res}}
	r := httptest.NewRequest("POST", "/oauth/authorize", strings.NewReader(form.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	r.Header.Set("Sec-Fetch-Site", "same-origin")
	w := httptest.NewRecorder()
	s.authorizePost(w, r)
	if w.Code != 302 {
		t.Fatalf("approve: %d %s", w.Code, w.Body.String())
	}
	loc, _ := url.Parse(w.Header().Get("Location"))
	if !strings.HasPrefix(loc.String(), agCB+"?") {
		t.Fatalf("redirected to %s", loc)
	}
	tok := url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "client_id": {agID},
		"redirect_uri": {agCB}, "code_verifier": {strings.Repeat("v", 50)}, "resource": {res}}
	r = httptest.NewRequest("POST", "/oauth/token", strings.NewReader(tok.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	w = httptest.NewRecorder()
	s.token(w, r)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "access_token") {
		t.Fatalf("token: %d %s", w.Code, w.Body.String())
	}
}

// claude.ai custom connectors register with DCR and its hosted callback, then
// sign in to a per-runtime resource such as /mcp/claude-2.
func TestClaudeAIConnectorPerRuntime(t *testing.T) {
	const cb = "https://claude.ai/api/mcp/auth_callback"
	s, _ := consentServer(t, func(*http.Request) (string, string, error) { return "erin", "owner", nil })
	rec := httptest.NewRecorder()
	s.register(rec, httptest.NewRequest("POST", "/oauth/register", strings.NewReader(`{"client_name":"Claude","redirect_uris":["`+cb+`"],"grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_method":"none"}`)))
	if rec.Code != 201 {
		t.Fatalf("register: %d %s", rec.Code, rec.Body.String())
	}
	id := rec.Body.String()
	id = id[strings.Index(id, `"dcr.`)+1:]
	id = id[:strings.Index(id, `"`)]
	res := s.ResourceFor("claude-2")
	rec = httptest.NewRecorder()
	s.protectedResource(rec, func() *http.Request {
		r := httptest.NewRequest("GET", "/.well-known/oauth-protected-resource/mcp/claude-2", nil)
		r.SetPathValue("rt", "claude-2")
		return r
	}())
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), res) {
		t.Fatalf("metadata: %d %s", rec.Code, rec.Body.String())
	}
	form := url.Values{"client_id": {id}, "redirect_uri": {cb}, "code_challenge": {chal}, "state": {"st"}, "resource": {res}}
	r := httptest.NewRequest("POST", "/oauth/authorize", strings.NewReader(form.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	r.Header.Set("Sec-Fetch-Site", "same-origin")
	w := httptest.NewRecorder()
	s.authorizePost(w, r)
	if w.Code != 302 || !strings.HasPrefix(w.Header().Get("Location"), cb+"?") {
		t.Fatalf("approve: %d %s %s", w.Code, w.Header().Get("Location"), w.Body.String())
	}
	loc, _ := url.Parse(w.Header().Get("Location"))
	tok := url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "client_id": {id},
		"redirect_uri": {cb}, "code_verifier": {strings.Repeat("v", 50)}, "resource": {res}}
	r = httptest.NewRequest("POST", "/oauth/token", strings.NewReader(tok.Encode()))
	r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	w = httptest.NewRecorder()
	s.token(w, r)
	if w.Code != 200 || !strings.Contains(w.Body.String(), "refresh_token") {
		t.Fatalf("token: %d %s", w.Code, w.Body.String())
	}
}
