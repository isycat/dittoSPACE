package images

import (
	"bytes"
	"context"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func makePNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	img.Set(0, 0, color.RGBA{R: 120, G: 80, B: 200, A: 255})
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func makeWebPWithEXIF() []byte {
	// Minimal VP8X (10 bytes: 4x3 image with EXIF flag) + EXIF chunk + dummy VP8 chunk.
	var chunks bytes.Buffer
	vp8x := []byte{1 << 3, 0, 0, 0, 3, 0, 0, 2, 0, 0} // 4x3, EXIF flag bit 3
	chunks.WriteString("VP8X")
	_ = binary.Write(&chunks, binary.LittleEndian, uint32(len(vp8x)))
	chunks.Write(vp8x)
	exif := []byte("SECRET_GPS_EXIF_DATA")
	chunks.WriteString("EXIF")
	_ = binary.Write(&chunks, binary.LittleEndian, uint32(len(exif)))
	chunks.Write(exif)
	vp8 := []byte{0, 0, 0, 0x9d, 0x01, 0x2a, 4, 0, 3, 0}
	chunks.WriteString("VP8 ")
	_ = binary.Write(&chunks, binary.LittleEndian, uint32(len(vp8)))
	chunks.Write(vp8)

	var out bytes.Buffer
	out.WriteString("RIFF")
	_ = binary.Write(&out, binary.LittleEndian, uint32(4+chunks.Len()))
	out.WriteString("WEBP")
	out.Write(chunks.Bytes())
	return out.Bytes()
}

func TestPutGetAndStripMetadata(t *testing.T) {
	svc := &Service{Store: NewMemStore(), Now: func() time.Time { return time.Date(2026, 12, 17, 0, 0, 0, 0, time.UTC) }}
	ctx := context.Background()

	// Reject non-image (SVG / HTML).
	if _, err := svc.Put(ctx, "erin", []byte(`<svg xmlns="http://www.w3.org/2000/svg"></svg>`)); err == nil {
		t.Fatal("expected SVG rejected")
	}

	// PNG round-trip.
	m, err := svc.Put(ctx, "erin", makePNG(t, 12, 8))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(m.ID, "2026-") || !strings.HasSuffix(m.ID, ".png") || m.Width != 12 || m.Height != 8 {
		t.Fatalf("unexpected meta: %+v", m)
	}
	ct, data, err := svc.Get(ctx, m.ID)
	if err != nil || ct != "image/png" || len(data) == 0 {
		t.Fatalf("get failed: ct=%s len=%d err=%v", ct, len(data), err)
	}

	// WebP EXIF stripping.
	wm, err := svc.Put(ctx, "erin", makeWebPWithEXIF())
	if err != nil {
		t.Fatalf("webp put: %v", err)
	}
	if wm.Width != 4 || wm.Height != 3 || !strings.HasSuffix(wm.ID, ".webp") {
		t.Fatalf("unexpected webp meta: %+v", wm)
	}
	_, wdata, err := svc.Get(ctx, wm.ID)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(wdata, []byte("SECRET_GPS_EXIF_DATA")) || bytes.Contains(wdata, []byte("EXIF")) {
		t.Fatal("WebP EXIF chunk was not stripped")
	}
}

func TestHTTPMultipartAndHeaders(t *testing.T) {
	svc := &Service{Store: NewMemStore(), Now: func() time.Time { return time.Date(2026, 12, 17, 0, 0, 0, 0, time.UTC) }}
	api := &API{Svc: svc, Auth: func(r *http.Request) (string, error) {
		if r.Header.Get("X-Test-User") == "" {
			return "", ErrNotFound
		}
		return r.Header.Get("X-Test-User"), nil
	}}
	mux := http.NewServeMux()
	api.Register(mux, nil)

	// Multipart upload.
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	fw, _ := mw.CreateFormFile("file", "shot.png")
	_, _ = fw.Write(makePNG(t, 4, 4))
	_ = mw.Close()

	req := httptest.NewRequest("POST", "/api/images", &body)
	req.Header.Set("Content-Type", mw.FormDataContentType())
	req.Header.Set("X-Test-User", "erin")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, req)
	if w.Code != http.StatusCreated {
		t.Fatalf("upload status %d: %s", w.Code, w.Body.String())
	}

	// Unauthenticated GET fails 401.
	id := strings.Split(strings.Split(w.Body.String(), `"id":"`)[1], `"`)[0]
	w2 := httptest.NewRecorder()
	mux.ServeHTTP(w2, httptest.NewRequest("GET", "/img/"+id, nil))
	if w2.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 unauth, got %d", w2.Code)
	}

	// Authenticated GET returns image + strict security headers.
	req3 := httptest.NewRequest("GET", "/img/"+id, nil)
	req3.Header.Set("X-Test-User", "erin")
	w3 := httptest.NewRecorder()
	mux.ServeHTTP(w3, req3)
	if w3.Code != http.StatusOK || w3.Header().Get("Content-Type") != "image/png" ||
		w3.Header().Get("X-Content-Type-Options") != "nosniff" ||
		!strings.Contains(w3.Header().Get("Content-Security-Policy"), "sandbox") ||
		!strings.Contains(w3.Header().Get("Cache-Control"), "immutable") {
		t.Fatalf("bad get response: code=%d headers=%v", w3.Code, w3.Header())
	}
}
