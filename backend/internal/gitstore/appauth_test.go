package gitstore

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

func TestAppAuthMintsAndCaches(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	calls := map[string]int{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls[r.Method+" "+r.URL.Path]++
		tok := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		var c jwt.RegisteredClaims
		if _, err := jwt.ParseWithClaims(tok, &c, func(*jwt.Token) (any, error) { return &key.PublicKey, nil }); err != nil || c.Issuer != "42" {
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/repos/example-org/data/installation":
			_ = json.NewEncoder(w).Encode(map[string]any{"id": 7})
		case "/app/installations/7/access_tokens":
			_ = json.NewEncoder(w).Encode(map[string]any{"token": "ghs_x", "expires_at": time.Now().Add(time.Hour)})
		default:
			w.WriteHeader(404)
		}
	}))
	defer srv.Close()
	a := &AppAuth{AppID: 42, Key: key, Owner: "example-org", Repo: "data", BaseURL: srv.URL}
	for i := 0; i < 3; i++ {
		tok, err := a.Token(context.Background())
		if err != nil || tok != "ghs_x" {
			t.Fatal(tok, err)
		}
	}
	if calls["GET /repos/example-org/data/installation"] != 1 || calls["POST /app/installations/7/access_tokens"] != 1 {
		t.Fatalf("calls %v", calls)
	}
}
