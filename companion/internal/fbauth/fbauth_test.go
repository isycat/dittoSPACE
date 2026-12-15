package fbauth

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func fakeAuth(t *testing.T, refreshCalls *int) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("key") != "k" {
			t.Errorf("missing api key: %s", r.URL)
		}
		switch {
		case strings.HasSuffix(r.URL.Path, "/v1/accounts:signInWithCustomToken"):
			var in map[string]any
			_ = json.NewDecoder(r.Body).Decode(&in)
			if in["token"] != "custom" || in["returnSecureToken"] != true {
				t.Errorf("bad body %v", in)
			}
			id := UnsignedJWT(map[string]any{"user_id": "companion:pc-main"})
			_, _ = w.Write([]byte(`{"idToken":"` + id + `","refreshToken":"r1","expiresIn":"3600"}`))
		case strings.HasSuffix(r.URL.Path, "/v1/token"):
			*refreshCalls++
			_ = r.ParseForm()
			switch r.PostForm.Get("refresh_token") {
			case "dead":
				w.WriteHeader(400)
				_, _ = w.Write([]byte(`{"error":{"message":"TOKEN_EXPIRED"}}`))
			default:
				_, _ = w.Write([]byte(`{"id_token":"id2","refresh_token":"r2","expires_in":"3600","user_id":"u"}`))
			}
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
}

func TestSignInAndRefresh(t *testing.T) {
	calls := 0
	srv := fakeAuth(t, &calls)
	defer srv.Close()
	now := time.Unix(1_000_000, 0)
	c := &Client{APIKey: "k", Emulator: strings.TrimPrefix(srv.URL, "http://"), Now: func() time.Time { return now }}

	tok, err := c.SignInWithCustomToken(context.Background(), "custom")
	if err != nil {
		t.Fatal(err)
	}
	if tok.RefreshToken != "r1" || tok.UID != "companion:pc-main" {
		t.Fatalf("got %+v", tok)
	}

	var saved string
	ts := NewTokenSource(c, tok.RefreshToken, func(r string) error { saved = r; return nil })
	ot, err := ts.Token()
	if err != nil || ot.AccessToken != "id2" || saved != "r2" || calls != 1 {
		t.Fatalf("first token: %v %v saved=%q calls=%d", ot, err, saved, calls)
	}
	// Cached until 5 min before expiry.
	now = now.Add(50 * time.Minute)
	if _, err := ts.Token(); err != nil || calls != 1 {
		t.Fatalf("expected cached token, calls=%d", calls)
	}
	now = now.Add(6 * time.Minute)
	if _, err := ts.Token(); err != nil || calls != 2 {
		t.Fatalf("expected refresh, calls=%d", calls)
	}
	ts.Invalidate()
	if _, err := ts.Token(); err != nil || calls != 3 {
		t.Fatalf("expected refresh after invalidate, calls=%d", calls)
	}
}

func TestRevoked(t *testing.T) {
	calls := 0
	srv := fakeAuth(t, &calls)
	defer srv.Close()
	c := &Client{APIKey: "k", Emulator: strings.TrimPrefix(srv.URL, "http://")}
	_, err := NewTokenSource(c, "dead", nil).Token()
	if !errors.Is(err, ErrRevoked) {
		t.Fatalf("want ErrRevoked, got %v", err)
	}
}
