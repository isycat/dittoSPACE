package gitstore

import (
	"archive/tar"
	"compress/gzip"
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestReadAllUsesOneArchiveRequest(t *testing.T) {
	requests := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests++
		if r.URL.Path != "/repos/o/r/tarball/abc" || r.Header.Get("Authorization") != "Bearer tok" {
			w.WriteHeader(404)
			return
		}
		zw := gzip.NewWriter(w)
		tw := tar.NewWriter(zw)
		_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeDir, Name: "o-r-abc/items/"})
		for name, body := range map[string]string{"items/p/A-1.md": "one\n", "items/p/A-2.md": "two\n", "config/tags.yaml": "x"} {
			_ = tw.WriteHeader(&tar.Header{Typeflag: tar.TypeReg, Name: "o-r-abc/" + name, Mode: 0o644, Size: int64(len(body))})
			_, _ = tw.Write([]byte(body))
		}
		_ = tw.Close()
		_ = zw.Close()
	}))
	defer srv.Close()
	g := &GitHub{Owner: "o", Repo: "r", Branch: "main", BaseURL: srv.URL, Token: func(context.Context) (string, error) { return "tok", nil }}
	files, err := ReadAll(context.Background(), g, "abc", "items/")
	if err != nil {
		t.Fatal(err)
	}
	f := files["items/p/A-1.md"]
	if len(files) != 2 || string(f.Content) != "one\n" || f.BlobSHA != BlobSHA([]byte("one\n")) || requests != 1 {
		t.Fatalf("files %v, requests %d", files, requests)
	}
	if _, err := ReadAll(context.Background(), g, "missing", "items/"); status(err) != 404 {
		t.Fatalf("missing commit: %v", err)
	}
}
