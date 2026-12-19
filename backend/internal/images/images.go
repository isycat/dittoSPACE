// Package images handles private image uploads and serving (spec §8, DS-14):
//
//   - POST /api/images (multipart/form-data "file" or raw image/* body, <= 10 MB)
//   - GET  /img/{id}   (session cookie or MCP bearer auth; immutable private cache)
//
// Only PNG, JPEG, WebP and GIF (sniffed from magic bytes) are accepted. Images
// are dimension-checked (<= 8,000 px per side, <= 40 MP) and re-encoded /
// chunk-stripped to remove EXIF, XMP and comment metadata before storing under
// img/<yyyy>/<hash>.<ext> in the private GCS bucket.
package images

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/gif"
	"image/jpeg"
	"image/png"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	MaxBytes     = 10 << 20 // 10 MB (spec §8)
	MaxDimension = 8000     // px per side
	MaxPixels    = 40_000_000
	MaxPerHour   = 60
)

// Meta describes a stored image.
type Meta struct {
	ID          string `json:"id"`
	URL         string `json:"url"`
	ContentType string `json:"content_type"`
	Width       int    `json:"width"`
	Height      int    `json:"height"`
	Bytes       int    `json:"bytes"`
}

// Store persists raw image bytes by object path ("img/2026/<hex>.<ext>").
type Store interface {
	Put(ctx context.Context, object, contentType string, data []byte) error
	Get(ctx context.Context, object string) ([]byte, error)
}

var (
	ErrNotFound = errors.New("not_found")
	ErrInvalid  = errors.New("invalid")
	ErrTooLarge = errors.New("too_large")
	ErrRate     = errors.New("rate_limited")
)

// Error wraps a coded image error.
type Error struct {
	Kind error
	Msg  string
}

func (e *Error) Error() string { return e.Msg }
func (e *Error) Unwrap() error { return e.Kind }

func errf(kind error, f string, a ...any) error {
	return &Error{Kind: kind, Msg: fmt.Sprintf(f, a...)}
}

var idRe = regexp.MustCompile(`^(\d{4})-([0-9a-f]{32})\.(png|jpg|webp|gif)$`)

func extToMIME(ext string) string {
	switch ext {
	case "png":
		return "image/png"
	case "jpg":
		return "image/jpeg"
	case "webp":
		return "image/webp"
	case "gif":
		return "image/gif"
	}
	return ""
}

// Service validates, strips metadata from, stores and fetches images.
type Service struct {
	Store Store
	Now   func() time.Time

	mu   sync.Mutex
	hits map[string][]time.Time
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) allow(actor string, now time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.hits == nil {
		s.hits = map[string][]time.Time{}
	}
	keep := s.hits[actor][:0]
	for _, t := range s.hits[actor] {
		if now.Sub(t) < time.Hour {
			keep = append(keep, t)
		}
	}
	if len(keep) >= MaxPerHour {
		s.hits[actor] = keep
		return false
	}
	s.hits[actor] = append(keep, now)
	return true
}

// Put validates raw bytes, strips metadata, stores the image and returns its Meta.
func (s *Service) Put(ctx context.Context, actor string, raw []byte) (Meta, error) {
	if s.Store == nil {
		return Meta{}, errors.New("image storage not configured")
	}
	if len(raw) == 0 {
		return Meta{}, errf(ErrInvalid, "empty image")
	}
	if len(raw) > MaxBytes {
		return Meta{}, errf(ErrTooLarge, "image over %d MB", MaxBytes>>20)
	}
	ct := sniffType(raw)
	if ct == "" {
		return Meta{}, errf(ErrInvalid, "only PNG, JPEG, WebP or GIF images are allowed")
	}
	if !s.allow(actor, s.now()) {
		return Meta{}, errf(ErrRate, "at most %d image uploads per hour", MaxPerHour)
	}
	clean, w, h, ext, err := cleanAndCheck(ct, raw)
	if err != nil {
		return Meta{}, err
	}
	sum := sha256.Sum256(clean)
	year := s.now().UTC().Format("2006")
	hash := hex.EncodeToString(sum[:16])
	id := year + "-" + hash + "." + ext
	obj := "img/" + year + "/" + hash + "." + ext
	if err := s.Store.Put(ctx, obj, ct, clean); err != nil {
		return Meta{}, err
	}
	return Meta{ID: id, URL: "/img/" + id, ContentType: ct, Width: w, Height: h, Bytes: len(clean)}, nil
}

// Get fetches a stored image by id (or "/img/<id>").
func (s *Service) Get(ctx context.Context, id string) (contentType string, data []byte, err error) {
	if s.Store == nil {
		return "", nil, errf(ErrNotFound, "image storage not configured")
	}
	id = strings.TrimPrefix(strings.TrimSpace(id), "/img/")
	m := idRe.FindStringSubmatch(id)
	if m == nil {
		return "", nil, errf(ErrNotFound, "no image %s", id)
	}
	obj := "img/" + m[1] + "/" + m[2] + "." + m[3]
	b, err := s.Store.Get(ctx, obj)
	if err != nil {
		return "", nil, err
	}
	if b == nil {
		return "", nil, errf(ErrNotFound, "no image %s", id)
	}
	return extToMIME(m[3]), b, nil
}

func sniffType(b []byte) string {
	if len(b) >= 12 && string(b[0:4]) == "RIFF" && string(b[8:12]) == "WEBP" {
		return "image/webp"
	}
	switch http.DetectContentType(b) {
	case "image/png":
		return "image/png"
	case "image/jpeg":
		return "image/jpeg"
	case "image/gif":
		return "image/gif"
	}
	return ""
}

func checkDims(w, h int) error {
	if w <= 0 || h <= 0 {
		return errf(ErrInvalid, "image has zero dimensions")
	}
	if w > MaxDimension || h > MaxDimension {
		return errf(ErrTooLarge, "image dimensions %dx%d exceed %d px limit", w, h, MaxDimension)
	}
	if int64(w)*int64(h) > MaxPixels {
		return errf(ErrTooLarge, "image resolution %dx%d exceeds 40 MP limit", w, h)
	}
	return nil
}

func cleanAndCheck(ct string, raw []byte) ([]byte, int, int, string, error) {
	switch ct {
	case "image/png":
		cfg, err := png.DecodeConfig(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad PNG: %v", err)
		}
		if err := checkDims(cfg.Width, cfg.Height); err != nil {
			return nil, 0, 0, "", err
		}
		img, err := png.Decode(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad PNG: %v", err)
		}
		var buf bytes.Buffer
		if err := png.Encode(&buf, img); err != nil {
			return nil, 0, 0, "", err
		}
		return buf.Bytes(), cfg.Width, cfg.Height, "png", nil

	case "image/jpeg":
		cfg, err := jpeg.DecodeConfig(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad JPEG: %v", err)
		}
		if err := checkDims(cfg.Width, cfg.Height); err != nil {
			return nil, 0, 0, "", err
		}
		img, err := jpeg.Decode(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad JPEG: %v", err)
		}
		var buf bytes.Buffer
		if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: 88}); err != nil {
			return nil, 0, 0, "", err
		}
		return buf.Bytes(), cfg.Width, cfg.Height, "jpg", nil

	case "image/gif":
		cfg, err := gif.DecodeConfig(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad GIF: %v", err)
		}
		if err := checkDims(cfg.Width, cfg.Height); err != nil {
			return nil, 0, 0, "", err
		}
		g, err := gif.DecodeAll(bytes.NewReader(raw))
		if err != nil {
			return nil, 0, 0, "", errf(ErrInvalid, "bad GIF: %v", err)
		}
		var buf bytes.Buffer
		if err := gif.EncodeAll(&buf, g); err != nil {
			return nil, 0, 0, "", err
		}
		return buf.Bytes(), cfg.Width, cfg.Height, "gif", nil

	case "image/webp":
		clean, w, h, err := cleanWebP(raw)
		if err != nil {
			return nil, 0, 0, "", err
		}
		if err := checkDims(w, h); err != nil {
			return nil, 0, 0, "", err
		}
		return clean, w, h, "webp", nil
	}
	return nil, 0, 0, "", errf(ErrInvalid, "unsupported image type")
}

// cleanWebP parses the RIFF WebP container to read image dimensions and strip
// metadata chunks (EXIF, XMP, ICCP) without external dependencies.
func cleanWebP(b []byte) ([]byte, int, int, error) {
	if len(b) < 20 || string(b[0:4]) != "RIFF" || string(b[8:12]) != "WEBP" {
		return nil, 0, 0, errf(ErrInvalid, "bad WebP header")
	}
	var out bytes.Buffer
	out.Write([]byte("RIFF\x00\x00\x00\x00WEBP"))
	w, h := 0, 0
	pos := 12
	for pos+8 <= len(b) {
		fourcc := string(b[pos : pos+4])
		size := int(binary.LittleEndian.Uint32(b[pos+4 : pos+8]))
		if size < 0 || pos+8+size > len(b) {
			return nil, 0, 0, errf(ErrInvalid, "truncated WebP chunk %s", fourcc)
		}
		payload := b[pos+8 : pos+8+size]
		pad := size & 1
		pos += 8 + size + pad

		switch fourcc {
		case "EXIF", "XMP ", "ICCP":
			continue // strip metadata chunks
		case "VP8X":
			if len(payload) < 10 {
				return nil, 0, 0, errf(ErrInvalid, "bad VP8X chunk")
			}
			// Clear ICC/EXIF/XMP flags (bits 5, 3, 2) since we strip those chunks.
			cp := append([]byte(nil), payload...)
			cp[0] &^= (1 << 5) | (1 << 3) | (1 << 2)
			payload = cp
			w = 1 + (int(payload[4]) | int(payload[5])<<8 | int(payload[6])<<16)
			h = 1 + (int(payload[7]) | int(payload[8])<<8 | int(payload[9])<<16)
		case "VP8 ":
			if len(payload) >= 10 && payload[3] == 0x9d && payload[4] == 0x01 && payload[5] == 0x2a && w == 0 {
				w = int(binary.LittleEndian.Uint16(payload[6:8]) & 0x3fff)
				h = int(binary.LittleEndian.Uint16(payload[8:10]) & 0x3fff)
			}
		case "VP8L":
			if len(payload) >= 5 && payload[0] == 0x2f && w == 0 {
				bits := binary.LittleEndian.Uint32(payload[1:5])
				w = int(bits&0x3fff) + 1
				h = int((bits>>14)&0x3fff) + 1
			}
		}
		out.WriteString(fourcc)
		var sz [4]byte
		binary.LittleEndian.PutUint32(sz[:], uint32(len(payload)))
		out.Write(sz[:])
		out.Write(payload)
		if len(payload)&1 == 1 {
			out.WriteByte(0)
		}
	}
	if w == 0 || h == 0 {
		return nil, 0, 0, errf(ErrInvalid, "WebP missing dimensions")
	}
	res := out.Bytes()
	binary.LittleEndian.PutUint32(res[4:8], uint32(len(res)-8))
	return res, w, h, nil
}

// --- HTTP API ---

// API serves POST /api/images and GET /img/{id}.
type API struct {
	Svc *Service
	// Auth returns the caller's actor id (member session OR valid MCP bearer token).
	Auth func(*http.Request) (string, error)
}

// Register mounts POST /api/images and GET /img/{id}.
func (a *API) Register(mux *http.ServeMux, limit func(http.Handler) http.Handler) {
	wrap := func(h http.HandlerFunc) http.Handler {
		if limit != nil {
			return limit(h)
		}
		return h
	}
	mux.Handle("POST /api/images", wrap(a.upload))
	mux.Handle("GET /img/{id}", wrap(a.serve))
}

func (a *API) upload(w http.ResponseWriter, r *http.Request) {
	actor, err := a.Auth(r)
	if err != nil || actor == "" {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "not_signed_in"})
		return
	}
	var raw []byte
	ct := r.Header.Get("Content-Type")
	if strings.HasPrefix(ct, "multipart/form-data") {
		r.Body = http.MaxBytesReader(w, r.Body, MaxBytes+64<<10)
		if err := r.ParseMultipartForm(MaxBytes); err != nil {
			writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": "too_large", "message": "image over 10 MB"})
			return
		}
		var file io.ReadCloser
		if f, _, err := r.FormFile("file"); err == nil {
			file = f
		} else if r.MultipartForm != nil {
			for _, fhs := range r.MultipartForm.File {
				if len(fhs) > 0 {
					file, err = fhs[0].Open()
					break
				}
			}
		}
		if file == nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid", "message": "missing multipart file field"})
			return
		}
		defer file.Close()
		raw, err = io.ReadAll(io.LimitReader(file, MaxBytes+1))
		if err != nil || len(raw) > MaxBytes {
			writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": "too_large", "message": "image over 10 MB"})
			return
		}
	} else if strings.HasPrefix(ct, "image/") {
		raw, err = io.ReadAll(http.MaxBytesReader(w, r.Body, MaxBytes+1))
		if err != nil || len(raw) > MaxBytes {
			writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": "too_large", "message": "image over 10 MB"})
			return
		}
	} else {
		writeJSON(w, http.StatusUnsupportedMediaType, map[string]string{"error": "invalid", "message": "send multipart/form-data or image/*"})
		return
	}
	meta, err := a.Svc.Put(r.Context(), actor, raw)
	if err != nil {
		writeErr(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, meta)
}

func (a *API) serve(w http.ResponseWriter, r *http.Request) {
	if _, err := a.Auth(r); err != nil {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	ct, data, err := a.Svc.Get(r.Context(), r.PathValue("id"))
	if err != nil {
		if errors.Is(err, ErrNotFound) {
			w.Header().Set("Cache-Control", "no-store")
			http.NotFound(w, r)
			return
		}
		http.Error(w, "unavailable", http.StatusServiceUnavailable)
		return
	}
	w.Header().Set("Content-Type", ct)
	w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; sandbox")
	_, _ = w.Write(data)
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, err error) {
	code := http.StatusInternalServerError
	errCode := "unavailable"
	switch {
	case errors.Is(err, ErrInvalid):
		code, errCode = http.StatusBadRequest, "invalid"
	case errors.Is(err, ErrTooLarge):
		code, errCode = http.StatusRequestEntityTooLarge, "too_large"
	case errors.Is(err, ErrRate):
		code, errCode = http.StatusTooManyRequests, "rate_limited"
	case errors.Is(err, ErrNotFound):
		code, errCode = http.StatusNotFound, "not_found"
	}
	writeJSON(w, code, map[string]string{"error": errCode, "message": err.Error()})
}

// --- Stores ---

// MemStore is an in-memory Store for tests and local runs.
type MemStore struct {
	mu   sync.Mutex
	objs map[string][]byte
}

func NewMemStore() *MemStore { return &MemStore{objs: map[string][]byte{}} }

func (m *MemStore) Put(_ context.Context, object, _ string, data []byte) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.objs[object] = append([]byte(nil), data...)
	return nil
}

func (m *MemStore) Get(_ context.Context, object string) ([]byte, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	b, ok := m.objs[object]
	if !ok {
		return nil, nil
	}
	return append([]byte(nil), b...), nil
}

// GCSStore keeps images in a private Cloud Storage bucket using the Cloud Run
// metadata server token and plain GCS JSON API over HTTPS.
type GCSStore struct {
	Bucket string
	HTTP   *http.Client
	Token  func(ctx context.Context) (string, error) // optional override for tests
	Base   string                                  // optional override for tests

	mu     sync.Mutex
	tok    string
	tokExp time.Time
}

func (g *GCSStore) client() *http.Client {
	if g.HTTP != nil {
		return g.HTTP
	}
	return &http.Client{Timeout: 20 * time.Second}
}

func (g *GCSStore) token(ctx context.Context) (string, error) {
	if g.Token != nil {
		return g.Token(ctx)
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.tok != "" && time.Now().Before(g.tokExp) {
		return g.tok, nil
	}
	req, _ := http.NewRequestWithContext(ctx, "GET", "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token", nil)
	req.Header.Set("Metadata-Flavor", "Google")
	resp, err := g.client().Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	var t struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&t); err != nil || t.AccessToken == "" {
		return "", fmt.Errorf("metadata token: %v (HTTP %d)", err, resp.StatusCode)
	}
	g.tok, g.tokExp = t.AccessToken, time.Now().Add(time.Duration(t.ExpiresIn-60)*time.Second)
	return g.tok, nil
}

func (g *GCSStore) base() string {
	if g.Base != "" {
		return strings.TrimRight(g.Base, "/")
	}
	return "https://storage.googleapis.com"
}

func (g *GCSStore) Put(ctx context.Context, object, contentType string, data []byte) error {
	tok, err := g.token(ctx)
	if err != nil {
		return err
	}
	u := fmt.Sprintf("%s/upload/storage/v1/b/%s/o?uploadType=media&name=%s", g.base(), url.PathEscape(g.Bucket), url.QueryEscape(object))
	req, _ := http.NewRequestWithContext(ctx, "POST", u, bytes.NewReader(data))
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Content-Type", contentType)
	resp, err := g.client().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("gcs image put: HTTP %d %s", resp.StatusCode, strings.TrimSpace(string(msg)))
	}
	return nil
}

func (g *GCSStore) Get(ctx context.Context, object string) ([]byte, error) {
	tok, err := g.token(ctx)
	if err != nil {
		return nil, err
	}
	u := fmt.Sprintf("%s/storage/v1/b/%s/o/%s?alt=media", g.base(), url.PathEscape(g.Bucket), url.PathEscape(object))
	req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	resp, err := g.client().Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, nil
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("gcs image get: HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, MaxBytes+1))
}

var _ image.Config
