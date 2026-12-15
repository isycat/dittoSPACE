// Package seen records when a runtime or coordinator last really did
// something: an authenticated MCP call, or a companion's presence or ack.
// A token being issued does not count. Times live in memory and are saved
// to the store at most every SaveEvery per key, so a restart loses at most
// that much.
package seen

import (
	"sync"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// SaveEvery limits store writes per key.
const SaveEvery = 5 * time.Minute

// ConnectedFor is how recent a sighting must be to count as connected.
const ConnectedFor = 10 * time.Minute

type Tracker struct {
	Store *store.Store
	Now   func() time.Time

	mu    sync.Mutex
	mem   map[string]time.Time
	saved map[string]time.Time
}

func (t *Tracker) now() time.Time {
	if t.Now != nil {
		return t.Now()
	}
	return time.Now()
}

// Runtime and Coordinator record a sighting. Safe on a nil Tracker.
func (t *Tracker) Runtime(id string)     { t.touch("runtime:" + id) }
func (t *Tracker) Coordinator(id string) { t.touch("coordinator:" + id) }

func (t *Tracker) touch(key string) {
	if t == nil {
		return
	}
	now := t.now().UTC()
	t.mu.Lock()
	if t.mem == nil {
		t.mem, t.saved = map[string]time.Time{}, map[string]time.Time{}
	}
	t.mem[key] = now
	save := now.Sub(t.saved[key]) >= SaveEvery
	if save {
		t.saved[key] = now
	}
	t.mu.Unlock()
	if save && t.Store != nil {
		_ = t.Store.Update(func(st *store.State) error {
			st.Seen[key] = now
			return nil
		})
	}
}

// LastIn returns the last sighting, reading st (call inside Store.View).
func (t *Tracker) LastIn(st *store.State, key string) time.Time {
	last := st.Seen[key]
	if t != nil {
		t.mu.Lock()
		if m := t.mem[key]; m.After(last) {
			last = m
		}
		t.mu.Unlock()
	}
	return last
}

// State is never_used | connected | idle, given that sign-in exists.
func State(last, now time.Time) string {
	switch {
	case last.IsZero():
		return "never_used"
	case now.Sub(last) < ConnectedFor:
		return "connected"
	default:
		return "idle"
	}
}
