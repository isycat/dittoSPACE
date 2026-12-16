package wake

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
)

// Secrets holds Claude routine fire tokens outside the state store (owner
// rule: credentials only in Secret Manager, never Firestore or files, not even
// encrypted). The store keeps only "sm:<key>".
type Secrets interface {
	Put(ctx context.Context, key, value string) error
	Get(ctx context.Context, key string) (string, error)
	Delete(ctx context.Context, key string) error
}

const secretRef = "sm:"

// SecretManager keeps every fire token in ONE Secret Manager secret, as a JSON
// object {key: token}; each change adds a version. The service account needs
// only secretAccessor and secretVersionAdder on that one secret.
type SecretManager struct {
	Secret string       // projects/<p>/secrets/<name>
	HTTP   *http.Client // authorized (cloud-platform scope)

	mu sync.Mutex
}

func (s *SecretManager) load(ctx context.Context) (map[string]string, error) {
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://secretmanager.googleapis.com/v1/"+s.Secret+"/versions/latest:access", nil)
	resp, err := s.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	m := map[string]string{}
	if resp.StatusCode == 404 || resp.StatusCode == 400 && strings.Contains(s.peek(resp), "no versions") {
		return m, nil // no version yet
	}
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("secret manager access: HTTP %d", resp.StatusCode)
	}
	var out struct {
		Payload struct{ Data string } `json:"payload"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		return nil, err
	}
	b, err := base64.StdEncoding.DecodeString(out.Payload.Data)
	if err != nil {
		return nil, err
	}
	if len(b) > 0 {
		if err := json.Unmarshal(b, &m); err != nil {
			return nil, err
		}
	}
	return m, nil
}

func (s *SecretManager) peek(resp *http.Response) string {
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<10))
	return string(b)
}

func (s *SecretManager) Get(ctx context.Context, key string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := s.load(ctx)
	if err != nil {
		return "", err
	}
	v, ok := m[key]
	if !ok {
		return "", fmt.Errorf("no fire token stored for %s", key)
	}
	return v, nil
}

func (s *SecretManager) Put(ctx context.Context, key, value string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := s.load(ctx)
	if err != nil {
		return err
	}
	m[key] = value
	return s.addVersion(ctx, m)
}

// Delete removes one token: a new version without it. Older versions still
// hold it until they are destroyed (gcloud secrets versions destroy).
func (s *SecretManager) Delete(ctx context.Context, key string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	m, err := s.load(ctx)
	if err != nil {
		return err
	}
	if _, ok := m[key]; !ok {
		return nil
	}
	delete(m, key)
	return s.addVersion(ctx, m)
}

func (s *SecretManager) addVersion(ctx context.Context, m map[string]string) error {
	b, _ := json.Marshal(m)
	body, _ := json.Marshal(map[string]any{"payload": map[string]string{"data": base64.StdEncoding.EncodeToString(b)}})
	req, _ := http.NewRequestWithContext(ctx, "POST", "https://secretmanager.googleapis.com/v1/"+s.Secret+":addVersion", bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	resp, err := s.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("secret manager addVersion: HTTP %d", resp.StatusCode)
	}
	return nil
}

func (s *MemSecrets) Delete(_ context.Context, k string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.m, k)
	return nil
}

// MemSecrets is Secrets in memory (tests, local runs).
type MemSecrets struct {
	mu sync.Mutex
	m  map[string]string
}

func (s *MemSecrets) Put(_ context.Context, k, v string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.m == nil {
		s.m = map[string]string{}
	}
	s.m[k] = v
	return nil
}

func (s *MemSecrets) Get(_ context.Context, k string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	v, ok := s.m[k]
	if !ok {
		return "", fmt.Errorf("no fire token stored for %s", k)
	}
	return v, nil
}

// storeToken keeps a fire token in Secrets and returns the reference the
// state store keeps. Without Secrets it refuses: no credential in the store.
func (d *Dispatcher) storeToken(ctx context.Context, key, token string) (string, error) {
	if d.Secrets == nil {
		return "", fmt.Errorf("fire tokens need Secret Manager (DS_WAKE_SECRET), which is not set")
	}
	if err := d.Secrets.Put(ctx, key, token); err != nil {
		return "", err
	}
	return secretRef + key, nil
}

// token reads a fire token back from its reference. Old encrypted values
// (before Secret Manager) still decrypt with Keys.
func (d *Dispatcher) token(ctx context.Context, ref string) (string, error) {
	if k, ok := strings.CutPrefix(ref, secretRef); ok {
		if d.Secrets == nil {
			return "", fmt.Errorf("Secret Manager not configured")
		}
		return d.Secrets.Get(ctx, k)
	}
	return d.Keys.Decrypt(ref)
}
