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
		Cfg:    Config{Project: "isy", Region: "us-central1", Service: "dittospace", Budget: "dittoSPACE", Simulate: simulate},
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
	if len(r.calls) != 1 || !strings.Contains(r.calls[0], "PATCH /v2/projects/isy/locations/us-central1/services/dittospace?update_mask=ingress") ||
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
