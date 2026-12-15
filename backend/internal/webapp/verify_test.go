package webapp

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

func TestVerifierSessionCookie(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "t"}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour)}
	der, _ := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
	fetches := 0
	ks := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fetches++
		w.Header().Set("Cache-Control", "public, max-age=3600")
		_ = json.NewEncoder(w).Encode(map[string]string{"k1": certPEM})
	}))
	defer ks.Close()
	v := &Verifier{Project: "example-project", KeysURL: ks.URL, Members: []config.Member{{ID: "ella", Google: "ella@example.com", GitHubID: 1234567}}}

	mint := func(kid, iss string, claims map[string]any) string {
		c := jwt.MapClaims{"iss": iss, "aud": "example-project", "iat": time.Now().Unix(), "exp": time.Now().Add(time.Hour).Unix(), "sub": "u1"}
		for k, x := range claims {
			c[k] = x
		}
		tk := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
		tk.Header["kid"] = kid
		s, _ := tk.SignedString(key)
		return s
	}
	iss := "https://session.firebase.google.com/example-project"
	google := map[string]any{"email": "ELLA@example.com", "email_verified": true, "firebase": map[string]any{"identities": map[string]any{"google.com": []any{"123"}}}}
	github := map[string]any{"firebase": map[string]any{"identities": map[string]any{"github.com": []any{"1234567"}}}}
	ghmail := map[string]any{"email": "ella@example.com", "email_verified": true, "firebase": map[string]any{"identities": map[string]any{"github.com": []any{"55"}}}}
	password := map[string]any{"email": "ella@example.com", "email_verified": true, "firebase": map[string]any{"identities": map[string]any{"email": []any{"ella@example.com"}}}}
	stranger := map[string]any{"email": "x@example.com", "email_verified": true, "firebase": map[string]any{"identities": map[string]any{"google.com": []any{"9"}}}}

	var got []string
	h := v.Require(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		m, _ := MemberFrom(r.Context())
		got = append(got, m.ID)
	}))
	do := func(method, cookie, ctype string) int {
		req := httptest.NewRequest(method, "/api/items", strings.NewReader("{}"))
		if cookie != "" {
			req.AddCookie(&http.Cookie{Name: "__session", Value: cookie})
		}
		if ctype != "" {
			req.Header.Set("Content-Type", ctype)
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code
	}
	cases := []struct {
		method, cookie, ctype string
		want                  int
	}{
		{"GET", mint("k1", iss, google), "", 200},
		{"GET", mint("k1", iss, github), "", 200},
		{"GET", mint("k1", iss, ghmail), "", 200},
		{"GET", mint("k1", iss, password), "", 401},
		{"POST", mint("k1", iss, google), "application/json", 200},
		{"POST", mint("k1", iss, google), "text/plain", 415},
		{"GET", mint("k1", iss, stranger), "", 401},
		{"GET", mint("k1", "https://securetoken.google.com/example-project", google), "", 401}, // an ID token is not a session cookie
		{"GET", mint("k2", iss, google), "", 401},
		{"GET", "", "", 401},
		{"GET", "garbage", "", 401},
	}
	for i, c := range cases {
		if code := do(c.method, c.cookie, c.ctype); code != c.want {
			t.Errorf("case %d: got %d want %d", i, code, c.want)
		}
	}
	if strings.Join(got, ",") != "ella,ella,ella,ella" {
		t.Fatalf("members %v", got)
	}
	if fetches > 2 { // k2 misses force one refetch; otherwise cached
		t.Fatalf("keys fetched %d times", fetches)
	}
}
