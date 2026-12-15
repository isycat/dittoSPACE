package codex

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"testing"
	"time"
)

// fakeServer imitates app-server: it answers the calls the companion makes
// and records them.
type fakeServer struct {
	t       *testing.T
	in      *bufio.Scanner
	out     io.Writer
	methods chan map[string]any
}

func (f *fakeServer) send(v any) {
	b, _ := json.Marshal(v)
	_, _ = f.out.Write(append(b, '\n'))
}

func (f *fakeServer) run() {
	for f.in.Scan() {
		var m map[string]any
		if err := json.Unmarshal(f.in.Bytes(), &m); err != nil {
			f.t.Errorf("bad json from client: %v", err)
			return
		}
		if _, bad := m["jsonrpc"]; bad {
			f.t.Errorf("client must not send the jsonrpc field")
		}
		f.methods <- m
		id, hasID := m["id"]
		if !hasID {
			continue
		}
		switch m["method"] {
		case "initialize":
			f.send(map[string]any{"id": id, "result": map[string]any{"userAgent": "fake"}})
		case "thread/start":
			f.send(map[string]any{"id": id, "result": map[string]any{"thread": map[string]any{"id": "thr_1"}}})
		case "thread/resume":
			f.send(map[string]any{"id": id, "result": map[string]any{"thread": map[string]any{"id": "thr_1"}}})
		case "turn/start":
			f.send(map[string]any{"id": id, "result": map[string]any{"turn": map[string]any{"id": "turn_1"}}})
			f.send(map[string]any{"method": "turn/started", "params": map[string]any{"threadId": "thr_1", "turn": map[string]any{"id": "turn_1"}}})
		case "turn/steer":
			f.send(map[string]any{"id": id, "result": map[string]any{"turnId": "turn_1"}})
		default:
			f.send(map[string]any{"id": id, "error": map[string]any{"code": -32601, "message": "nope"}})
		}
	}
}

func next(t *testing.T, ch chan map[string]any) map[string]any {
	t.Helper()
	select {
	case m := <-ch:
		return m
	case <-time.After(2 * time.Second):
		t.Fatal("timeout")
	}
	return nil
}

func TestWakeFlow(t *testing.T) {
	cr, sw := io.Pipe() // server -> client
	sr, cw := io.Pipe() // client -> server
	f := &fakeServer{t: t, in: bufio.NewScanner(sr), out: sw, methods: make(chan map[string]any, 20)}
	go f.run()
	c := NewClient(cr, cw, nil)
	ctx := context.Background()

	if err := c.Initialize(ctx, "0.1.0"); err != nil {
		t.Fatal(err)
	}
	if m := next(t, f.methods); m["method"] != "initialize" {
		t.Fatal(m)
	}
	if m := next(t, f.methods); m["method"] != "initialized" || m["id"] != nil {
		t.Fatalf("want initialized notification, got %v", m)
	}

	const sentence = "dittoSPACE wake w_1. Quiet mode: off. Call inbox_read with this wake id and repeat until it returns idle."
	th, err := c.Wake(ctx, "", sentence, ThreadOptions{Cwd: "/work"})
	if err != nil || th != "thr_1" {
		t.Fatalf("%s %v", th, err)
	}
	if m := next(t, f.methods); m["method"] != "thread/start" {
		t.Fatal(m)
	}
	m := next(t, f.methods)
	in := m["params"].(map[string]any)["input"].([]any)[0].(map[string]any)
	if m["method"] != "turn/start" || in["type"] != "text" || in["text"] != sentence {
		t.Fatalf("turn/start: %v", m)
	}

	// turn/started arrives; a second wake must steer the running turn.
	deadline := time.Now().Add(2 * time.Second)
	for c.ActiveTurn("thr_1") == "" && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if _, err := c.Wake(ctx, "thr_1", sentence, ThreadOptions{}); err != nil {
		t.Fatal(err)
	}
	m = next(t, f.methods)
	if m["method"] != "turn/steer" || m["params"].(map[string]any)["expectedTurnId"] != "turn_1" {
		t.Fatalf("want steer with expectedTurnId, got %v", m)
	}

	// Turn ends; next wake resumes and starts a new turn.
	f.send(map[string]any{"method": "turn/completed", "params": map[string]any{"threadId": "thr_1", "turn": map[string]any{"id": "turn_1"}}})
	for c.ActiveTurn("thr_1") != "" {
		time.Sleep(5 * time.Millisecond)
	}
	if _, err := c.Wake(ctx, "thr_1", sentence, ThreadOptions{}); err != nil {
		t.Fatal(err)
	}
	if m := next(t, f.methods); m["method"] != "thread/resume" {
		t.Fatal(m)
	}
	if m := next(t, f.methods); m["method"] != "turn/start" {
		t.Fatal(m)
	}
}

func TestDeclinesApprovals(t *testing.T) {
	cr, sw := io.Pipe()
	sr, cw := io.Pipe()
	_ = NewClient(cr, cw, nil)
	go func() {
		b, _ := json.Marshal(map[string]any{"id": 9, "method": "item/commandExecution/requestApproval", "params": map[string]any{}})
		_, _ = sw.Write(append(b, '\n'))
	}()
	sc := bufio.NewScanner(sr)
	if !sc.Scan() {
		t.Fatal("no reply")
	}
	var m map[string]any
	_ = json.Unmarshal(sc.Bytes(), &m)
	if m["id"].(float64) != 9 || m["result"].(map[string]any)["decision"] != "decline" {
		t.Fatalf("got %v", m)
	}
}
