package antigravity

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
)

func TestStartSignIn(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in map[string]string
		_ = json.NewDecoder(r.Body).Decode(&in)
		if r.URL.Path != "/exa.language_server_pb.LanguageServerService/StartMcpOAuthSignIn" ||
			r.Header.Get("x-antigravity-csrf-token") != "tok" || in["serverName"] != "dittospace" || in["mode"] != "PLUGIN_AUTH_SIGN_IN_MODE_REDIRECT" {
			http.Error(w, "bad", 403)
			return
		}
		w.Write([]byte(`{"authUrl":"https://ds.example/authorize?x=1","mode":"PLUGIN_AUTH_SIGN_IN_MODE_REDIRECT"}`))
	}))
	defer srv.Close()
	_, port, _ := net.SplitHostPort(srv.Listener.Addr().String())
	p, _ := strconv.Atoi(port)
	u, err := StartSignIn(context.Background(), Hub{HTTPPort: p, CSRFToken: "tok"}, "dittospace")
	if err != nil || u != "https://ds.example/authorize?x=1" {
		t.Fatal(u, err)
	}
	if _, err := StartSignIn(context.Background(), Hub{HTTPPort: p, CSRFToken: "wrong"}, "dittospace"); err == nil {
		t.Fatal("bad token accepted")
	}
}
