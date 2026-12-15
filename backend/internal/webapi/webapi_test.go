package webapi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

type fakeItems struct{}

func (fakeItems) OpenCounts(context.Context) (map[string]int, map[string]int, error) {
	return map[string]int{"alpha": 2, "beta": 1}, map[string]int{"todo": 2, "doing": 1}, nil
}

func setup(t *testing.T) (*http.ServeMux, *store.Store) {
	t.Helper()
	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	st, _ := store.New("")
	now := time.Date(2026, 1, 2, 12, 0, 0, 0, time.UTC)
	_ = st.Update(func(s *store.State) error {
		s.Events["e1"] = &store.Event{ID: "e1", Type: "item.assigned", Project: "alpha", Title: "t", Body: "secret body", At: now.Add(-time.Hour)}
		s.Deliveries["w1"] = &store.Delivery{WakeID: "w1", Agent: "proof-coord", Route: "claude_routine", State: "acked", Events: []string{"e1"}, Created: now.Add(-time.Hour)}
		s.Deliveries["w2"] = &store.Delivery{WakeID: "w2", Agent: "codex-proof", Route: "pull", State: "pending", Created: now.Add(-48 * time.Hour)}
		return nil
	})
	wd := &wake.Dispatcher{Store: st, Config: cfg, Now: func() time.Time { return now }}
	a := &API{Config: cfg, Store: st, Wake: wd, Items: fakeItems{}, Now: func() time.Time { return now },
		Guard: func() Guard { return Guard{Currency: "XYZ", Budget: 100, SoftStop: 50, HardStop: 100} }}
	mux := http.NewServeMux()
	a.Register(mux, func(h http.Handler) http.Handler { return h })
	return mux, st
}

func call(t *testing.T, mux http.Handler, method, path, body string) (int, map[string]any) {
	t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	var m map[string]any
	_ = json.Unmarshal(w.Body.Bytes(), &m)
	return w.Code, m
}

func TestAgentsDeliveriesOverview(t *testing.T) {
	mux, _ := setup(t)

	code, m := call(t, mux, "GET", "/api/coordinators", "")
	if code != 200 || len(m["coordinators"].([]any)) != 4 {
		t.Fatalf("agents %d %v", code, m)
	}
	if code, _ := call(t, mux, "GET", "/api/coordinators/nobody", ""); code != 404 {
		t.Fatalf("unknown agent %d", code)
	}
	code, m = call(t, mux, "GET", "/api/coordinators/proof-coord", "")
	if code != 200 || len(m["deliveries"].([]any)) != 1 {
		t.Fatalf("agent %d %v", code, m)
	}

	code, m = call(t, mux, "GET", "/api/deliveries?state=acked", "")
	ds := m["deliveries"].([]any)
	if code != 200 || len(ds) != 1 {
		t.Fatalf("deliveries %d %v", code, m)
	}
	ev := ds[0].(map[string]any)["events"].([]any)[0].(map[string]any)
	if _, has := ev["body"]; has {
		t.Fatal("event body leaked into the delivery log")
	}

	if code, m = call(t, mux, "POST", "/api/coordinators/codex-proof/pause", `{"reason":"lunch"}`); code != 200 {
		t.Fatalf("pause %d %v", code, m)
	}
	_, m = call(t, mux, "GET", "/api/coordinators/codex-proof", "")
	if a := m; a["status"] != "paused" || a["pause_reason"] != "lunch" {
		t.Fatalf("after pause %v", a)
	}
	if code, _ = call(t, mux, "POST", "/api/coordinators/codex-proof/resume", ""); code != 200 {
		t.Fatalf("resume %d", code)
	}

	code, m = call(t, mux, "GET", "/api/overview", "")
	if code != 200 {
		t.Fatalf("overview %d", code)
	}
	if m["deliveries_last_24h"].(map[string]any)["acked"] != float64(1) || m["deliveries_last_24h"].(map[string]any)["pending"] != nil {
		t.Fatalf("24h counts %v", m["deliveries_last_24h"])
	}
	if m["items"].(map[string]any)["open"] != float64(3) || m["guard"].(map[string]any)["budget"] != float64(100) {
		t.Fatalf("overview %v", m)
	}

	if code, _ = call(t, mux, "GET", "/api/runtimes", ""); code != 200 {
		t.Fatalf("runtimes %d", code)
	}
}

func TestRetryOwnerOnly(t *testing.T) {
	mux, st := setup(t)
	as := func(role string) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			mux.ServeHTTP(w, r.WithContext(webapp.WithMember(r.Context(), config.Member{ID: "x", Role: role})))
		})
	}
	if code, _ := call(t, as("member"), "POST", "/api/deliveries/w2/retry", ""); code != 403 {
		t.Fatalf("member: %d", code)
	}
	if code, _ := call(t, as("owner"), "POST", "/api/deliveries/nope/retry", ""); code != 404 {
		t.Fatalf("unknown: %d", code)
	}
	code, m := call(t, as("owner"), "POST", "/api/deliveries/w2/retry", "")
	if code != 200 || m["delivery"].(map[string]any)["wake_id"] != "w2" {
		t.Fatalf("retry: %d %v", code, m)
	}
	st.View(func(s *store.State) {
		if s.Deliveries["w2"].Attempts != 1 || s.Deliveries["w2"].State != "pending" {
			t.Fatalf("delivery: %+v", s.Deliveries["w2"])
		}
	})
	r := httptest.NewRequest("POST", "/api/deliveries/w2/retry", nil)
	r.Header.Set("Sec-Fetch-Site", "cross-site")
	w := httptest.NewRecorder()
	as("owner").ServeHTTP(w, r)
	if w.Code != 403 {
		t.Fatalf("cross-site: %d", w.Code)
	}
}

func TestSubscriptions(t *testing.T) {
	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	st, _ := store.New("")
	var saved []string
	a := &API{Config: cfg, Store: st, Wake: &wake.Dispatcher{Store: st, Config: cfg},
		SaveSubscriptions: func(_ context.Context, _ string, subs []string) error { saved = subs; return nil },
		ResolveProject:    func(_ context.Context, s string) (string, bool) { return strings.ToLower(s), s != "nope" }}
	mux := http.NewServeMux()
	a.Register(mux, func(h http.Handler) http.Handler { return h })
	id := cfg.AgentList()[0].ID
	code, m := call(t, mux, "PUT", "/api/coordinators/"+id+"/subscriptions", `{"project":"Other","on":true}`)
	if code != 200 || len(saved) != 1 || saved[0] != "other" || !slices.Contains(toStrings(m["follows"]), "other") {
		t.Fatalf("on: %d %v %v", code, saved, m)
	}
	if code, _ = call(t, mux, "PUT", "/api/coordinators/"+id+"/subscriptions", `{"project":"nope","on":true}`); code != 404 {
		t.Fatalf("unknown project: %d", code)
	}
	if code, _ = call(t, mux, "PUT", "/api/coordinators/"+id+"/subscriptions", `{"project":"other","on":false}`); code != 200 || len(saved) != 0 {
		t.Fatalf("off: %d %v", code, saved)
	}
}

func toStrings(v any) []string {
	var out []string
	for _, x := range v.([]any) {
		out = append(out, x.(string))
	}
	return out
}
