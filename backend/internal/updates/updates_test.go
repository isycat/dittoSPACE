package updates

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
)

type memBucket map[string][]byte

func (m memBucket) Open(_ context.Context, o string) (io.ReadCloser, error) {
	b, ok := m[o]
	if !ok {
		return nil, nil
	}
	return io.NopCloser(bytes.NewReader(b)), nil
}

func TestServe(t *testing.T) {
	seed := make([]byte, 32)
	seed[0] = 7
	key, err := ParseKey(base64.StdEncoding.EncodeToString(seed))
	if err != nil {
		t.Fatal(err)
	}
	b := memBucket{
		"rel/latest.json": []byte(`{"version":"0.2.0","build":42,"files":{"windows-amd64":{"object":"rel/42/x.exe","sha256":"` +
			"aa" + string(bytes.Repeat([]byte("b"), 62)) + `","size":3},"../evil":{"object":"x","sha256":"x","size":1}}}`),
		"rel/42/x.exe": []byte("exe"),
	}
	s := &Server{Bucket: b, Prefix: "rel/", Key: key, Log: slog.Default()}
	mux := http.NewServeMux()
	s.Register(mux, func(h http.Handler) http.Handler { return h })
	get := func(p string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, httptest.NewRequest("GET", p, nil))
		return w
	}
	m, sig := get("/companion/update/latest.json"), get("/companion/update/latest.json.sig")
	sb, _ := base64.StdEncoding.DecodeString(sig.Body.String())
	pub, _ := base64.StdEncoding.DecodeString(s.PublicKey())
	if m.Code != 200 || !ed25519.Verify(pub, m.Body.Bytes(), sb) {
		t.Fatalf("manifest %d not signed: %s", m.Code, m.Body)
	}
	if bytes.Contains(m.Body.Bytes(), []byte("evil")) || !bytes.Contains(m.Body.Bytes(), []byte(`"/companion/update/files/42/windows-amd64"`)) {
		t.Fatalf("manifest %s", m.Body)
	}
	if f := get("/companion/update/files/42/windows-amd64"); f.Code != 200 || f.Body.String() != "exe" {
		t.Fatalf("file %d %q", f.Code, f.Body)
	}
	if f := get("/companion/update/files/41/windows-amd64"); f.Code != 404 {
		t.Fatalf("old build %d", f.Code)
	}
}
