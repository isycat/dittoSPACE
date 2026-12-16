package wake

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// Claude routine fire API [V today: https://platform.claude.com/docs/en/api/claude-code/routines-fire]:
// POST https://api.anthropic.com/v1/claude_code/routines/{trig_id}/fire,
// Authorization: Bearer sk-ant-oat01-..., anthropic-version required, body
// optional. 200 returns {type, claude_code_session_id, claude_code_session_url}.
// 429 carries Retry-After. No idempotency key. Experimental API.
const AnthropicVersion = "2023-06-01" // the page: "accepts every version from 2023-06-01 on and behaves the same"

const FireTimeout = 5 * time.Second // spec §5.1

type FireResult struct {
	SessionID  string
	SessionURL string
	Status     int
	RetryAfter time.Duration
}

type Firer interface {
	Fire(ctx context.Context, fireURL, token, text string) (FireResult, error)
}

// HTTPFirer fires the routine with a short text (WakeText: only the coordinator id), so one
// relay routine per Claude account serves all its coordinators (the fire
// token can only be made by hand on claude.ai). The wake text never travels
// in the fire (spec §5.4); the run fetches it with wake_relay.
type HTTPFirer struct{ Client *http.Client }

// ValidFireURL accepts only the documented host and path shape, so a pasted
// URL cannot point the backend at another host.
func ValidFireURL(u string) bool {
	p, err := url.Parse(u)
	if err != nil || p.Scheme != "https" || p.Host != "api.anthropic.com" || p.RawQuery != "" || p.User != nil {
		return false
	}
	parts := strings.Split(strings.TrimPrefix(p.Path, "/"), "/")
	return len(parts) == 5 && parts[0] == "v1" && parts[1] == "claude_code" && parts[2] == "routines" &&
		strings.HasPrefix(parts[3], "trig_") && parts[4] == "fire"
}

func (f HTTPFirer) Fire(ctx context.Context, fireURL, token, text string) (FireResult, error) {
	if !ValidFireURL(fireURL) {
		return FireResult{}, fmt.Errorf("fire URL not an api.anthropic.com routine fire URL")
	}
	c := f.Client
	if c == nil {
		c = &http.Client{Timeout: FireTimeout}
	}
	ctx, cancel := context.WithTimeout(ctx, FireTimeout)
	defer cancel()
	var reqBody io.Reader
	if text != "" {
		var buf bytes.Buffer
		enc := json.NewEncoder(&buf)
		enc.SetEscapeHTML(false) // keep > and & as they are
		_ = enc.Encode(map[string]string{"text": text})
		reqBody = bytes.NewReader(bytes.TrimRight(buf.Bytes(), "\n"))
	}
	req, _ := http.NewRequestWithContext(ctx, "POST", fireURL, reqBody)
	if reqBody != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("anthropic-version", AnthropicVersion)
	resp, err := c.Do(req)
	if err != nil {
		return FireResult{}, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 16<<10))
	res := FireResult{Status: resp.StatusCode}
	if ra := resp.Header.Get("Retry-After"); ra != "" {
		if n, err := strconv.Atoi(ra); err == nil {
			res.RetryAfter = time.Duration(n) * time.Second
		}
	}
	if resp.StatusCode != 200 {
		var e struct {
			Error struct{ Type, Message string } `json:"error"`
		}
		_ = json.Unmarshal(body, &e)
		return res, fmt.Errorf("fire: HTTP %d %s", resp.StatusCode, e.Error.Type)
	}
	var ok struct {
		SessionID  string `json:"claude_code_session_id"`
		SessionURL string `json:"claude_code_session_url"`
	}
	_ = json.Unmarshal(body, &ok)
	res.SessionID, res.SessionURL = ok.SessionID, ok.SessionURL
	return res, nil
}

// WakeText is the fire text for a wake: the coordinator id only. The relay
// routine's prompt takes it, calls wake_relay and passes the wake on.
func WakeText(coordinator string) string { return "dittoSPACE wake for coordinator: " + coordinator }

// NewSessionText is the fire text that asks the relay routine to start work
// itself as a fresh session with this seed prompt (chat's @all-runtimes).
func NewSessionText(seed string) string { return "new: " + seed }

// FireRuntime fires a Claude runtime's relay routine with text (e.g.
// NewSessionText) and returns the new session. ErrNoRuntimeTask if the runtime
// has no routine set.
func (d *Dispatcher) FireRuntime(ctx context.Context, runtime, text string) (FireResult, error) {
	var fireURL, enc string
	d.Store.View(func(st *store.State) {
		if wt := st.RuntimeWakeTasks[runtime]; wt != nil {
			fireURL, enc = wt.FireURL, wt.TokenEnc
		}
	})
	if fireURL == "" {
		return FireResult{}, ErrNoRuntimeTask
	}
	tok, err := d.token(ctx, enc)
	if err != nil {
		return FireResult{}, err
	}
	return d.Firer.Fire(ctx, fireURL, tok, text)
}

// ErrNoRuntimeTask: the Claude runtime has no relay routine yet.
var ErrNoRuntimeTask = errors.New("no wake routine set for this Claude runtime")

// ClaudeCoordinatorTitle is the title claude.ai gives a project's coordinator
// session, e.g. Project coordinator ("exampleCAD"). Sessions swap; the title
// stays, so a relay addresses the newest session with it.
func ClaudeCoordinatorTitle(project string) string {
	return `Project coordinator ("` + project + `")`
}
