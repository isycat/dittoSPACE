package wake

import (
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/store"
)

// Channel membership is the "actively working" flag (owner, 2026-12-15): a
// coordinator gets a project's broadcast wakes (channel posts, new items)
// when it is the project's own coordinator or has joined the project's
// channel. Leaving stops them. Anyone can still read and post in any channel,
// and @mentions, DMs and assignments wake anyone.

// SetJoined records a coordinator joining (on) or leaving a project's channel.
func (d *Dispatcher) SetJoined(coordinator, project string, on bool) error {
	return d.Store.Update(func(st *store.State) error {
		k := store.JoinKey(coordinator, project)
		if on {
			st.Joined[k] = true
		} else {
			delete(st.Joined, k)
		}
		return nil
	})
}

// IsJoined reports whether the coordinator joined project's channel.
func (d *Dispatcher) IsJoined(coordinator, project string) bool {
	on := false
	d.Store.View(func(st *store.State) { on = st.Joined[store.JoinKey(coordinator, project)] })
	return on
}

// JoinedProjects lists the projects whose channels a coordinator joined.
func (d *Dispatcher) JoinedProjects(coordinator string) []string {
	var out []string
	d.Store.View(func(st *store.State) {
		for k := range st.Joined {
			if p, ok := strings.CutPrefix(k, coordinator+"|"); ok {
				out = append(out, p)
			}
		}
	})
	return out
}
