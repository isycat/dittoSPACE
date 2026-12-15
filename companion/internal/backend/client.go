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
	"net/url"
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

// Action posts /companion/action: a button on a notification card.
func (c *Client) Action(ctx context.Context, wakeID, action string) error {
	return c.post(ctx, "/companion/action", map[string]string{"wake_id": wakeID, "action": action})
}

// Presence posts /companion/presence.
func (c *Client) Presence(ctx context.Context, p Presence) error {
	return c.post(ctx, "/companion/presence", p)
}

// Coordinator is one coordinator on this PC's runtimes, with its live
// status (GET /companion/coordinators).
type Coordinator struct {
	ID      string `json:"id"`
	Project string `json:"project"`
	Runtime string `json:"runtime"`
	Kind    string `json:"kind"`
	Label   string `json:"label"`
	Status  string `json:"status"` // idle | woken | working | paused | disabled
}

// Coordinators lists the coordinators on the runtimes this PC serves plus
// the Claude Code installs it connected (claude: their runtime ids).
func (c *Client) Coordinators(ctx context.Context, claude []string) ([]Coordinator, error) {
	var out struct {
		Coordinators []Coordinator `json:"coordinators"`
	}
	q := url.Values{}
	if len(claude) > 0 {
		q.Set("claude", strings.Join(claude, ","))
	}
	path := "/companion/coordinators"
	if len(q) > 0 {
		path += "?" + q.Encode()
	}
	err := c.do(ctx, http.MethodGet, path, nil, &out)
	return out.Coordinators, err
}

// ErrNotYet: the owner hasn't approved yet (404).
var ErrNotYet = errors.New("not approved yet")

// OAuthCode collects, once, the code the owner just approved for runtime
// with this OAuth state (GET /companion/oauth-code).
func (c *Client) OAuthCode(ctx context.Context, runtime, state string) (string, error) {
	var out struct {
		Code string `json:"code"`
	}
	q := url.Values{"runtime": {runtime}, "state": {state}}
	err := c.do(ctx, http.MethodGet, "/companion/oauth-code?"+q.Encode(), nil, &out)
	if err != nil && strings.Contains(err.Error(), "HTTP 404") {
		return "", ErrNotYet
	}
	return out.Code, err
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
	return c.do(ctx, http.MethodPost, path, body, nil)
}

// do sends a request; body nil means no body. out, if set, gets the JSON
// reply.
func (c *Client) do(ctx context.Context, method, path string, body []byte, out any) error {
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(c.Base, "/")+path, rd)
	if err != nil {
		return err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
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
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 256<<10))
	switch {
	case resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden:
		return fmt.Errorf("%w: %s", ErrUnauthorized, path)
	case resp.StatusCode/100 != 2:
		if len(b) > 300 {
			b = b[:300]
		}
		return fmt.Errorf("backend: %s HTTP %d: %s", path, resp.StatusCode, strings.TrimSpace(string(b)))
	}
	if out != nil {
		return json.Unmarshal(b, out)
	}
	return nil
}
