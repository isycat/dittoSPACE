// Package backend calls the companion endpoints of the dittoSPACE backend
// (spec §11): /companion/ack, /companion/presence, /companion/token. Every
// call carries the companion's Firebase ID token as bearer.
//
// The backend is not built yet; the JSON shapes follow spec §5.4 and §6.5 and
// are the companion's proposal for that thread.
package backend

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// Bearer supplies the current Firebase ID token.
type Bearer func(ctx context.Context) (string, error)

// Client is a small HTTPS client for the backend.
type Client struct {
	Base   string
	Bearer Bearer
	HTTP   *http.Client
}

// ErrUnauthorized is returned on 401/403: refresh the token once, then
// treat the device as unpaired.
var ErrUnauthorized = errors.New("backend: unauthorized")

// Ack reports the outcome of one delivery (spec §5.4).
type Ack struct {
	WakeID  string `json:"wake_id"`
	Result  string `json:"result"` // sent | failed
	Error   string `json:"error,omitempty"`
	Address string `json:"address,omitempty"` // e.g. Codex thread id
	// Presence rides on every ack (spec §6.5).
	Presence *Presence `json:"presence,omitempty"`
}

// QuietState mirrors presence/{device}.quiet.
type QuietState struct {
	On     bool      `json:"on"`
	Reason string    `json:"reason,omitempty"` // manual | steam | game | web
	Since  time.Time `json:"since,omitempty"`
	Until  time.Time `json:"until,omitempty"`
}

// Presence mirrors presence/{device} (spec §2.5).
type Presence struct {
	State     string            `json:"state"` // online | offline | asleep | paused
	Version   string            `json:"version"`
	Quiet     QuietState        `json:"quiet"`
	Runtimes  map[string]string `json:"runtimes,omitempty"` // id: running | stopped | off
	LastError string            `json:"last_error,omitempty"`
}

// Ack posts /companion/ack.
func (c *Client) Ack(ctx context.Context, a Ack) error {
	return c.post(ctx, "/companion/ack", a)
}

// Presence posts /companion/presence.
func (c *Client) Presence(ctx context.Context, p Presence) error {
	return c.post(ctx, "/companion/presence", p)
}

// TokenHash posts the SHA-256 of a new static runtime token (spec §3.3, R14).
func (c *Client) TokenHash(ctx context.Context, runtime, hash string) error {
	return c.post(ctx, "/companion/token", map[string]string{"runtime": runtime, "hash": hash})
}

func (c *Client) post(ctx context.Context, path string, v any) error {
	body, err := json.Marshal(v)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(c.Base, "/")+path, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if c.Bearer != nil {
		tok, err := c.Bearer(ctx)
		if err != nil {
			return err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	hc := c.HTTP
	if hc == nil {
		hc = &http.Client{Timeout: 15 * time.Second}
	}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 4<<10))
	switch {
	case resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden:
		return fmt.Errorf("%w: %s", ErrUnauthorized, path)
	case resp.StatusCode/100 != 2:
		return fmt.Errorf("backend: %s HTTP %d: %s", path, resp.StatusCode, strings.TrimSpace(string(b)))
	}
	return nil
}
