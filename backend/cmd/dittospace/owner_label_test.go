package main

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// Nothing but a signed-in web session may post as a person: the owner key's
// event route has no actor field and authors as "admin", and its events never
// carry the owner mark.
func TestAdminEventCannotPostAsOwner(t *testing.T) {
	e := newEnv(t)
	e.admin("/admin/events", map[string]any{"type": "chat.mention", "project": "proof", "title": "t", "body": "hi",
		"actor": "ella", "origin": "human", "owner": true, "targets": []string{"nobody"}})
	n := 0
	e.st.View(func(s *store.State) {
		for _, ev := range s.Events {
			n++
			if ev.Actor != "admin" || ev.Origin != "admin" || ev.Owner {
				t.Fatalf("admin event authored as %q origin %q owner=%v", ev.Actor, ev.Origin, ev.Owner)
			}
		}
	})
	if n == 0 {
		t.Fatal("no event stored")
	}
}

// The owner-key announce route must name a coordinator; it can never name a
// member (so never the owner).
func TestAdminAnnounceNeedsCoordinatorSender(t *testing.T) {
	cfg, err := config.Load("../../testdata/config")
	if err != nil {
		t.Fatal(err)
	}
	h := adminAnnounce(ownerKey, cfg, nil)
	for _, from := range []string{"", "ella", "no-such"} {
		for _, m := range cfg.Members {
			if from == "" {
				from = m.ID
			}
		}
		r := httptest.NewRequest("POST", "/admin/announce", strings.NewReader(`{"from":"`+from+`","text":"x","recipients":["ella"]}`))
		r.Header.Set("X-DS-Owner-Key", ownerKey)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if w.Code != http.StatusBadRequest {
			t.Fatalf("from %q: %d %s", from, w.Code, w.Body)
		}
	}
	r := httptest.NewRequest("POST", "/admin/announce", strings.NewReader(`{"text":"x"}`))
	r.Header.Set("X-DS-Owner-Key", ownerKey)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("no sender: %d", w.Code)
	}
}
