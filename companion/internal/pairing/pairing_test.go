package pairing

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"testing"
)

func TestChallengeRFC7636Example(t *testing.T) {
	// Appendix B of RFC 7636.
	got := Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
	if got != "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM" {
		t.Fatalf("challenge %s", got)
	}
}

func TestBeginURL(t *testing.T) {
	p, err := Begin("https://h.example/", "pc-main", "DESKTOP-ELLA")
	if err != nil {
		t.Fatal(err)
	}
	u, _ := url.Parse(p.URL)
	if u.Host != "h.example" || u.Path != "/pair" || u.Query().Get("device") != "pc-main" ||
		u.Query().Get("name") != "DESKTOP-ELLA" || u.Query().Get("challenge") != Challenge(p.Verifier) {
		t.Fatalf("bad url %s", p.URL)
	}
	if len(p.Verifier) < 43 {
		t.Fatal("verifier too short")
	}
}

func TestParseCallback(t *testing.T) {
	good := "dittospace://paired?code=abc_123-XYZ"
	if c, err := ParseCallback(good); err != nil || c != "abc_123-XYZ" {
		t.Fatalf("%q %v", c, err)
	}
	for _, bad := range []string{
		"https://paired?code=abc",
		"dittospace://other?code=abc",
		"dittospace://paired?code=",
		"dittospace://paired?code=a%20b",
		"dittospace://paired?code=" + string(make([]byte, 200)),
	} {
		if _, err := ParseCallback(bad); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
}

func TestFinish(t *testing.T) {
	p, err := Begin("https://h.example", "pc-main", "PC")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := Begin("javascript:alert(1)", "pc-main", "PC"); err == nil {
		t.Fatal("Begin must reject non-https backend")
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		if r.URL.Path != "/pair/token" || in["code"] != "c1" || Challenge(in["verifier"]) != Challenge(p.Verifier) {
			w.WriteHeader(400)
			return
		}
		_ = json.NewEncoder(w).Encode(Result{CustomToken: "ct", Device: "pc-main", Runtimes: []string{"codex-local"}})
	}))
	defer srv.Close()
	r, err := Finish(context.Background(), nil, srv.URL, p, "c1")
	if err != nil || r.CustomToken != "ct" {
		t.Fatalf("%+v %v", r, err)
	}
	if _, err := Finish(context.Background(), nil, srv.URL, p, "wrong"); err == nil {
		t.Fatal("want error on 400")
	}
}

func TestStaticToken(t *testing.T) {
	tok, err := NewStaticToken("codex-local")
	if err != nil {
		t.Fatal(err)
	}
	if !regexp.MustCompile(`^dsp_codex-local_[0-9A-Za-z]{32}$`).MatchString(tok) {
		t.Fatalf("bad token %s", tok)
	}
	if len(Hash(tok)) != 64 || Hash(tok) == Hash(tok+"x") {
		t.Fatal("bad hash")
	}
}

func TestDiscover(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/setup/companion/config" {
			w.WriteHeader(503)
			return
		}
		if r.URL.Path != "/companion/config" {
			w.WriteHeader(404)
			return
		}
		_, _ = w.Write([]byte(`{"project_id":"dittospace","api_key":"AIza-test"}`))
	}))
	defer srv.Close()
	c, err := Discover(context.Background(), nil, srv.URL+"/")
	if err != nil || c.ProjectID != "dittospace" || c.APIKey != "AIza-test" {
		t.Fatalf("%+v %v", c, err)
	}
	if _, err := Discover(context.Background(), nil, srv.URL+"/nope"); err == nil {
		t.Fatal("want error")
	}
	if _, err := Discover(context.Background(), nil, srv.URL+"/setup"); !errors.Is(err, ErrNotReady) {
		t.Fatalf("503 should be ErrNotReady, got %v", err)
	}
}

func TestParsePairLink(t *testing.T) {
	b, err := ParsePairLink("dittospace://pair?backend=https%3A%2F%2Fexample.run.app%2F")
	if err != nil || b != "https://example.run.app" {
		t.Fatalf("got %q, %v", b, err)
	}
	if b, err := ParsePairLink("dittospace://pair/?backend=https://example.run.app"); err != nil || b != "https://example.run.app" {
		t.Fatalf("slash form: %q, %v", b, err)
	}
	if b, err := ParsePairLink("dittospace://pair?backend=http://localhost:8080"); err != nil || b != "http://localhost:8080" {
		t.Fatalf("localhost: %q, %v", b, err)
	}
	for _, bad := range []string{
		"dittospace://pair",
		"dittospace://paired?backend=https://x.example",
		"other://pair?backend=https://x.example",
		"dittospace://pair?backend=http://x.example",
		"dittospace://pair?backend=https://u:p@x.example",
		"dittospace://pair?backend=https://x.example/?a=1",
		"dittospace://pair?backend=javascript:alert(1)",
	} {
		if _, err := ParsePairLink(bad); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
}

func TestDeviceFromName(t *testing.T) {
	for in, want := range map[string]string{"BABYBUNNY": "pc-babybunny", "Ella's PC.local": "pc-ellas-pc-local", "": "", "???": ""} {
		if got := DeviceFromName(in); got != want {
			t.Errorf("%q: got %q want %q", in, got, want)
		}
	}
}
