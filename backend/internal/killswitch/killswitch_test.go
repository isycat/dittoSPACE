package killswitch

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

type rec struct {
	mu    sync.Mutex
	calls []string
}

func setup(t *testing.T, simulate bool) (*Handler, *rec) {
	r := &rec{}
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		b, _ := io.ReadAll(req.Body)
		r.mu.Lock()
		r.calls = append(r.calls, req.Method+" "+req.URL.Path+"?"+req.URL.RawQuery+" "+string(b))
		r.mu.Unlock()
		if req.Header.Get("Authorization") != "Bearer tok" {
			w.WriteHeader(401)
			return
		}
		if strings.HasSuffix(req.URL.Path, ":getIamPolicy") {
			w.Write([]byte(`{"bindings":[{"role":"roles/run.invoker","members":["allUsers","serviceAccount:x@y"]},{"role":"roles/run.viewer","members":["user:a@b"]}],"etag":"E1","version":1}`))
		}
	}))
	t.Cleanup(api.Close)
	h := &Handler{
		Cfg:    Config{Project: "remy", Region: "us-central1", Service: "dittospace", Budget: "dittoSPACE", Simulate: simulate},
		Token:  func(context.Context) (string, error) { return "tok", nil },
		RunAPI: api.URL, BillingAPI: api.URL,
	}
	return h, r
}

func push(h *Handler, n Notification) int {
	b, _ := json.Marshal(n)
	body, _ := json.Marshal(map[string]any{"message": map[string]string{"data": base64.StdEncoding.EncodeToString(b)}})
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("POST", "/", strings.NewReader(string(body))))
	return w.Code
}

func TestThresholds(t *testing.T) {
	h, r := setup(t, false)
	if c := push(h, Notification{BudgetDisplayName: "dittoSPACE", CostAmount: 4, BudgetAmount: 10}); c != 204 || len(r.calls) != 0 {
		t.Fatalf("40%%: %d %v", c, r.calls)
	}
	push(h, Notification{BudgetDisplayName: "dittoSPACE", CostAmount: 5, BudgetAmount: 10})
	if len(r.calls) != 1 || !strings.Contains(r.calls[0], "PATCH /v2/projects/remy/locations/us-central1/services/dittospace?update_mask=ingress") ||
		!strings.Contains(r.calls[0], "INGRESS_TRAFFIC_INTERNAL_ONLY") {
		t.Fatalf("50%%: %v", r.calls)
	}
	push(h, Notification{BudgetDisplayName: "dittoSPACE", CostAmount: 10.5, BudgetAmount: 10})
	// 100 %: ingress again, then public access removed. Billing is never touched.
	if len(r.calls) != 4 || !strings.Contains(r.calls[1], "update_mask=ingress") || !strings.HasPrefix(r.calls[2], "GET ") || !strings.Contains(r.calls[2], ":getIamPolicy") ||
		!strings.HasPrefix(r.calls[3], "POST ") || !strings.Contains(r.calls[3], "services/dittospace:setIamPolicy") || strings.Contains(r.calls[3], "allUsers") ||
		!strings.Contains(r.calls[3], "serviceAccount:x@y") || !strings.Contains(r.calls[3], `"etag":"E1"`) {
		t.Fatalf("100%%: %v", r.calls)
	}
	for _, c := range r.calls {
		if strings.Contains(c, "billing") {
			t.Fatalf("billing touched: %s", c)
		}
	}
}

func TestSimulateAndOtherBudget(t *testing.T) {
	h, r := setup(t, true)
	push(h, Notification{BudgetDisplayName: "dittoSPACE", CostAmount: 20, BudgetAmount: 10})
	if len(r.calls) != 0 {
		t.Fatalf("simulate changed something: %v", r.calls)
	}
	h.Cfg.Simulate = false
	push(h, Notification{BudgetDisplayName: "other", CostAmount: 20, BudgetAmount: 10})
	if len(r.calls) != 0 {
		t.Fatalf("other budget acted on: %v", r.calls)
	}
}

func TestBadBodies(t *testing.T) {
	h, _ := setup(t, false)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("POST", "/", strings.NewReader("nope")))
	if w.Code != 400 {
		t.Fatal(w.Code)
	}
	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", "/", nil))
	if w.Code != 405 {
		t.Fatal(w.Code)
	}
}

func TestFirestoreLock(t *testing.T) {
	var mu sync.Mutex
	var calls []string
	locked := ""
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		b, _ := io.ReadAll(req.Body)
		mu.Lock()
		defer mu.Unlock()
		calls = append(calls, req.Method+" "+req.URL.Path+" "+string(b))
		switch {
		case strings.HasSuffix(req.URL.Path, ":getIamPolicy"):
			w.Write([]byte(`{"bindings":[{"role":"roles/run.invoker","members":["allUsers"]}],"etag":"E1"}`))
		case req.Method == "POST" && strings.HasSuffix(req.URL.Path, "/rulesets"):
			if !strings.Contains(string(b), "allow read, write: if false") {
				w.WriteHeader(400)
				return
			}
			w.Write([]byte(`{"name":"projects/remy/rulesets/deny1"}`))
		case req.Method == "PATCH" && strings.HasSuffix(req.URL.Path, "/releases/cloud.firestore/dittospace"):
			var p struct {
				Release struct{ Name, RulesetName string }
			}
			json.Unmarshal(b, &p)
			if p.Release.Name != "projects/remy/releases/cloud.firestore/dittospace" {
				w.WriteHeader(400)
				return
			}
			locked = p.Release.RulesetName
		case req.Method == "GET" && strings.HasSuffix(req.URL.Path, "/releases/cloud.firestore/dittospace"):
			if locked == "" {
				w.Write([]byte(`{"rulesetName":"projects/remy/rulesets/normal"}`))
			} else {
				json.NewEncoder(w).Encode(map[string]string{"rulesetName": locked})
			}
		case req.Method == "GET" && strings.HasSuffix(req.URL.Path, "/rulesets/deny1"):
			json.NewEncoder(w).Encode(map[string]any{"source": map[string]any{"files": []map[string]string{{"name": "firestore.rules", "content": DenyAllRules}}}})
		case req.Method == "GET" && strings.Contains(req.URL.Path, "/rulesets/"):
			w.Write([]byte(`{"source":{"files":[{"name":"firestore.rules","content":"allow member"}]}}`))
		}
	}))
	defer api.Close()
	h := &Handler{
		Cfg:          Config{Project: "remy", Region: "region-1", Service: "dittospace", FirestoreDB: "dittospace"},
		Token:        func(context.Context) (string, error) { return "tok", nil },
		RunAPI:       api.URL, RulesAPI: api.URL, FirestoreAPI: api.URL,
	}
	if c := push(h, Notification{CostAmount: 11, BudgetAmount: 10}); c != 204 {
		t.Fatal(c, calls)
	}
	if locked != "projects/remy/rulesets/deny1" {
		t.Fatalf("not locked: %v", calls)
	}
	n := 0
	for _, c := range calls {
		if strings.HasPrefix(c, "POST") && strings.HasSuffix(strings.Fields(c)[1], "/rulesets") {
			n++
		}
	}
	push(h, Notification{CostAmount: 12, BudgetAmount: 10}) // repeat alert: no second ruleset
	m := 0
	for _, c := range calls {
		if strings.HasPrefix(c, "POST") && strings.HasSuffix(strings.Fields(c)[1], "/rulesets") {
			m++
		}
	}
	if n != 1 || m != 1 {
		t.Fatalf("rulesets created %d then %d: %v", n, m, calls)
	}
	// Below the hard stop: rules untouched.
	locked = ""
	calls = nil
	push(h, Notification{CostAmount: 6, BudgetAmount: 10})
	for _, c := range calls {
		if strings.Contains(c, "rulesets") || strings.Contains(c, "releases") {
			t.Fatalf("soft stop touched rules: %v", calls)
		}
	}
}

func TestRecordSpend(t *testing.T) {
	var mu sync.Mutex
	var gotPath, gotBody string
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		b, _ := io.ReadAll(req.Body)
		mu.Lock()
		gotPath = req.Method + " " + req.URL.Path
		gotBody = string(b)
		mu.Unlock()
		w.WriteHeader(200)
	}))
	defer api.Close()
	h := &Handler{
		Cfg:          Config{Project: "remy", Region: "region-1", Service: "dittospace", Budget: "dittoSPACE", FirestoreDB: "dittospace"},
		Token:        func(context.Context) (string, error) { return "tok", nil },
		RunAPI:       api.URL,
		FirestoreAPI: api.URL,
	}
	if c := push(h, Notification{BudgetDisplayName: "dittoSPACE", CostAmount: 24.36, BudgetAmount: 500, CurrencyCode: "SEK"}); c != 204 {
		t.Fatalf("expected 204, got %d", c)
	}
	if gotPath != "PATCH /v1/projects/remy/databases/dittospace/documents/sys/spend" {
		t.Fatalf("unexpected spend path: %s", gotPath)
	}
	if !strings.Contains(gotBody, `"doubleValue":24.36`) || !strings.Contains(gotBody, `"stringValue":"SEK"`) {
		t.Fatalf("unexpected spend body: %s", gotBody)
	}
}
