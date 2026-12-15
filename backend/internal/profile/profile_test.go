package profile

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

type memImages map[string][]byte

func (m memImages) Put(_ context.Context, id, _ string, d []byte) error { m[id] = d; return nil }
func (m memImages) Get(_ context.Context, id string) (string, []byte, error) {
	d, ok := m[id]
	if !ok {
		return "", nil, ErrNoImage
	}
	return http.DetectContentType(d), d, nil
}

func TestProfile(t *testing.T) {
	cfg := &config.Config{Members: []config.Member{{ID: "ella", Role: "owner"}, {ID: "sam", Name: "Sam", Role: "member"}}}
	st, _ := store.New("")
	imgs := memImages{}
	a := &API{Config: cfg, State: st, Images: imgs}
	mux := http.NewServeMux()
	as := "ella"
	a.Register(mux, func(h http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			for _, m := range cfg.Members {
				if m.ID == as {
					r = r.WithContext(webapp.WithMember(r.Context(), m))
				}
			}
			h.ServeHTTP(w, r)
		})
	})
	call := func(method, path, body string) (int, map[string]any) {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		var m map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &m)
		return w.Code, m
	}
	code, m := call("GET", "/api/me", "")
	if code != 200 || m["name"] != "ella" || m["handle"] != "ella" {
		t.Fatalf("default name is the handle: %d %v", code, m)
	}
	if code, _ = call("PATCH", "/api/me", `{"id":"boss"}`); code != 400 {
		t.Fatalf("id must not change: %d", code)
	}
	if code, _ = call("PATCH", "/api/me", `{"name":"`+strings.Repeat("x", 41)+`"}`); code != 400 {
		t.Fatalf("long name: %d", code)
	}
	code, m = call("PATCH", "/api/me", `{"name":" Ella B ","status":"on holiday"}`)
	if code != 200 || m["name"] != "Ella B" || m["status"] != "on holiday" || m["handle"] != "ella" {
		t.Fatalf("patch %d %v", code, m)
	}
	if code, _ = call("PATCH", "/api/me", `{"avatar":"upload"}`); code != 400 {
		t.Fatalf("upload before an image: %d", code)
	}
	png := append([]byte("\x89PNG\r\n\x1a\n"), make([]byte, 64)...)
	code, m = call("POST", "/api/me/avatar", `{"data_url":"data:image/png;base64,`+base64.StdEncoding.EncodeToString(png)+`"}`)
	if code != 200 || m["avatar"].(map[string]any)["kind"] != "upload" {
		t.Fatalf("upload %d %v", code, m)
	}
	if code, _ = call("POST", "/api/me/avatar", `{"data_url":"data:image/png;base64,`+base64.StdEncoding.EncodeToString([]byte("<svg onload=x>"))+`"}`); code != 400 {
		t.Fatalf("non-image accepted: %d", code)
	}
	if code, _ = call("GET", "/api/avatars/ella", ""); code != 200 {
		t.Fatalf("avatar %d", code)
	}
	as = "sam"
	code, m = call("GET", "/api/me", "")
	if m["name"] != "Sam" {
		t.Fatalf("sam %v", m)
	}
	code, m = call("GET", "/api/members", "")
	ms := m["members"].([]any)
	if code != 200 || len(ms) != 2 || ms[0].(map[string]any)["name"] != "Ella B" {
		t.Fatalf("members %d %v", code, m)
	}
}

// The GitHub photo is the linked GitHub account's own avatar, not the sign-in (Google) picture, and a later
// sign-in picture doesn't replace it (owner 16:29: "that's not my github photo").
func TestProviderPhotos(t *testing.T) {
	cfg := &config.Config{Members: []config.Member{{ID: "gina", Role: "owner", GitHub: "gina-gh"}, {ID: "nogh", Role: "member"}}}
	st, _ := store.New("")
	a := &API{Config: cfg, State: st}
	mux := http.NewServeMux()
	as, pic := "gina", "https://lh3.example/google-photo"
	a.Register(mux, func(h http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			for _, m := range cfg.Members {
				if m.ID == as {
					r = r.WithContext(webapp.WithMember(r.Context(), m))
				}
			}
			r = r.WithContext(webapp.WithSignIn(r.Context(), webapp.SignIn{Picture: pic, Providers: []string{"google.com", "github.com"}}))
			h.ServeHTTP(w, r)
		})
	})
	call := func(method, body string) (int, map[string]any) {
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, httptest.NewRequest(method, "/api/me", strings.NewReader(body)))
		var m map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &m)
		return w.Code, m
	}
	_, m := call("GET", "")
	photos := m["provider_photos"].(map[string]any)
	if photos["github.com"] != "https://github.com/gina-gh.png" || photos["google.com"] != pic {
		t.Fatalf("provider_photos %v", photos)
	}
	code, m := call("PATCH", `{"avatar":"provider","provider":"github.com"}`)
	if code != 200 || m["avatar"].(map[string]any)["url"] != "https://github.com/gina-gh.png" {
		t.Fatalf("github photo %d %v", code, m)
	}
	pic = "https://lh3.example/newer-google-photo"
	if _, m = call("GET", ""); m["avatar"].(map[string]any)["url"] != "https://github.com/gina-gh.png" {
		t.Fatalf("sign-in picture replaced the chosen GitHub photo: %v", m["avatar"])
	}
	if code, m = call("PATCH", `{"avatar":"provider","provider":"google.com"}`); code != 200 || m["avatar"].(map[string]any)["url"] != pic {
		t.Fatalf("google photo %d %v", code, m)
	}
	as = "nogh"
	if code, _ = call("PATCH", `{"avatar":"provider","provider":"github.com"}`); code != 400 {
		t.Fatalf("no GitHub linked must be refused: %d", code)
	}
}

func TestLegacyProviderChoiceUsesGitHub(t *testing.T) {
	m := config.Member{ID: "ella", GitHub: "octo"}
	got := view(m, &store.Profile{Avatar: "provider", Photo: "https://lh3.googleusercontent.com/a/x"})
	if url := got["avatar"].(map[string]any)["url"]; url != "https://github.com/octo.png" {
		t.Fatalf("legacy provider avatar = %v, want the GitHub photo", url)
	}
	got = view(m, &store.Profile{Avatar: "provider", Photo: "https://lh3.googleusercontent.com/a/x", PhotoFrom: "google.com"})
	if url := got["avatar"].(map[string]any)["url"]; url != "https://lh3.googleusercontent.com/a/x" {
		t.Fatalf("chosen Google photo = %v", url)
	}
}
