// Package deliveries listens to this device's pending deliveries in
// Firestore (spec §5.4 "Delivery path for local routes", proof 3).
//
// Query: deliveries where device == <own> and state == "pending" (and the
// routes this process handles). The rules allow a companion to read only
// deliveries whose device equals its token's device claim (spec §3.5), and
// Firestore only allows a listener whose query can be proven against the
// rule, so the device filter is mandatory.
// [V] https://firebase.google.com/docs/firestore/security/rules-query
//
// The Go server SDK is normally used with admin credentials. Here it runs
// with the companion's Firebase ID token as its OAuth bearer, the same way
// the mobile SDKs send it over gRPC. That this works in production under
// rules is exactly proof 3 [I]. The emulator test in this package checks
// the rules side.
package deliveries

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	"cloud.google.com/go/firestore"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Routes (spec §2.5 deliveries.route).
const (
	RouteCodex       = "codex-app-server"
	RouteAntigravity = "antigravity-sidecar" // name kept for the backend; delivered by the tray, no sidecar
	RouteControl     = "control"
	RouteNotify      = "notify" // a notification card for the owner (no coordinator is woken)
	// RouteStartThread starts a new primary thread (a new coordinator) in a
	// runtime project on this PC (spec §5.8, @all-runtimes). Kind is the
	// runtime kind (codex | antigravity), RuntimeProject the app's project,
	// Title the thread title, Cmd the first message. The ack's address is
	// the new thread or conversation id.
	RouteStartThread = "start-thread"
)

// Delivery is the part of deliveries/{wake_id} the companion needs.
type Delivery struct {
	WakeID      string    `firestore:"-"`
	Coordinator string    `firestore:"coordinator"`
	Runtime     string    `firestore:"runtime"`
	Route       string    `firestore:"route"`
	Device      string    `firestore:"device"`
	State       string    `firestore:"state"`
	Cmd         string    `firestore:"cmd"`
	Attempts    int       `firestore:"attempts"`
	Quiet       bool      `firestore:"quiet"`
	Session     string    `firestore:"session"` // route address: Codex thread id, Antigravity conversation id
	Created     time.Time `firestore:"created"`

	// RouteNotify only: what the card says. Text is shown, never run.
	Kind   string `firestore:"kind"` // announcement | mention | paused
	Title  string `firestore:"title"`
	Body   string `firestore:"body"`
	Ref    string `firestore:"ref"`
	Link   string `firestore:"link"`   // web app path
	Detail string `firestore:"detail"` // announcement: "ack" when it asks to be acknowledged

	RuntimeProject string `firestore:"runtime_project"` // RouteStartThread

	// Wakes: what happened, inline and fenced as untrusted (backend store.Digest).
	Digest string `firestore:"digest"`
}

// Key identifies one attempt: Resend reuses the wake id with attempts+1.
func (d Delivery) Key() string { return fmt.Sprintf("%s#%d", d.WakeID, d.Attempts) }

// Handler processes one delivery. It must ack through the backend itself;
// the listener never writes to Firestore (clients only read, spec §2.5).
type Handler func(ctx context.Context, d Delivery)

// Listener runs one Firestore snapshot listener and calls Handler once per
// new delivery attempt.
type Listener struct {
	Client  *firestore.Client
	Device  string
	Routes  []string // empty = all routes
	Handler Handler
	Log     *slog.Logger
	// OnAuthError is called on UNAUTHENTICATED/PERMISSION_DENIED so the
	// caller can refresh the token (or mark the device unpaired).
	OnAuthError func(error)
	// OnState reports connected/disconnected changes for the tray.
	OnState func(connected bool, err error)

	mu      sync.Mutex
	seen    map[string]time.Time
	restart chan struct{}
}

// Query builds the listener query. Exported so the emulator test checks the
// exact query the companion uses.
func Query(c *firestore.Client, device string, routes []string) firestore.Query {
	q := c.Collection("deliveries").Where("device", "==", device).Where("state", "==", "pending")
	switch len(routes) {
	case 0:
	case 1:
		q = q.Where("route", "==", routes[0])
	default:
		q = q.Where("route", "in", routes)
	}
	return q
}

// Restart drops the current stream and opens a new one, e.g. after Windows
// resumes from sleep (WM_POWERBROADCAST / PBT_APMRESUMEAUTOMATIC).
func (l *Listener) Restart() {
	l.mu.Lock()
	ch := l.restart
	l.mu.Unlock()
	if ch != nil {
		select {
		case ch <- struct{}{}:
		default:
		}
	}
}

// Run blocks until ctx ends, reconnecting with backoff (1 s doubling to
// 60 s). Reconnects are driven by stream errors, not by a timer.
func (l *Listener) Run(ctx context.Context) error {
	if l.Log == nil {
		l.Log = slog.Default()
	}
	l.mu.Lock()
	l.seen = map[string]time.Time{}
	l.restart = make(chan struct{}, 1)
	l.mu.Unlock()

	backoff := time.Second
	for ctx.Err() == nil {
		err := l.listenOnce(ctx)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if errors.Is(err, errRestart) {
			backoff = time.Second
			continue
		}
		l.state(false, err)
		code := status.Code(err)
		if code == codes.Unauthenticated || code == codes.PermissionDenied {
			if l.OnAuthError != nil {
				l.OnAuthError(err)
			}
		}
		l.Log.Warn("delivery listener stopped", "err", err, "retry_in", backoff)
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(backoff):
		case <-l.restart:
		}
		if backoff < time.Minute {
			backoff *= 2
		}
	}
	return ctx.Err()
}

var errRestart = errors.New("restart requested")

func (l *Listener) listenOnce(parent context.Context) error {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	restarted := make(chan struct{})
	go func() {
		select {
		case <-l.restart:
			close(restarted)
			cancel()
		case <-ctx.Done():
		}
	}()

	it := Query(l.Client, l.Device, l.Routes).Snapshots(ctx)
	defer it.Stop()
	first := true
	for {
		snap, err := it.Next()
		if err != nil {
			select {
			case <-restarted:
				return errRestart
			default:
			}
			return err
		}
		if first {
			l.state(true, nil)
			first = false
		}
		for _, ch := range snap.Changes {
			if ch.Kind == firestore.DocumentRemoved {
				continue // acked by the backend, or no longer pending
			}
			var d Delivery
			if err := ch.Doc.DataTo(&d); err != nil {
				l.Log.Warn("bad delivery doc", "id", ch.Doc.Ref.ID, "err", err)
				continue
			}
			d.WakeID = ch.Doc.Ref.ID
			if d.Device != l.Device || d.State != "pending" {
				continue // defensive; the query already filters
			}
			if !l.firstTime(d.Key()) {
				continue
			}
			l.Handler(ctx, d)
		}
	}
}

// firstTime records the attempt and reports whether it is new. Entries older
// than a day are dropped (deliveries expire after 30 days, spec §2.5, but a
// pending one older than a day has long been re-sent with a new attempt).
func (l *Listener) firstTime(key string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := time.Now()
	if _, ok := l.seen[key]; ok {
		return false
	}
	for k, t := range l.seen {
		if now.Sub(t) > 24*time.Hour {
			delete(l.seen, k)
		}
	}
	l.seen[key] = now
	return true
}

func (l *Listener) state(c bool, err error) {
	if l.OnState != nil {
		l.OnState(c, err)
	}
}
