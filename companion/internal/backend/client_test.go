package backend

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestAckAndAuth(t *testing.T) {
	var got Ack
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer id-1" {
			w.WriteHeader(401)
			return
		}
		_ = json.NewDecoder(r.Body).Decode(&got)
	}))
	defer srv.Close()

	c := &Client{Base: srv.URL, Bearer: func(context.Context) (string, error) { return "id-1", nil }}
	err := c.Ack(context.Background(), Ack{WakeID: "w_1", Result: "sent", Presence: &Presence{State: "online"}})
	if err != nil || got.WakeID != "w_1" || got.Presence.State != "online" {
		t.Fatalf("%v %+v", err, got)
	}
	c.Bearer = func(context.Context) (string, error) { return "bad", nil }
	if err := c.Presence(context.Background(), Presence{}); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("want unauthorized, got %v", err)
	}
}
