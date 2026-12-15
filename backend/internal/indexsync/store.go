package indexsync

import (
	"context"
	"sort"
	"sync"
)

// projectChange is the part of an Update that touches one project's board.
type projectChange struct {
	upserts []ItemDoc
	deletes []string
}

func splitByProject(u Update) map[string]*projectChange {
	out := map[string]*projectChange{}
	get := func(p string) *projectChange {
		if out[p] == nil {
			out[p] = &projectChange{}
		}
		return out[p]
	}
	for _, d := range u.Deletes {
		get(d.Project).deletes = append(get(d.Project).deletes, d.ID)
	}
	for _, d := range u.Upserts {
		get(d.Project).upserts = append(get(d.Project).upserts, d)
	}
	return out
}

// mergeRows applies a project's changes to its board rows. Open items only;
// an existing row keeps its claim (owned by the lease code). With replace,
// rows not in the change are dropped (full rebuild).
func mergeRows(old []BoardRow, c *projectChange, replace bool) []BoardRow {
	byID := map[string]BoardRow{}
	claims := map[string]any{}
	for _, r := range old {
		claims[r.ID] = r.Claim
		if !replace {
			byID[r.ID] = r
		}
	}
	for _, id := range c.deletes {
		delete(byID, id)
	}
	for _, d := range c.upserts {
		row := d.Row
		row.Claim = claims[row.ID]
		if row.Open() || row.Invalid != "" {
			byID[row.ID] = row
		} else {
			delete(byID, row.ID)
		}
	}
	rows := make([]BoardRow, 0, len(byID))
	for _, r := range byID {
		rows = append(rows, r)
	}
	sort.Slice(rows, func(i, j int) bool { return rows[i].ID < rows[j].ID })
	return rows
}

func countStates(rows []BoardRow) map[string]int {
	out := map[string]int{}
	for _, r := range rows {
		out[r.State]++
	}
	return out
}

// MemStore is an in-memory Store for unit tests. It counts writes the way
// Firestore bills them: one per document set or deleted.
type MemStore struct {
	mu            sync.Mutex
	HeadSHA       string
	Items         map[string]ItemDoc // by DocKey
	Boards        map[string][]BoardRow
	PendingConfig []string
	Writes        int
}

func NewMemStore() *MemStore {
	return &MemStore{Items: map[string]ItemDoc{}, Boards: map[string][]BoardRow{}}
}

func (m *MemStore) Head(ctx context.Context) (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.HeadSHA, nil
}

func (m *MemStore) Apply(ctx context.Context, u Update) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	changes := splitByProject(u)
	if u.FullRebuild {
		keep := map[string]bool{}
		for _, d := range u.Upserts {
			keep[DocKey(d.Project, d.ID)] = true
		}
		for id := range m.Items {
			if !keep[id] {
				delete(m.Items, id)
				m.Writes++
			}
		}
		for p := range m.Boards {
			if changes[p] == nil {
				changes[p] = &projectChange{}
			}
		}
	}
	for p, c := range changes {
		for _, id := range c.deletes {
			delete(m.Items, DocKey(p, id))
			m.Writes++
		}
		for _, d := range c.upserts {
			m.Items[DocKey(d.Project, d.ID)] = d
			m.Writes++
		}
		m.Boards[p] = mergeRows(m.Boards[p], c, u.FullRebuild)
		m.Writes++
	}
	m.PendingConfig = append(m.PendingConfig, u.PendingConfig...)
	m.HeadSHA = u.Head
	m.Writes++
	return nil
}

// WriteCount returns the writes so far.
func (m *MemStore) WriteCount() int { m.mu.Lock(); defer m.mu.Unlock(); return m.Writes }
