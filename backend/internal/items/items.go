// Package items is the narrow item interface the MCP tools need. The real
// implementation is the git writer (internal/gitstore, owned by another
// work stream); Memory is a fake for the proofs and tests.
package items

import (
	"errors"
	"fmt"
	"sync"
	"time"
)

var ErrNotFound = errors.New("not_found")

type LogEntry struct {
	ID     string    `json:"id"`
	At     time.Time `json:"at"`
	Actor  string    `json:"actor"`
	What   string    `json:"what"`
	BodyMD string    `json:"body_md,omitempty"`
}

type Item struct {
	ID        string     `json:"id"`
	Kind      string     `json:"kind"`
	Project   string     `json:"project"`
	Title     string     `json:"title"`
	State     string     `json:"state"`
	Priority  string     `json:"priority"`
	Assignees []string   `json:"assignees"`
	BodyMD    string     `json:"-"`
	Log       []LogEntry `json:"-"` // newest first
	SHA       string     `json:"-"`
}

type Store interface {
	Get(id string) (Item, error)
	// AppendComment adds a comment log entry and returns the new sha and entry id.
	AppendComment(id, actor, textMD string) (sha, entryID string, err error)
}

// Memory is an in-memory Store.
type Memory struct {
	mu    sync.Mutex
	items map[string]*Item
	n     int
}

func NewMemory(seed ...Item) *Memory {
	m := &Memory{items: map[string]*Item{}}
	for _, it := range seed {
		it := it
		if it.SHA == "" {
			m.n++
			it.SHA = fmt.Sprintf("mem%04d", m.n)
		}
		m.items[it.ID] = &it
	}
	return m
}

func (m *Memory) Get(id string) (Item, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	it, ok := m.items[id]
	if !ok {
		return Item{}, ErrNotFound
	}
	cp := *it
	cp.Log = append([]LogEntry(nil), it.Log...)
	return cp, nil
}

func (m *Memory) AppendComment(id, actor, text string) (string, string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	it, ok := m.items[id]
	if !ok {
		return "", "", ErrNotFound
	}
	eid := fmt.Sprintf("c%d", len(it.Log))
	it.Log = append([]LogEntry{{ID: eid, At: time.Now().UTC(), Actor: actor, What: "comment", BodyMD: text}}, it.Log...)
	m.n++
	it.SHA = fmt.Sprintf("mem%04d", m.n)
	return it.SHA, eid, nil
}

// ProofItem is a test fixture only; the server never loads it.
func ProofItem() Item {
	return Item{
		ID: "PROOF-1", Kind: "task", Project: "proof", Title: "Proof item: comment here when woken",
		State: "ready", Priority: "P3", Assignees: []string{"ella", "proof-coord"},
		BodyMD: "Used by spec §12 proofs 1 and 2. A woken coordinator should leave one comment.",
		Log:    []LogEntry{{ID: "c0", At: time.Date(2026, 12, 15, 0, 0, 0, 0, time.UTC), Actor: "ella", What: "created"}},
	}
}
