// Package codex drives `codex app-server` over stdio to deliver wakes to a
// Codex thread (spec §5.4 "Codex local", proof 4).
//
// Protocol, checked against the openai/codex source on 2026-12-15
// (codex-rs/app-server-protocol/src/protocol/common.rs, v1.rs, v2/turn.rs,
// v2/thread.rs, rpc.rs):
//
//   - One JSON message per line on stdin/stdout. JSON-RPC 2.0 shaped, but
//     without the "jsonrpc" field ("We do not do true JSON-RPC 2.0", rpc.rs).
//
//   - initialize {clientInfo:{name,title,version}} then the "initialized"
//     notification.
//
//   - thread/start {cwd?, approvalPolicy?, ...} -> {thread:{id}, ...}
//
//   - thread/resume {threadId} -> {thread:{id}, ...}
//
//   - turn/start {threadId, input:[{type:"text", text}]} -> {turn:{id}}
//
//   - turn/steer {threadId, input, expectedTurnId} -> {turnId}
//
//   - notifications turn/started and turn/completed {threadId, turn:{id}}
//
//   - server requests such as item/commandExecution/requestApproval expect
//     {decision}. Nobody is at the keyboard for a wake, so the companion
//     declines; a proof-4 run that hits one fails (approval policy, Q9).
//
//   - thread/resume on a thread another process writes (the Codex desktop
//     app) fails with -32600 "... already has an active writer". Then the
//     wake goes on the thread's durable queue: thread/queue/add {threadId,
//     input, clientUserMessageId} (experimental: initialize must send
//     capabilities.experimentalApi). clientUserMessageId is the wake id, and
//     thread/queue/list is checked first so a re-sent wake isn't doubled.
//
//   - Start prefers `codex app-server proxy`, which relays to the running
//     app's control socket, so the wake reaches the owning session directly.
//
// [I] Not run against a real Codex yet: that is proof 4 on the owner's PC.
// app-server is for personal local use only [V review E6].
package codex

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"strings"
	"sync"
	"time"
)

// Client is one app-server connection.
type Client struct {
	Log *slog.Logger
	// Shared is true when connected via `codex app-server proxy` to the running
	// Codex app's server, where turn/steer and turn/start can act directly on
	// existing threads without locking the app out.
	Shared bool

	w      io.Writer
	wmu    sync.Mutex
	mu     sync.Mutex
	nextID int64
	calls  map[int64]chan rpcResult
	active map[string]string // threadId -> running turn id
	// ours: threads this process loaded (resume/start). Loading makes it
	// the thread's only writer, so the Codex app shows "This is open in
	// another app" and can't send; we unsubscribe when our turn ends.
	ours   map[string]bool
	closed chan struct{}
	err    error
}

type rpcResult struct {
	result json.RawMessage
	err    *RPCError
}

// RPCError is a JSON-RPC error from app-server.
type RPCError struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
}

func (e *RPCError) Error() string { return fmt.Sprintf("codex: %d %s", e.Code, e.Message) }

type wire struct {
	ID     *json.RawMessage `json:"id,omitempty"`
	Method string           `json:"method,omitempty"`
	Params json.RawMessage  `json:"params,omitempty"`
	Result json.RawMessage  `json:"result,omitempty"`
	Error  *RPCError        `json:"error,omitempty"`
}

// NewClient starts reading r in the background. Close r to stop.
func NewClient(r io.Reader, w io.Writer, log *slog.Logger) *Client {
	if log == nil {
		log = slog.Default()
	}
	c := &Client{Log: log, w: w, calls: map[int64]chan rpcResult{}, active: map[string]string{}, ours: map[string]bool{}, closed: make(chan struct{})}
	go c.read(r)
	return c
}

// Done is closed when the connection ends.
func (c *Client) Done() <-chan struct{} { return c.closed }

func (c *Client) read(r io.Reader) {
	sc := bufio.NewScanner(r)
	sc.Buffer(make([]byte, 0, 64<<10), 16<<20)
	for sc.Scan() {
		var m wire
		if err := json.Unmarshal(sc.Bytes(), &m); err != nil {
			c.Log.Warn("codex: bad line", "err", err)
			continue
		}
		switch {
		case m.Method != "" && m.ID != nil:
			c.serverRequest(*m.ID, m.Method, m.Params)
		case m.Method != "":
			c.notification(m.Method, m.Params)
		case m.ID != nil:
			var id int64
			if json.Unmarshal(*m.ID, &id) != nil {
				continue
			}
			c.mu.Lock()
			ch := c.calls[id]
			delete(c.calls, id)
			c.mu.Unlock()
			if ch != nil {
				ch <- rpcResult{m.Result, m.Error}
			}
		}
	}
	c.mu.Lock()
	c.err = sc.Err()
	if c.err == nil {
		c.err = io.EOF
	}
	for id, ch := range c.calls {
		close(ch)
		delete(c.calls, id)
	}
	c.mu.Unlock()
	close(c.closed)
}

func (c *Client) send(v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	c.wmu.Lock()
	defer c.wmu.Unlock()
	_, err = c.w.Write(append(b, '\n'))
	return err
}

// Call sends a request and waits for its response.
func (c *Client) Call(ctx context.Context, method string, params, out any) error {
	c.mu.Lock()
	if c.err != nil {
		c.mu.Unlock()
		return c.err
	}
	c.nextID++
	id := c.nextID
	ch := make(chan rpcResult, 1)
	c.calls[id] = ch
	c.mu.Unlock()
	if err := c.send(map[string]any{"id": id, "method": method, "params": params}); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		c.mu.Lock()
		delete(c.calls, id)
		c.mu.Unlock()
		return ctx.Err()
	case res, ok := <-ch:
		if !ok {
			return errors.New("codex: app-server closed")
		}
		if res.err != nil {
			return res.err
		}
		if out != nil {
			return json.Unmarshal(res.result, out)
		}
		return nil
	}
}

// Notify sends a notification.
func (c *Client) Notify(method string, params any) error {
	m := map[string]any{"method": method}
	if params != nil {
		m["params"] = params
	}
	return c.send(m)
}

func (c *Client) notification(method string, params json.RawMessage) {
	var p struct {
		ThreadID string `json:"threadId"`
		Turn     struct {
			ID string `json:"id"`
		} `json:"turn"`
	}
	switch method {
	case "turn/started":
		if json.Unmarshal(params, &p) == nil {
			c.mu.Lock()
			c.active[p.ThreadID] = p.Turn.ID
			c.mu.Unlock()
		}
	case "turn/completed":
		if json.Unmarshal(params, &p) == nil {
			c.mu.Lock()
			if c.active[p.ThreadID] == p.Turn.ID {
				delete(c.active, p.ThreadID)
			}
			release := c.ours[p.ThreadID] && c.active[p.ThreadID] == ""
			c.mu.Unlock()
			if release {
				go c.Release(p.ThreadID)
			}
		}
	}
}

func (c *Client) serverRequest(id json.RawMessage, method string, _ json.RawMessage) {
	c.Log.Warn("codex: server request declined (no one at the keyboard)", "method", method)
	switch method {
	case "item/commandExecution/requestApproval", "item/fileChange/requestApproval":
		_ = c.send(map[string]any{"id": id, "result": map[string]string{"decision": "decline"}})
	default:
		_ = c.send(map[string]any{"id": id, "error": RPCError{Code: -32601, Message: "dittoSPACE companion does not handle " + method}})
	}
}

// Release unloads a thread this process loaded, so the Codex app can write
// to it again.
func (c *Client) Release(threadID string) {
	c.mu.Lock()
	if !c.ours[threadID] || c.active[threadID] != "" {
		c.mu.Unlock()
		return
	}
	delete(c.ours, threadID)
	c.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := c.Call(ctx, "thread/unsubscribe", map[string]any{"threadId": threadID}, nil); err != nil {
		c.Log.Warn("codex: release thread", "thread", threadID, "err", err)
		return
	}
	c.Log.Info("codex: released thread", "thread", threadID)
}

// BusyWithOurs reports a turn running in a thread this process loaded.
func (c *Client) BusyWithOurs() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	for id := range c.ours {
		if c.active[id] != "" {
			return true
		}
	}
	return false
}

func (c *Client) markOurs(threadID string) {
	c.mu.Lock()
	c.ours[threadID] = true
	c.mu.Unlock()
}

// ActiveTurn returns the running turn of a thread, if any.
func (c *Client) ActiveTurn(threadID string) string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.active[threadID]
}

// Initialize performs the handshake.
func (c *Client) Initialize(ctx context.Context, version string) error {
	err := c.Call(ctx, "initialize", map[string]any{
		"clientInfo": map[string]any{"name": "dittospace_companion", "title": "dittoSPACE companion", "version": version},
		// thread/queue/* (used when another Codex process owns the thread)
		// is experimental and needs this opt-in.
		"capabilities": map[string]any{"experimentalApi": true},
	}, nil)
	if err != nil {
		return err
	}
	return c.Notify("initialized", nil)
}

// ThreadOptions are passed to thread/start for a bridge-owned thread.
type ThreadOptions struct {
	Cwd            string `json:"cwd,omitempty"`
	ApprovalPolicy string `json:"approvalPolicy,omitempty"`
}

func textInput(s string) []map[string]any {
	return []map[string]any{{"type": "text", "text": s}}
}

// Wake delivers sentence to a coordinator's Codex thread so it shows in the
// owner's Codex app. An existing thread is never loaded into this process:
// that would run the turn hidden from the user and lock the app out ("This is
// open in another app"). The wake goes on the thread's durable queue (one
// entry per wake id); the Codex app runs it at once when the thread is open
// and idle, after the running turn otherwise, and when they opens the thread
// if it isn't loaded. threadID "" starts a new thread here (start-thread), is
// released when its first turn ends, and is then the app's like any other.
func (c *Client) Wake(ctx context.Context, threadID, sentence, wakeID string, opts ThreadOptions) (string, error) {
	if threadID != "" {
		if c.Shared && c.tryDirectWake(ctx, threadID, sentence, wakeID) {
			return threadID, nil
		}
		if err := c.Enqueue(ctx, threadID, sentence, wakeID); err != nil {
			return threadID, err
		}
		return threadID, nil
	}
	var th struct {
		Thread struct {
			ID string `json:"id"`
		} `json:"thread"`
	}
	if err := c.Call(ctx, "thread/start", opts, &th); err != nil {
		return "", fmt.Errorf("thread/start: %w", err)
	}
	threadID = th.Thread.ID
	c.markOurs(threadID)
	if err := c.Call(ctx, "turn/start", map[string]any{"threadId": threadID, "input": textInput(sentence)}, nil); err != nil {
		go c.Release(threadID)
		return threadID, fmt.Errorf("turn/start: %w", err)
	}
	return threadID, nil
}

// tryDirectWake steers an in-progress turn or starts a turn directly when
// connected to the shared Codex app-server (proxy mode). Returns false on any
// failure so the caller falls back cleanly to Enqueue.
func (c *Client) tryDirectWake(ctx context.Context, threadID, sentence, wakeID string) bool {
	var turns struct {
		Data []struct {
			ID     string `json:"id"`
			Status string `json:"status"`
		} `json:"data"`
	}
	if err := c.Call(ctx, "thread/turns/list", map[string]any{
		"threadId": threadID, "limit": 1, "itemsView": "notLoaded",
	}, &turns); err != nil {
		return false
	}
	if len(turns.Data) > 0 && turns.Data[0].Status == "inProgress" && turns.Data[0].ID != "" {
		params := map[string]any{
			"threadId":       threadID,
			"expectedTurnId": turns.Data[0].ID,
			"input":          textInput(sentence),
		}
		if wakeID != "" {
			params["clientUserMessageId"] = wakeID
		}
		if err := c.Call(ctx, "turn/steer", params, nil); err == nil {
			c.Log.Info("codex: steered running turn", "thread", threadID, "turn", turns.Data[0].ID, "wake", wakeID)
			return true
		}
		return false
	}
	if err := c.Call(ctx, "turn/start", map[string]any{"threadId": threadID, "input": textInput(sentence)}, nil); err == nil {
		c.Log.Info("codex: started turn on shared server", "thread", threadID, "wake", wakeID)
		return true
	}
	return false
}

// StillQueued reports whether the wake is still waiting on the thread's
// queue, i.e. no Codex app has the thread open to run it.
func (c *Client) StillQueued(ctx context.Context, threadID, wakeID string) (bool, error) {
	q, err := c.Queued(ctx, threadID)
	if err != nil {
		return false, err
	}
	for _, e := range q {
		if e.ClientUserMessageID == wakeID {
			return true, nil
		}
	}
	return false, nil
}

// IsActiveWriter reports the app-server error for a thread that another
// Codex process (such as the desktop app) is writing.
func IsActiveWriter(err error) bool {
	var re *RPCError
	return errors.As(err, &re) && strings.Contains(re.Message, "active writer")
}

// QueuedSubmission is one entry on a thread's durable queue.
type QueuedSubmission struct {
	ID                  string `json:"id"`
	ClientUserMessageID string `json:"clientUserMessageId"`
}

// Queued lists the thread's durable queue.
func (c *Client) Queued(ctx context.Context, threadID string) ([]QueuedSubmission, error) {
	var all []QueuedSubmission
	cursor := ""
	for page := 0; page < 20; page++ {
		params := map[string]any{"threadId": threadID, "limit": 100}
		if cursor != "" {
			params["cursor"] = cursor
		}
		var res struct {
			Data       []QueuedSubmission `json:"data"`
			NextCursor *string            `json:"nextCursor"`
		}
		if err := c.Call(ctx, "thread/queue/list", params, &res); err != nil {
			return nil, fmt.Errorf("thread/queue/list: %w", err)
		}
		all = append(all, res.Data...)
		if res.NextCursor == nil || *res.NextCursor == "" {
			break
		}
		cursor = *res.NextCursor
	}
	return all, nil
}

// Enqueue adds the wake to the thread's durable queue once: a wake whose id
// is already queued is left alone, so a re-sent wake is not doubled.
func (c *Client) Enqueue(ctx context.Context, threadID, sentence, wakeID string) error {
	q, err := c.Queued(ctx, threadID)
	if err != nil {
		return err
	}
	for _, s := range q {
		if wakeID != "" && s.ClientUserMessageID == wakeID {
			c.Log.Info("codex: wake already queued", "thread", threadID, "wake", wakeID, "submission", s.ID)
			return nil
		}
	}
	id := wakeID
	if id == "" {
		id = fmt.Sprintf("dittospace-%d", time.Now().UnixNano())
	}
	var res struct {
		QueuedSubmission QueuedSubmission `json:"queuedSubmission"`
	}
	if err := c.Call(ctx, "thread/queue/add", map[string]any{
		"threadId": threadID, "input": textInput(sentence), "clientUserMessageId": id,
	}, &res); err != nil {
		return fmt.Errorf("thread/queue/add: %w", err)
	}
	c.Log.Info("codex: wake queued for the Codex app", "thread", threadID, "wake", wakeID, "submission", res.QueuedSubmission.ID)
	return nil
}
