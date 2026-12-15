package gitstore

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestPushHook(t *testing.T) {
	got := make(chan string, 4)
	h := &PushHook{Secret: []byte("s3cret"), Branch: "main", OnPush: func(_ context.Context, ref, before, after string) { got <- after }}
	send := func(event, body, secret string) int {
		mac := hmac.New(sha256.New, []byte(secret))
		mac.Write([]byte(body))
		req := httptest.NewRequest("POST", "/github/webhook", strings.NewReader(body))
		req.Header.Set("X-GitHub-Event", event)
		req.Header.Set("X-Hub-Signature-256", "sha256="+hex.EncodeToString(mac.Sum(nil)))
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec.Code
	}
	push := `{"ref":"refs/heads/main","before":"a","after":"b"}`
	if c := send("push", push, "wrong"); c != http.StatusUnauthorized {
		t.Fatal(c)
	}
	if c := send("push", `{"ref":"refs/heads/other","after":"x"}`, "s3cret"); c != http.StatusAccepted {
		t.Fatal(c)
	}
	if c := send("ping", `{}`, "s3cret"); c != http.StatusNoContent {
		t.Fatal(c)
	}
	if c := send("push", push, "s3cret"); c != http.StatusAccepted {
		t.Fatal(c)
	}
	select {
	case a := <-got:
		if a != "b" {
			t.Fatal(a)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no push handled")
	}
	select {
	case a := <-got:
		t.Fatalf("other branch handled: %s", a)
	default:
	}
}
