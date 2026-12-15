// Package codex drives `codex app-server` over stdio to deliver wakes to a
// Codex thread (spec §5.4 "Codex local", proof 4).
//
// Protocol, checked against the openai/codex source on 2026-12-15
// (codex-rs/app-server-protocol/src/protocol/common.rs, v1.rs, v2/turn.rs,
// v2/thread.rs, rpc.rs):
//   - One JSON message per line on stdin/stdout. JSON-RPC 2.0 shaped, but
//     without the "jsonrpc" field ("We do not do true JSON-RPC 2.0", rpc.rs).
//   - initialize {clientInfo:{name,title,version}} then the "initialized"
//     notification.
//   - thread/start {cwd?, approvalPolicy?, ...} -> {thread:{id}, ...}
//   - thread/resume {threadId} -> {thread:{id}, ...}
//   - turn/start {threadId, input:[{type:"text", text}]} -> {turn:{id}}
//   - turn/steer {threadId, input, expectedTurnId} -> {turnId}
//   - notifications turn/started and turn/completed {threadId, turn:{id}}
//   - server requests such as item/commandExecution/requestApproval expect
//     {decision}. Nobody is at the keyboard for a wake, so the companion
//     declines; a proof-4 run that hits one fails (approval policy, Q9).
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
	"sync"
)

// Client is one app-server connection.
type Client struct {
	Log *slog.Logger

	w      io.Writer
	wmu    sync.Mutex
	mu     sync.Mutex
	nextID int64
	calls  map[int64]chan rpcResult
	active map[string]string // threadId -> running turn id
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
	c := &Client{Log: log, w: w, calls: map[int64]chan rpcResult{}, active: map[string]string{}, closed: make(chan struct{})}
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
			c.mu.Unlock()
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

// Wake delivers the wake sentence to the agent's thread. With threadID empty
// it starts a new bridge-owned thread. It returns the thread id, which the
// companion sends back in the ack as the agent's address (spec §5.4).
func (c *Client) Wake(ctx context.Context, threadID, sentence string, opts ThreadOptions) (string, error) {
	var th struct {
		Thread struct {
			ID string `json:"id"`
		} `json:"thread"`
	}
	if threadID == "" {
		if err := c.Call(ctx, "thread/start", opts, &th); err != nil {
			return "", fmt.Errorf("thread/start: %w", err)
		}
		threadID = th.Thread.ID
	} else if c.ActiveTurn(threadID) == "" {
		// Load it into this app-server process (no-op cost if loaded).
		if err := c.Call(ctx, "thread/resume", map[string]any{"threadId": threadID}, &th); err != nil {
			return threadID, fmt.Errorf("thread/resume: %w", err)
		}
	}
	if turn := c.ActiveTurn(threadID); turn != "" {
		err := c.Call(ctx, "turn/steer", map[string]any{"threadId": threadID, "input": textInput(sentence), "expectedTurnId": turn}, nil)
		if err == nil {
			return threadID, nil
		}
		// The turn may have just ended; fall through to a new turn.
		c.Log.Info("codex: steer failed, starting a turn", "err", err)
	}
	var ts struct {
		Turn struct {
			ID string `json:"id"`
		} `json:"turn"`
	}
	if err := c.Call(ctx, "turn/start", map[string]any{"threadId": threadID, "input": textInput(sentence)}, &ts); err != nil {
		return threadID, fmt.Errorf("turn/start: %w", err)
	}
	return threadID, nil
}
