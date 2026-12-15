package store

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// GCSPersister keeps the snapshot as one object in a private Cloud Storage
// bucket, using the Cloud Run service account from the metadata server.
// Plain JSON API over HTTPS, so no client library [V today:
// https://cloud.google.com/storage/docs/json_api/v1/objects/insert,
// https://cloud.google.com/run/docs/container-contract#metadata-server].
//
// Proof stub only: production keeps this data in Firestore (spec §2.5).
type GCSPersister struct {
	Bucket, Object string
	HTTP           *http.Client

	mu     sync.Mutex
	tok    string
	tokExp time.Time
}

// ParseGCS reads "bucket/object/path".
func ParseGCS(spec string) (*GCSPersister, error) {
	i := strings.IndexByte(spec, '/')
	if i <= 0 || i == len(spec)-1 {
		return nil, fmt.Errorf("DS_STATE_GCS must be bucket/object")
	}
	return &GCSPersister{Bucket: spec[:i], Object: spec[i+1:]}, nil
}

func (g *GCSPersister) client() *http.Client {
	if g.HTTP != nil {
		return g.HTTP
	}
	return &http.Client{Timeout: 10 * time.Second}
}

func (g *GCSPersister) token() (string, error) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.tok != "" && time.Now().Before(g.tokExp) {
		return g.tok, nil
	}
	req, _ := http.NewRequest("GET", "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token", nil)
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

func (g *GCSPersister) Load() ([]byte, error) {
	tok, err := g.token()
	if err != nil {
		return nil, err
	}
	u := fmt.Sprintf("https://storage.googleapis.com/storage/v1/b/%s/o/%s?alt=media", url.PathEscape(g.Bucket), url.PathEscape(g.Object))
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	resp, err := g.client().Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == 404 {
		return nil, nil
	}
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("gcs load: HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 8<<20))
}

func (g *GCSPersister) Save(b []byte) error {
	tok, err := g.token()
	if err != nil {
		return err
	}
	u := fmt.Sprintf("https://storage.googleapis.com/upload/storage/v1/b/%s/o?uploadType=media&name=%s", url.PathEscape(g.Bucket), url.QueryEscape(g.Object))
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "POST", u, bytes.NewReader(b))
	req.Header.Set("Authorization", "Bearer "+tok)
	req.Header.Set("Content-Type", "application/yaml")
	resp, err := g.client().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return fmt.Errorf("gcs save: HTTP %d %s", resp.StatusCode, msg)
	}
	return nil
}

// Open streams another object of the same bucket (nil, nil for none).
// The caller closes it.
func (g *GCSPersister) Open(ctx context.Context, object string) (io.ReadCloser, error) {
	tok, err := g.token()
	if err != nil {
		return nil, err
	}
	u := fmt.Sprintf("https://storage.googleapis.com/storage/v1/b/%s/o/%s?alt=media", url.PathEscape(g.Bucket), url.PathEscape(object))
	req, _ := http.NewRequestWithContext(ctx, "GET", u, nil)
	req.Header.Set("Authorization", "Bearer "+tok)
	c := &http.Client{Timeout: 5 * time.Minute, Transport: g.client().Transport}
	resp, err := c.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode == 404 {
		resp.Body.Close()
		return nil, nil
	}
	if resp.StatusCode != 200 {
		resp.Body.Close()
		return nil, fmt.Errorf("gcs open %s: HTTP %d", object, resp.StatusCode)
	}
	return resp.Body, nil
}
