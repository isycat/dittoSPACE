package codex

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"testing"
	"time"
)

// fakeServer imitates app-server: it answers the calls the companion makes
// and records them.
type fakeServer struct {
	t           *testing.T
	in          *bufio.Scanner
	out         io.Writer
	methods     chan map[string]any
	owned       bool     // thread/resume answers "active writer"
	runningTurn string   // non-empty: thread/turns/list returns this turn as inProgress
	queue       []string // clientUserMessageIds on the thread's queue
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
			if f.owned {
				f.send(map[string]any{"id": id, "error": map[string]any{"code": -32600, "message": "thread thr_1 already has an active writer"}})
				continue
			}
			f.send(map[string]any{"id": id, "result": map[string]any{"thread": map[string]any{"id": "thr_1"}}})
		case "turn/start":
			f.send(map[string]any{"id": id, "result": map[string]any{"turn": map[string]any{"id": "turn_1"}}})
			f.send(map[string]any{"method": "turn/started", "params": map[string]any{"threadId": "thr_1", "turn": map[string]any{"id": "turn_1"}}})
		case "thread/unsubscribe":
			f.send(map[string]any{"id": id, "result": map[string]any{"status": "unsubscribed"}})
		case "turn/steer":
			f.send(map[string]any{"id": id, "result": map[string]any{"turnId": "turn_1"}})
		case "thread/turns/list":
			var data []any
			if f.runningTurn != "" {
				data = append(data, map[string]any{"id": f.runningTurn, "status": "inProgress"})
			}
			f.send(map[string]any{"id": id, "result": map[string]any{"data": data}})
		case "thread/queue/list":
			var data []any
			for i, q := range f.queue {
				data = append(data, map[string]any{"id": fmt.Sprint("sub_", i), "clientUserMessageId": q, "input": []any{}})
			}
			f.send(map[string]any{"id": id, "result": map[string]any{"data": data, "nextCursor": nil}})
		case "thread/queue/add":
			p := m["params"].(map[string]any)
			f.queue = append(f.queue, p["clientUserMessageId"].(string))
			f.send(map[string]any{"id": id, "result": map[string]any{"queuedSubmission": map[string]any{"id": fmt.Sprint("sub_", len(f.queue)-1), "clientUserMessageId": p["clientUserMessageId"]}}})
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
	th, err := c.Wake(ctx, "", sentence, "w_1", ThreadOptions{Cwd: "/work"})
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

	// Our new thread's turn ends: we let go so the Codex app can write.
	f.send(map[string]any{"method": "turn/completed", "params": map[string]any{"threadId": "thr_1", "turn": map[string]any{"id": "turn_1"}}})
	if m := next(t, f.methods); m["method"] != "thread/unsubscribe" || m["params"].(map[string]any)["threadId"] != "thr_1" {
		t.Fatalf("want thread/unsubscribe after our turn, got %v", m)
	}

	// A wake for an existing thread only goes on its queue: never
	// thread/resume (hidden turn, app locked out).
	if _, err := c.Wake(ctx, "thr_1", sentence, "w_2", ThreadOptions{}); err != nil {
		t.Fatal(err)
	}
	if m := next(t, f.methods); m["method"] != "thread/queue/list" {
		t.Fatal(m)
	}
	if m := next(t, f.methods); m["method"] != "thread/queue/add" {
		t.Fatal(m)
	}
	if q, err := c.StillQueued(ctx, "thr_1", "w_2"); err != nil || !q {
		t.Fatalf("still queued: %v %v", q, err)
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

// A thread the Codex desktop app is writing: the wake goes on the thread's
// queue once, and a re-sent wake with the same id is not queued again.
func TestWakeQueuesWhenAnotherAppOwnsTheThread(t *testing.T) {
	cr, sw := io.Pipe()
	sr, cw := io.Pipe()
	f := &fakeServer{t: t, in: bufio.NewScanner(sr), out: sw, methods: make(chan map[string]any, 50), owned: true}
	go f.run()
	c := NewClient(cr, cw, nil)
	ctx := context.Background()
	if err := c.Initialize(ctx, "0.1.0"); err != nil {
		t.Fatal(err)
	}
	m := next(t, f.methods)
	caps, _ := m["params"].(map[string]any)["capabilities"].(map[string]any)
	if caps["experimentalApi"] != true {
		t.Fatalf("initialize must opt into experimentalApi: %v", m)
	}
	next(t, f.methods) // initialized
	for i := 0; i < 2; i++ {
		th, err := c.Wake(ctx, "thr_1", "wake", "w_9", ThreadOptions{})
		if err != nil || th != "thr_1" {
			t.Fatalf("wake %d: %q %v", i, th, err)
		}
	}
	if len(f.queue) != 1 || f.queue[0] != "w_9" {
		t.Fatalf("queue = %v, want exactly [w_9]", f.queue)
	}
	for len(f.methods) > 0 {
		if m := <-f.methods; m["method"] == "turn/start" || m["method"] == "thread/resume" {
			t.Fatal("must not load or run an existing thread here")
		}
	}
}

func TestWakeSteersWhenShared(t *testing.T) {
	cr, sw := io.Pipe()
	sr, cw := io.Pipe()
	f := &fakeServer{t: t, in: bufio.NewScanner(sr), out: sw, methods: make(chan map[string]any, 50), runningTurn: "turn_live"}
	go f.run()
	c := NewClient(cr, cw, nil)
	c.Shared = true
	ctx := context.Background()
	if err := c.Initialize(ctx, "0.1.0"); err != nil {
		t.Fatal(err)
	}
	next(t, f.methods) // initialize
	next(t, f.methods) // initialized

	if _, err := c.Wake(ctx, "thr_1", "wake now", "w_steer", ThreadOptions{}); err != nil {
		t.Fatal(err)
	}
	if m := next(t, f.methods); m["method"] != "thread/turns/list" {
		t.Fatalf("want thread/turns/list, got %v", m)
	}
	m := next(t, f.methods)
	if m["method"] != "turn/steer" || m["params"].(map[string]any)["expectedTurnId"] != "turn_live" {
		t.Fatalf("want turn/steer with expectedTurnId=turn_live, got %v", m)
	}
	if len(f.queue) != 0 {
		t.Fatalf("steered wake should not queue, got %v", f.queue)
	}
}
