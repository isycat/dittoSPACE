// Package updates serves companion releases (spec §6, self-update):
//
//	GET /companion/update/latest.json      signed release manifest
//	GET /companion/update/latest.json.sig  base64 ed25519 signature of it
//	GET /companion/update/files/{build}/{platform}  the binary
//
// Releases sit in a private bucket in the deployment's region under Prefix:
// <prefix>latest.json, written by companion/scripts/release.sh, names each
// platform's object with its sha256 and size. This server signs the
// manifest it serves with the update key from the secrets file (Secret
// Manager); the companion pins the matching public key from
// /companion/config the first time it pairs. Nothing is signed on the
// build machine and no key is ever in a file there.
package updates

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"regexp"
	"strconv"
	"sync"
	"time"
)

// Bucket reads objects (store.GCSPersister.Open).
type Bucket interface {
	Open(ctx context.Context, object string) (io.ReadCloser, error)
}

// Stored is <prefix>latest.json as the release script writes it.
type Stored struct {
	Version string                `json:"version"`
	Build   int64                 `json:"build"`
	Assets  string                `json:"assets"`
	Files   map[string]StoredFile `json:"files"`
}

// StoredFile is one platform's binary in the bucket.
type StoredFile struct {
	Object string `json:"object"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

// Manifest is what the companion reads (companion/internal/update.Manifest).
type Manifest struct {
	Version string          `json:"version"`
	Build   int64           `json:"build"`
	Assets  string          `json:"assets"`
	Files   map[string]File `json:"files"`
}

// File URLs are paths on this server; the companion resolves them against
// the manifest's own URL.
type File struct {
	URL    string `json:"url"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

// Server serves releases.
type Server struct {
	Bucket Bucket
	Prefix string // e.g. "companion-releases/"
	Key    ed25519.PrivateKey
	Log    *slog.Logger

	mu      sync.Mutex
	cached  *Stored
	raw     []byte
	sig     string
	fetched time.Time
}

// ParseKey reads a base64 32-byte ed25519 seed.
func ParseKey(s string) (ed25519.PrivateKey, error) {
	b, err := base64.StdEncoding.DecodeString(s)
	if err != nil || len(b) != ed25519.SeedSize {
		return nil, fmt.Errorf("update_key must be a base64 32-byte ed25519 seed")
	}
	return ed25519.NewKeyFromSeed(b), nil
}

// Forget drops the cached manifest so the next request reads the bucket.
func (s *Server) Forget() {
	s.mu.Lock()
	s.cached = nil
	s.mu.Unlock()
}

// PublicKey is the base64 public key the companion pins.
func (s *Server) PublicKey() string {
	return base64.StdEncoding.EncodeToString(s.Key.Public().(ed25519.PublicKey))
}

var platformRe = regexp.MustCompile(`^[a-z0-9]+-[a-z0-9]+$`)

// latest reads the stored manifest at most once a minute.
func (s *Server) latest(ctx context.Context) (*Stored, []byte, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cached != nil && time.Since(s.fetched) < time.Minute {
		return s.cached, s.raw, s.sig, nil
	}
	rc, err := s.Bucket.Open(ctx, s.Prefix+"latest.json")
	if err != nil {
		return nil, nil, "", err
	}
	if rc == nil {
		return nil, nil, "", nil
	}
	defer rc.Close()
	var st Stored
	if err := json.NewDecoder(io.LimitReader(rc, 1<<20)).Decode(&st); err != nil {
		return nil, nil, "", fmt.Errorf("latest.json: %w", err)
	}
	m := Manifest{Version: st.Version, Build: st.Build, Assets: st.Assets, Files: map[string]File{}}
	for p, f := range st.Files {
		if !platformRe.MatchString(p) || len(f.SHA256) != 64 || f.Size <= 0 {
			continue
		}
		m.Files[p] = File{URL: "/companion/update/files/" + strconv.FormatInt(st.Build, 10) + "/" + p, SHA256: f.SHA256, Size: f.Size}
	}
	raw, err := json.Marshal(m)
	if err != nil {
		return nil, nil, "", err
	}
	s.cached, s.raw, s.fetched = &st, raw, time.Now()
	s.sig = base64.StdEncoding.EncodeToString(ed25519.Sign(s.Key, raw))
	return s.cached, s.raw, s.sig, nil
}

// Register adds the routes. wrap rate-limits them.
func (s *Server) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	mux.Handle("GET /companion/update/latest.json", wrap(http.HandlerFunc(s.manifest)))
	mux.Handle("GET /companion/update/latest.json.sig", wrap(http.HandlerFunc(s.signature)))
	mux.Handle("GET /companion/update/files/{build}/{platform}", wrap(http.HandlerFunc(s.file)))
}

func (s *Server) get(w http.ResponseWriter, r *http.Request) (*Stored, []byte, string, bool) {
	st, raw, sig, err := s.latest(r.Context())
	if err != nil {
		s.Log.Warn("companion update", "err", err)
		http.Error(w, "unavailable", http.StatusServiceUnavailable)
		return nil, nil, "", false
	}
	if st == nil {
		http.Error(w, "no release", http.StatusNotFound)
		return nil, nil, "", false
	}
	w.Header().Set("Cache-Control", "no-store")
	return st, raw, sig, true
}

func (s *Server) manifest(w http.ResponseWriter, r *http.Request) {
	if _, raw, _, ok := s.get(w, r); ok {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(raw)
	}
}

func (s *Server) signature(w http.ResponseWriter, r *http.Request) {
	if _, _, sig, ok := s.get(w, r); ok {
		w.Header().Set("Content-Type", "text/plain")
		_, _ = io.WriteString(w, sig)
	}
}

func (s *Server) file(w http.ResponseWriter, r *http.Request) {
	st, _, _, ok := s.get(w, r)
	if !ok {
		return
	}
	f, have := st.Files[r.PathValue("platform")]
	if !have || r.PathValue("build") != strconv.FormatInt(st.Build, 10) {
		http.Error(w, "not found", http.StatusNotFound)
		return
	}
	rc, err := s.Bucket.Open(r.Context(), f.Object)
	if err != nil || rc == nil {
		s.Log.Warn("companion update file", "object", f.Object, "err", err)
		http.Error(w, "unavailable", http.StatusServiceUnavailable)
		return
	}
	defer rc.Close()
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Length", strconv.FormatInt(f.Size, 10))
	_, _ = io.Copy(w, io.LimitReader(rc, f.Size))
}
