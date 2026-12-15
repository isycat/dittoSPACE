package update

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestCheckDownloadSwap(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(nil)
	bin := []byte("new exe bytes")
	sum := sha256.Sum256(bin)
	var srv *httptest.Server
	manifest := func(build int64, hash string) []byte {
		b, _ := json.Marshal(Manifest{Version: "0.2.0", Build: build, Files: map[string]File{
			Platform(): {URL: srv.URL + "/bin", SHA256: hash, Size: int64(len(bin))}}})
		return b
	}
	var raw []byte
	sig := func() string { return base64.StdEncoding.EncodeToString(ed25519.Sign(priv, raw)) }
	tamper := false
	srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/latest.json":
			if tamper {
				w.Write(append([]byte(nil), raw[:len(raw)-1]...))
				w.Write([]byte(" }"))
				return
			}
			w.Write(raw)
		case "/latest.json.sig":
			w.Write([]byte(sig()))
		case "/bin":
			w.Write(bin)
		}
	}))
	defer srv.Close()
	c := &Client{HTTP: srv.Client(), Feed: srv.URL + "/latest.json", Key: pub}
	ctx := context.Background()

	raw = manifest(200, hex.EncodeToString(sum[:]))
	if _, err := c.Check(ctx, 200); !errors.Is(err, ErrNoUpdate) {
		t.Fatal("same build must not update", err)
	}
	tamper = true
	if _, err := c.Check(ctx, 100); err == nil || errors.Is(err, ErrNoUpdate) {
		t.Fatal("tampered manifest accepted", err)
	}
	tamper = false
	m, err := c.Check(ctx, 100)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	exe := filepath.Join(dir, "dittospace-companion.exe")
	os.WriteFile(exe, []byte("old"), 0o755)
	tmp, err := c.Download(ctx, m, exe)
	if err != nil {
		t.Fatal(err)
	}
	if err := Swap(exe, tmp); err != nil {
		t.Fatal(err)
	}
	if b, _ := os.ReadFile(exe); string(b) != string(bin) {
		t.Fatal(string(b))
	}
	if b, _ := os.ReadFile(exe + ".old"); string(b) != "old" {
		t.Fatal("old kept")
	}
	Cleanup(exe)
	if _, err := os.Stat(exe + ".old"); !os.IsNotExist(err) {
		t.Fatal("cleanup")
	}

	// A signed manifest whose hash doesn't match the file is refused.
	raw = manifest(300, hex.EncodeToString(make([]byte, 32)))
	m, _ = c.Check(ctx, 100)
	if _, err := c.Download(ctx, m, exe); err == nil {
		t.Fatal("hash mismatch accepted")
	}
}
