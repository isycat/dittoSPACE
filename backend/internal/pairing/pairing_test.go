package pairing

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

type memStore struct {
	mu         sync.Mutex
	codes      map[string]Code
	devices    map[string]map[string]any
	deliveries map[string]MirroredDelivery
}

func (m *memStore) PutCode(_ context.Context, h string, c Code) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.codes[h] = c
	return nil
}
func (m *memStore) TakeCode(_ context.Context, h string) (Code, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	c, ok := m.codes[h]
	if !ok {
		return Code{}, ErrNoCode
	}
	delete(m.codes, h)
	return c, nil
}
func (m *memStore) PutDevice(_ context.Context, d string, f map[string]any) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.devices[d] == nil {
		m.devices[d] = map[string]any{}
	}
	for k, v := range f {
		m.devices[d][k] = v
	}
	return nil
}
func (m *memStore) DeviceActive(_ context.Context, d string) (bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	x := m.devices[d]
	return x != nil && x["revoked"] != true, nil
}
func (m *memStore) MirrorDelivery(_ context.Context, d MirroredDelivery) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.deliveries[d.WakeID] = d
	return nil
}
func (m *memStore) GetDelivery(_ context.Context, w string) (MirroredDelivery, bool, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	d, ok := m.deliveries[w]
	return d, ok, nil
}
func (m *memStore) SetDeliveryState(_ context.Context, w, s string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	d := m.deliveries[w]
	d.State = s
	m.deliveries[w] = d
	return nil
}

type fakeSigner struct{ uid string }

func (f *fakeSigner) CustomToken(_ context.Context, uid string, _ map[string]any) (string, error) {
	f.uid = uid
	return "a.b.c", nil
}

func TestPairingFlow(t *testing.T) {
	key, _ := rsa.GenerateKey(rand.Reader, 2048)
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "t"}, NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour)}
	der, _ := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
	ks := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]string{"k1": certPEM})
	}))
	defer ks.Close()
	mint := func(iss string, claims map[string]any) string {
		c := jwt.MapClaims{"iss": iss, "aud": "example-project", "iat": time.Now().Unix(), "exp": time.Now().Add(time.Hour).Unix(), "sub": "u1"}
		for k, x := range claims {
			c[k] = x
		}
		tk := jwt.NewWithClaims(jwt.SigningMethodRS256, c)
		tk.Header["kid"] = "k1"
		s, _ := tk.SignedString(key)
		return s
	}

	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	st, _ := store.New("")
	ms := &memStore{codes: map[string]Code{}, devices: map[string]map[string]any{}, deliveries: map[string]MirroredDelivery{}}
	sg := &fakeSigner{}
	s := &Service{Store: ms, Signer: sg, Config: cfg, State: st,
		Sessions: &webapp.Verifier{Project: "example-project", KeysURL: ks.URL, Members: []config.Member{{ID: "erin", Role: "owner", Google: "erin@example.com"}, {ID: "sam", Role: "member", Google: "sam@example.com"}}},
		IDTokens: &webapp.Verifier{Project: "example-project", KeysURL: ks.URL}}
	mux := http.NewServeMux()
	s.Register(mux, func(h http.Handler) http.Handler { return h })
	session := mint("https://session.firebase.google.com/example-project", map[string]any{"email": "erin@example.com", "email_verified": true,
		"firebase": map[string]any{"identities": map[string]any{"google.com": []any{"1"}}}})

	do := func(method, path, body, ctype string, hdr map[string]string) *httptest.ResponseRecorder {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		if ctype != "" {
			r.Header.Set("Content-Type", ctype)
		}
		for k, v := range hdr {
			if k == "cookie" {
				r.AddCookie(&http.Cookie{Name: "__session", Value: v})
			} else {
				r.Header.Set(k, v)
			}
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}

	verifier := strings.Repeat("v", 43)
	ch := challengeOf(verifier)
	q := url.Values{"device": {"pc-example"}, "challenge": {ch}, "name": {"Desk <PC>"}}

	if w := do("GET", "/pair?"+q.Encode(), "", "", nil); w.Code != 401 || !strings.Contains(w.Body.String(), "Sign in") {
		t.Fatalf("signed out page %d", w.Code)
	}
	w := do("GET", "/pair?"+q.Encode(), "", "", map[string]string{"cookie": session})
	if w.Code != 200 || !strings.Contains(w.Body.String(), "Connect Desk &lt;PC&gt;?") {
		t.Fatalf("page %d %s", w.Code, w.Body.String())
	}
	sam := mint("https://session.firebase.google.com/example-project", map[string]any{"email": "sam@example.com", "email_verified": true,
		"firebase": map[string]any{"identities": map[string]any{"google.com": []any{"2"}}}})
	if w := do("GET", "/pair?"+q.Encode(), "", "", map[string]string{"cookie": sam}); w.Code != 403 {
		t.Fatalf("non-owner page %d", w.Code)
	}
	if w := do("GET", "/pair?device=x&challenge=short", "", "", map[string]string{"cookie": session}); w.Code != 400 {
		t.Fatalf("bad link %d", w.Code)
	}
	form := url.Values{"device": {"pc-example"}, "challenge": {ch}, "name": {"Desk"}, "action": {"approve"}}.Encode()
	formCT := "application/x-www-form-urlencoded"
	if w := do("POST", "/pair/approve", form, formCT, map[string]string{"cookie": sam, "Sec-Fetch-Site": "same-origin"}); w.Code != 403 || len(ms.codes) != 0 {
		t.Fatalf("non-owner approve %d", w.Code)
	}
	if w := do("POST", "/pair/approve", form, formCT, map[string]string{"cookie": session, "Sec-Fetch-Site": "cross-site"}); w.Code != 403 {
		t.Fatalf("cross-site approve %d", w.Code)
	}
	w = do("POST", "/pair/approve", form, formCT, map[string]string{"cookie": session, "Sec-Fetch-Site": "same-origin"})
	loc := w.Header().Get("Location")
	if w.Code != 303 || !strings.HasPrefix(loc, "dittospace://paired?code=") {
		t.Fatalf("approve %d %q", w.Code, loc)
	}
	code := strings.TrimPrefix(loc, "dittospace://paired?code=")

	tok := func(code, ver, dev string) *httptest.ResponseRecorder {
		b, _ := json.Marshal(map[string]string{"code": code, "verifier": ver, "device": dev})
		return do("POST", "/pair/token", string(b), "application/json", nil)
	}
	if w := tok(code, strings.Repeat("x", 43), "pc-example"); w.Code != 400 {
		t.Fatalf("wrong verifier %d", w.Code)
	}
	if w := tok(code, verifier, "pc-example"); w.Code != 400 {
		t.Fatalf("code reused after a failed try %d", w.Code)
	}
	// Fresh code, right verifier.
	w = do("POST", "/pair/approve", form, formCT, map[string]string{"cookie": session, "Sec-Fetch-Site": "same-origin"})
	code = strings.TrimPrefix(w.Header().Get("Location"), "dittospace://paired?code=")
	w = tok(code, verifier, "pc-example")
	var res struct {
		CustomToken string   `json:"custom_token"`
		Device      string   `json:"device"`
		Runtimes    []string `json:"runtimes"`
	}
	_ = json.Unmarshal(w.Body.Bytes(), &res)
	if w.Code != 200 || res.CustomToken == "" || res.Device != "pc-example" || sg.uid != "companion:pc-example" || len(res.Runtimes) == 0 {
		t.Fatalf("token %d %s", w.Code, w.Body.String())
	}

	// Companion calls with its ID token.
	idt := mint("https://securetoken.google.com/example-project", map[string]any{"sub": "companion:pc-example", "companion": true, "device": "pc-example"})
	bearer := map[string]string{"Authorization": "Bearer " + idt}
	if w := do("POST", "/companion/presence", `{"state":"online","version":"1","quiet":{"on":false}}`, "application/json", nil); w.Code != 401 {
		t.Fatalf("no bearer %d", w.Code)
	}
	if w := do("POST", "/companion/presence", `{"state":"online","version":"1","quiet":{"on":true,"reason":"game"}}`, "application/json", bearer); w.Code != 204 {
		t.Fatalf("presence %d %s", w.Code, w.Body.String())
	}
	var cl struct{ Coordinators []Coordinator }
	w = do("GET", "/companion/coordinators?claude=claude-2", "", "", bearer)
	_ = json.Unmarshal(w.Body.Bytes(), &cl)
	got := map[string]string{}
	for _, c := range cl.Coordinators {
		got[c.ID] = c.Status
	}
	if w.Code != 200 || got["proof2-coord"] != "idle" || got["codex-proof"] == "" || got["ag-proof"] == "" || got["proof-coord"] != "" {
		t.Fatalf("coordinators %d %s", w.Code, w.Body.String())
	}
	s.TakeCode = func(rt, state string) (string, bool) { return "c0de", rt == "antigravity" && state == "st1" }
	if w := do("GET", "/companion/oauth-code?runtime=antigravity&state=st1", "", "", bearer); w.Code != 200 || !strings.Contains(w.Body.String(), "c0de") {
		t.Fatalf("oauth-code %d %s", w.Code, w.Body.String())
	}
	if w := do("GET", "/companion/oauth-code?runtime=antigravity&state=nope", "", "", bearer); w.Code != 404 {
		t.Fatalf("oauth-code unknown state %d", w.Code)
	}
	if w := do("GET", "/companion/oauth-code?runtime=claude-1&state=st1", "", "", bearer); w.Code != 403 {
		t.Fatalf("oauth-code other runtime %d", w.Code)
	}
	rt := res.Runtimes[0]
	_ = st.Update(func(s *store.State) error {
		s.Deliveries["w_1"] = &store.Delivery{WakeID: "w_1", Agent: "codex-proof", Runtime: rt, Route: "codex-app-server", State: "pending", Created: time.Now()}
		return nil
	})
	s.Mirror(context.Background(), store.Delivery{WakeID: "w_1", Agent: "codex-proof", Runtime: rt, Route: "codex-app-server", State: "pending", Created: time.Now()})
	if ms.deliveries["w_1"].Device != "pc-example" {
		t.Fatalf("mirror %+v", ms.deliveries["w_1"])
	}
	if w := do("POST", "/companion/ack", `{"wake_id":"w_1","result":"sent","address":"thread-9"}`, "application/json", bearer); w.Code != 204 {
		t.Fatalf("ack %d %s", w.Code, w.Body.String())
	}
	st.View(func(s *store.State) {
		if s.Deliveries["w_1"].State != "sent" || s.Agents["codex-proof"].Session != "thread-9" {
			t.Fatalf("after ack %+v", s.Deliveries["w_1"])
		}
	})
	if ms.deliveries["w_1"].State != "sent" {
		t.Fatal("ack not mirrored")
	}
	other := mint("https://securetoken.google.com/example-project", map[string]any{"sub": "companion:pc-2", "companion": true, "device": "pc-2"})
	if w := do("POST", "/companion/ack", `{"wake_id":"w_1","result":"sent"}`, "application/json", map[string]string{"Authorization": "Bearer " + other}); w.Code != 403 {
		t.Fatalf("unpaired device %d", w.Code)
	}
	ms.devices["pc-example"]["revoked"] = true
	if w := do("POST", "/companion/presence", `{"state":"online"}`, "application/json", bearer); w.Code != 403 {
		t.Fatalf("revoked device %d", w.Code)
	}
}

func TestControlDelivery(t *testing.T) {
	cfg, _ := config.Load("../../testdata/config")
	st, _ := store.New("")
	ms := &memStore{codes: map[string]Code{}, devices: map[string]map[string]any{"pc-a": {"revoked": false}}, deliveries: map[string]MirroredDelivery{}}
	s := &Service{Store: ms, Config: cfg, State: st}
	_ = st.Update(func(x *store.State) error { x.DeviceNames["pc-a"] = "Desk"; return nil })
	mux := http.NewServeMux()
	as := config.Member{ID: "erin", Role: "owner"}
	s.RegisterWeb(mux, func(h http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			h.ServeHTTP(w, r.WithContext(webapp.WithMember(r.Context(), as)))
		})
	})
	post := func(body string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", "/api/devices/control", strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		return w
	}
	if w := post(`{"cmd":"format_c"}`); w.Code != 400 {
		t.Fatalf("unknown cmd %d", w.Code)
	}
	w := post(`{"cmd":"connect_apps"}`)
	var res map[string]string
	_ = json.Unmarshal(w.Body.Bytes(), &res)
	d := ms.deliveries[res["wake_id"]]
	if w.Code != 202 || d.Device != "pc-a" || d.Route != "control" || d.Cmd != "connect_apps" || d.State != "pending" {
		t.Fatalf("control %d %+v", w.Code, d)
	}
	if !s.takeControl(res["wake_id"], "pc-a") || s.takeControl(res["wake_id"], "pc-a") {
		t.Fatal("control ack is one-time and per device")
	}
	as = config.Member{ID: "sam", Role: "member"}
	if w := post(`{"cmd":"connect_apps"}`); w.Code != 403 {
		t.Fatalf("non-owner %d", w.Code)
	}
}

func TestNoticeAction(t *testing.T) {
	cfg, _ := config.Load("../../testdata/config")
	st, _ := store.New("")
	ms := &memStore{codes: map[string]Code{}, devices: map[string]map[string]any{"pc-a": {"revoked": false}}, deliveries: map[string]MirroredDelivery{}}
	var resumed string
	s := &Service{Store: ms, Config: cfg, State: st,
		Actions: NoticeActions{Resume: func(_ context.Context, id string) error { resumed = id; return nil }}}
	_ = st.Update(func(x *store.State) error { x.DeviceNames["pc-a"] = "Desk"; return nil })
	s.Notify(context.Background(), Notice{Kind: NoticePaused, Title: "d3d-coord is paused", Ref: "d3d-coord", Coordinator: "d3d-coord"})
	var id string
	for k, d := range ms.deliveries {
		if d.Route == RouteNotify && d.Device == "pc-a" && d.Kind == NoticePaused && d.Title == "d3d-coord is paused" {
			id = k
		}
	}
	if id == "" {
		t.Fatalf("no notice delivery: %+v", ms.deliveries)
	}
	act := func(device, body string) int {
		r := httptest.NewRequest("POST", "/companion/action", strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		s.action(w, r, device)
		return w.Code
	}
	if c := act("pc-b", `{"wake_id":"`+id+`","action":"resume"}`); c != 404 {
		t.Fatalf("other PC acted: %d", c)
	}
	if c := act("pc-a", `{"wake_id":"`+id+`","action":"approve"}`); c != 400 {
		t.Fatalf("wrong action for kind: %d", c)
	}
	if c := act("pc-a", `{"wake_id":"`+id+`","action":"resume"}`); c != 204 || resumed != "d3d-coord" {
		t.Fatalf("resume: %d %q", c, resumed)
	}
	if ms.deliveries[id].State != "acked" || !s.ownNotice(context.Background(), id, "pc-a") {
		t.Fatal("notice state")
	}
}
