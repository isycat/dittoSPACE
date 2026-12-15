package authz

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

func TestRedirectAllowed(t *testing.T) {
	for u, want := range map[string]bool{
		"https://claude.ai/api/mcp/auth_callback":               true,
		"https://chatgpt.com/connector_platform_oauth_redirect": true,
		"http://localhost:53123/callback":                       true,
		"http://127.0.0.1:9/callback":                           true,
		"http://127.0.0.1:9/oauth/cb":                           true,
		"http://[::1]:9/callback":                               true,
		"http://localhost:53123/callback?x=1":                   false,
		"http://localhost.evil.com/callback":                    false,
		"https://claude.ai/api/mcp/auth_callback/../x":          false,
		"http://claude.ai/api/mcp/auth_callback":                false,
		"https://evil.example/callback":                         false,
	} {
		if got := RedirectAllowed(u); got != want {
			t.Errorf("%s: got %v", u, got)
		}
	}
	if !redirectMatches("http://localhost:1/callback", "http://localhost:2/callback") {
		t.Error("loopback port should be ignored")
	}
	if redirectMatches("http://localhost:1/callback", "http://127.0.0.1:1/callback") {
		t.Error("different loopback hosts must not match")
	}
}

func TestStaticTokenFormat(t *testing.T) {
	tok, err := MintStatic("codex-local")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(tok, "dsp_codex-local_") || len(tok) != len("dsp_codex-local_")+32 {
		t.Fatalf("bad token %q", tok)
	}
	if rt, ok := StaticRuntime(tok); !ok || rt != "codex-local" {
		t.Fatalf("runtime %q %v", rt, ok)
	}
	if _, err := MintStatic("bad_id"); err == nil {
		t.Fatal("underscore runtime accepted")
	}
	if _, ok := StaticRuntime("dsp_x_short"); ok {
		t.Fatal("short token parsed")
	}
}

func TestEncryptRoundTrip(t *testing.T) {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	keys, _ := NewKeys(k)
	enc, _ := keys.Encrypt("sk-ant-oat01-secret")
	if strings.Contains(enc, "secret") {
		t.Fatal("plaintext visible")
	}
	if p, err := keys.Decrypt(enc); err != nil || p != "sk-ant-oat01-secret" {
		t.Fatal(p, err)
	}
}

func newServer(t *testing.T, hosts []string, hc *http.Client) *Server {
	k, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	keys, _ := NewKeys(k)
	st, _ := store.New("")
	s := &Server{Base: "https://ds.test", Keys: keys, Store: st, Config: &config.Config{}, CIMDHosts: hosts, HTTP: hc}
	s.Register(http.NewServeMux())
	return s
}

func TestCIMD(t *testing.T) {
	var docURL string
	var body string
	ts := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, body)
	}))
	defer ts.Close()
	u, _ := url.Parse(ts.URL)
	docURL = ts.URL + "/oauth/claude-client.json"
	s := newServer(t, []string{u.Hostname()}, ts.Client())

	body = fmt.Sprintf(`{"client_id":%q,"client_name":"Claude","redirect_uris":["https://claude.ai/api/mcp/auth_callback","https://evil.example/cb"]}`, docURL)
	c, err := s.resolveClient(context.Background(), docURL)
	if err != nil || c.Name != "Claude" || len(c.Redirects) != 1 {
		t.Fatalf("%v %+v", err, c)
	}
	// client_id mismatch is rejected.
	s2 := newServer(t, []string{u.Hostname()}, ts.Client())
	body = `{"client_id":"https://other/x","redirect_uris":["https://claude.ai/api/mcp/auth_callback"]}`
	if _, err := s2.resolveClient(context.Background(), docURL); err == nil {
		t.Fatal("mismatch accepted")
	}
	// Host not on the allow-list is never fetched.
	s3 := newServer(t, nil, ts.Client())
	if _, err := s3.resolveClient(context.Background(), docURL); err == nil || !strings.Contains(err.Error(), "not allowed") {
		t.Fatalf("got %v", err)
	}
	// Oversized document.
	s4 := newServer(t, []string{u.Hostname()}, ts.Client())
	body = `{"client_id":"` + strings.Repeat("a", cimdMaxBytes) + `"}`
	if _, err := s4.resolveClient(context.Background(), docURL); err == nil {
		t.Fatal("oversized accepted")
	}
}

func TestDCRClientIDIsSignedAndStateless(t *testing.T) {
	s := newServer(t, nil, nil)
	if _, err := s.resolveClient(context.Background(), "dcr.not-a-jwt"); err == nil {
		t.Fatal("forged client id accepted")
	}
	other := newServer(t, nil, nil)
	// A client id signed by another key is rejected.
	rec := httptest.NewRecorder()
	other.register(rec, httptest.NewRequest("POST", "/oauth/register", strings.NewReader(`{"redirect_uris":["https://claude.ai/api/mcp/auth_callback"]}`)))
	if rec.Code != 201 {
		t.Fatal(rec.Body.String())
	}
	id := rec.Body.String()
	id = id[strings.Index(id, `"dcr.`)+1:]
	id = id[:strings.Index(id, `"`)]
	if _, err := s.resolveClient(context.Background(), id); err == nil {
		t.Fatal("foreign client id accepted")
	}
	if c, err := other.resolveClient(context.Background(), id); err != nil || c.Redirects[0] != "https://claude.ai/api/mcp/auth_callback" {
		t.Fatal(err)
	}
	var n int
	other.Store.View(func(st *store.State) { n = len(st.Grants) })
	if n != 0 {
		t.Fatal("registration wrote state")
	}
}

func TestPKCE(t *testing.T) {
	// RFC 7636 appendix B example.
	if !pkceOK("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM") {
		t.Fatal("RFC 7636 vector failed")
	}
	if pkceOK("short", "x") {
		t.Fatal("short verifier accepted")
	}
}
