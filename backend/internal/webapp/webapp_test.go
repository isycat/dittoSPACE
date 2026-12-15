package webapp

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

var members = []config.Member{{ID: "owner", Role: "owner", Google: "Owner@example.com", GitHubID: 42}}

// fakeToolkit answers the three Identity Toolkit calls.
func fakeToolkit(t *testing.T, users map[string]string, claims *string) *httptest.Server {
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]any
		_ = json.NewDecoder(r.Body).Decode(&in)
		if !strings.HasSuffix(r.URL.Path, "accounts:lookup") && r.Header.Get("Authorization") != "Bearer admin" {
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/v1/accounts:lookup":
			u, ok := users[in["idToken"].(string)]
			if !ok {
				w.WriteHeader(400)
				return
			}
			_, _ = io.WriteString(w, `{"users":[`+u+`]}`)
		case "/v1/projects/p/accounts:update":
			*claims = in["localId"].(string) + " " + in["customAttributes"].(string)
			_, _ = io.WriteString(w, `{}`)
		case "/v1/projects/p:createSessionCookie":
			_, _ = io.WriteString(w, `{"sessionCookie":"cookie"}`)
		default:
			w.WriteHeader(404)
		}
	}))
	t.Cleanup(s.Close)
	return s
}

func TestSession(t *testing.T) {
	users := map[string]string{
		"google":     `{"localId":"u1","email":"owner@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"owner@example.com"}]}`,
		"unverified": `{"localId":"u2","email":"owner@example.com","providerUserInfo":[{"providerId":"google.com","email":"owner@example.com"}]}`,
		"password":   `{"localId":"u3","email":"owner@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"password","email":"owner@example.com"}]}`,
		"github":     `{"localId":"u4","providerUserInfo":[{"providerId":"github.com","rawId":"42"}]}`,
		"ghmail":     `{"localId":"u6","email":"owner@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"github.com","rawId":"9","email":"owner@example.com"}]}`,
		"ghunver":    `{"localId":"u7","email":"owner@example.com","providerUserInfo":[{"providerId":"github.com","rawId":"9","email":"owner@example.com"}]}`,
		"stranger":   `{"localId":"u5","email":"x@example.com","emailVerified":true,"providerUserInfo":[{"providerId":"google.com","email":"x@example.com"},{"providerId":"github.com","rawId":"7"}]}`,
	}
	const owner = `{"member":true,"mid":"owner","role":"owner"}`
	for _, c := range []struct {
		token, claims string
		code          int
	}{
		{"google", "u1 " + owner, 200}, {"github", "u4 " + owner, 200}, {"ghmail", "u6 " + owner, 200}, {"ghunver", "", 403},
		{"unverified", "", 403}, {"password", "", 403}, {"stranger", "", 403}, {"forged", "", 401},
	} {
		t.Run(c.token, func(t *testing.T) {
			var claims string
			s := &Session{Project: "p", APIKey: "k", Members: members, API: fakeToolkit(t, users, &claims).URL,
				Token: func(context.Context) (string, error) { return "admin", nil }, Log: slog.New(slog.NewTextHandler(io.Discard, nil))}
			w := httptest.NewRecorder()
			s.ServeHTTP(w, httptest.NewRequest("POST", "/api/session", strings.NewReader(`{"idToken":"`+c.token+`"}`)))
			if w.Code != c.code || claims != c.claims {
				t.Fatalf("code %d claims %q, want %d %q", w.Code, claims, c.code, c.claims)
			}
			if got := strings.Contains(w.Header().Get("Set-Cookie"), "__session=cookie"); got != (c.code == 200) {
				t.Fatalf("cookie set = %v", got)
			}
		})
	}
}

func TestStatic(t *testing.T) {
	dir := t.TempDir()
	_ = os.Mkdir(filepath.Join(dir, "css"), 0o755)
	for f, body := range map[string]string{"index.html": "<html>app", "app.js": "plain", "app.js.gz": "zipped", "config.js": "emulator", "css/app.css": "body{}"} {
		if err := os.WriteFile(filepath.Join(dir, f), []byte(body), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	mux := http.NewServeMux()
	if err := RegisterStatic(mux, dir, ClientConfig{ProjectID: "p", APIKey: "k", Database: "dittospace"}); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		path, enc, want string
		code            int
	}{
		{"/", "", "<html>app", 200}, {"/app.js", "", "plain", 200}, {"/app.js", "gzip", "zipped", 200},
		{"/css/app.css", "", "body{}", 200}, {"/config.js", "", `"database":"dittospace"`, 200},
		{"/app.js.gz", "", "", 404}, {"/nope", "", "", 404},
	} {
		r := httptest.NewRequest("GET", c.path, nil)
		r.Header.Set("Accept-Encoding", c.enc)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != c.code || !strings.Contains(w.Body.String(), c.want) {
			t.Errorf("%s (%q): %d %q", c.path, c.enc, w.Code, w.Body.String())
		}
	}
	if err := RegisterStatic(http.NewServeMux(), t.TempDir(), ClientConfig{}); err == nil {
		t.Error("an empty bundle folder must be an error")
	}
}
