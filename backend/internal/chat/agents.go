package chat

import "github.com/isycat/dittoSPACE/backend/internal/store"

// StoreAgents reads and sets pause state in the wake store (the stub's
// stand-in for agents/{id}.status, spec §2.5).
type StoreAgents struct{ Store *store.Store }

func (s StoreAgents) Paused(id string) bool {
	p := false
	s.Store.View(func(st *store.State) {
		if a := st.Agents[id]; a != nil && a.Status == "paused" {
			p = true
		}
	})
	return p
}

func (s StoreAgents) Pause(id, reason string) {
	_ = s.Store.Update(func(st *store.State) error {
		a := st.Agent(id)
		a.Status, a.PauseReason = "paused", reason
		return nil
	})
}
