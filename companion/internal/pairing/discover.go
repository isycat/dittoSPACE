package pairing

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// ClientConfig is the public Firebase web config the backend serves at
// GET /companion/config, so the owner never types it (ultra-minimal setup).
// None of it is secret: the same values ship in the web bundle.
type ClientConfig struct {
	ProjectID string `json:"project_id"`
	APIKey    string `json:"api_key"`
	// Database is the Firestore database id. Empty means DefaultDatabase.
	Database string `json:"database,omitempty"`
	// UpdateKey is the base64 ed25519 key that signs companion releases;
	// empty when the server has no self-update.
	UpdateKey string `json:"update_key,omitempty"`
}

// DefaultDatabase is the Firestore database a dittoSPACE install uses when
// /companion/config does not name one (spec: named database "dittospace").
const DefaultDatabase = "dittospace"

// ErrNotReady means the backend is up but its Firebase web app is not
// registered yet (/companion/config answers 503). Not an error of this PC.
var ErrNotReady = errors.New("dittoSPACE is still being set up; try pairing again later")

// Discover fetches the client config from the backend.
func Discover(ctx context.Context, hc *http.Client, backend string) (ClientConfig, error) {
	if hc == nil {
		hc = &http.Client{Timeout: 15 * time.Second}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(backend, "/")+"/companion/config", nil)
	if err != nil {
		return ClientConfig{}, err
	}
	resp, err := hc.Do(req)
	if err != nil {
		return ClientConfig{}, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 16<<10))
	if resp.StatusCode == http.StatusServiceUnavailable {
		return ClientConfig{}, ErrNotReady
	}
	if resp.StatusCode != http.StatusOK {
		return ClientConfig{}, fmt.Errorf("pairing: /companion/config HTTP %d", resp.StatusCode)
	}
	var c ClientConfig
	if err := json.Unmarshal(b, &c); err != nil {
		return ClientConfig{}, err
	}
	if c.ProjectID == "" || c.APIKey == "" {
		return ClientConfig{}, errors.New("pairing: /companion/config is missing project_id or api_key")
	}
	if c.Database == "" {
		c.Database = DefaultDatabase
	}
	return c, nil
}
