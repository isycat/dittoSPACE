package backlog

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func TestWebAPI(t *testing.T) {
	s, _, ev, _ := newService(t)
	mux := http.NewServeMux()
	(&API{S: s, Who: func(*http.Request) (gitstore.Actor, bool) { return gitstore.Actor{ID: "erin"}, true }}).
		Register(mux, func(h http.Handler) http.Handler { return h })
	call := func(method, path, body string) (int, map[string]any) {
		t.Helper()
		req := httptest.NewRequest(method, path, strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)
		var m map[string]any
		_ = json.Unmarshal(rec.Body.Bytes(), &m)
		if m == nil {
			m = map[string]any{"raw": rec.Body.String()}
		}
		return rec.Code, m
	}
	code, m := call("POST", "/api/items", `{"project":"examplecad","title":"Fillet","priority":"P1","tags":["fillet"],"assignees":["cad-coord"]}`)
	if code != 201 || m["front"].(map[string]any)["id"] != "CAD-1" {
		t.Fatalf("create %d %v", code, m)
	}
	sha := m["sha"].(string)
	if code, m = call("POST", "/api/items", `{"project":"examplecad","title":"x","priority":"P9"}`); code != 400 || m["error"] != "bad_enum" || m["allowed"] == nil {
		t.Fatalf("bad enum %d %v", code, m)
	}
	if code, m = call("GET", "/api/items?project=examplecad&q=priority:P0..P1", ""); code != 200 || len(m["rows"].([]any)) != 1 {
		t.Fatalf("list %d %v", code, m)
	}
	call("POST", "/api/items", `{"project":"examplecad","title":"Second"}`)
	// total counts every match; rows stop at limit (the backlog's Done count relies on it).
	if code, m = call("GET", "/api/items?project=examplecad&limit=1", ""); code != 200 || len(m["rows"].([]any)) != 1 || m["total"] != float64(2) {
		t.Fatalf("list total %d %v", code, m)
	}
	if code, m = call("GET", "/api/items?project=examplecad&state=done", ""); code != 200 || len(m["rows"].([]any)) != 0 || m["total"] != float64(0) {
		t.Fatalf("done total %d %v", code, m)
	}
	if code, m = call("PATCH", "/api/items/examplecad/CAD-1", `{"base_sha":"`+sha+`","state":"ready"}`); code != 200 || m["front"].(map[string]any)["state"] != "ready" {
		t.Fatalf("patch %d %v", code, m)
	}
	if code, _ = call("PATCH", "/api/items/examplecad/CAD-1", `{"base_sha":"`+sha+`","state":"review"}`); code != 409 {
		t.Fatalf("stale %d", code)
	}
	code, m = call("POST", "/api/items/examplecad/CAD-1/comments", `{"text_md":"Looks good"}`)
	if code != 201 {
		t.Fatalf("comment %d %v", code, m)
	}
	eid := m["entry_id"].(string)
	ev.reset()
	if code, m = call("POST", "/api/items/examplecad/CAD-1/reactions", `{"part":"`+eid+`","emoji":"👍"}`); code != 200 {
		t.Fatalf("react %d %v", code, m)
	}
	if got := strings.Join(ev.types(), " "); got != "item.approved:cad-coord" {
		t.Fatalf("approval event %q", got)
	}
	if code, m = call("GET", "/api/items/examplecad/CAD-1", ""); code != 200 || len(m["approvals"].([]any)) != 1 {
		t.Fatalf("get %d %v", code, m)
	}
	for _, p := range []string{"/items/examplecad/CAD-1.md", "/api/items/examplecad/CAD-1.md"} {
		if code, m = call("GET", p, ""); code != 200 || !strings.HasPrefix(m["raw"].(string), "---\nid: CAD-1\n") {
			t.Fatalf("%s: %d %v", p, code, m)
		}
	}
	if code, _ = call("GET", "/api/items/examplecad/CAD-99", ""); code != 404 {
		t.Fatalf("missing %d", code)
	}
	if code, m = call("GET", "/api/tags?project=examplecad", ""); code != 200 || m["tags"].(map[string]any)["fillet"] != float64(1) {
		t.Fatalf("tags %d %v", code, m)
	}
}
