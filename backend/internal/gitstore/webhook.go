package gitstore

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"time"
)

// PushHook is the data App's push webhook (spec §7): the signature is
// checked against the secret before anything else, the body is capped at
// 2 MB, and the answer is sent at once; OnPush runs after it.
type PushHook struct {
	Secret []byte
	Branch string
	OnPush func(ctx context.Context, ref, before, after string)
}

func (h *PushHook) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2<<20))
	if err != nil {
		http.Error(w, "too large", http.StatusRequestEntityTooLarge)
		return
	}
	sig, ok := strings.CutPrefix(r.Header.Get("X-Hub-Signature-256"), "sha256=")
	got, err := hex.DecodeString(sig)
	mac := hmac.New(sha256.New, h.Secret)
	mac.Write(body)
	if !ok || err != nil || len(h.Secret) == 0 || !hmac.Equal(got, mac.Sum(nil)) {
		http.Error(w, "bad signature", http.StatusUnauthorized)
		return
	}
	switch r.Header.Get("X-GitHub-Event") {
	case "ping":
		w.WriteHeader(http.StatusNoContent)
		return
	case "push":
	default:
		w.WriteHeader(http.StatusAccepted)
		return
	}
	var ev struct{ Ref, Before, After string }
	if json.Unmarshal(body, &ev) != nil {
		http.Error(w, "bad json", http.StatusBadRequest)
		return
	}
	w.WriteHeader(http.StatusAccepted)
	if ev.Ref != "refs/heads/"+h.Branch || h.OnPush == nil {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		defer cancel()
		h.OnPush(ctx, ev.Ref, ev.Before, ev.After)
	}()
}
