package main

import (
	"io"
	"log/slog"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
)

func TestPruneUnknownCoordinators(t *testing.T) {
	cfg := &config.Config{Members: []config.Member{{ID: "ella"}}, Agents: []config.Agent{{ID: "real"}}}
	st, _ := store.New("")
	_ = st.Update(func(s *store.State) error {
		s.Agent("real").Status = "idle"
		s.Agent("old-test").Status = "idle"
		s.WakeTasks["old-test"] = &store.WakeTask{}
		s.Deliveries["w1"] = &store.Delivery{WakeID: "w1", Agent: "old-test"}
		s.Deliveries["w2"] = &store.Delivery{WakeID: "w2", Agent: "real"}
		s.Events["e1"] = &store.Event{ID: "e1", Actor: "old-test", Origin: "coordinator", Targets: []string{"real"}}
		s.Events["e2"] = &store.Event{ID: "e2", Actor: "ella", Origin: "human", Targets: []string{"old-test", "real"}}
		s.Seen["coordinator:old-test"] = s.Seen["coordinator:real"]
		return nil
	})
	pruneUnknownCoordinators(st, cfg, slog.New(slog.NewTextHandler(io.Discard, nil)))
	st.View(func(s *store.State) {
		if s.Agents["old-test"] != nil || s.Agents["real"] == nil || s.WakeTasks["old-test"] != nil ||
			s.Deliveries["w1"] != nil || s.Deliveries["w2"] == nil || s.Events["e1"] != nil ||
			s.Events["e2"] == nil || len(s.Events["e2"].Targets) != 1 {
			t.Fatalf("prune: %+v %+v %+v", s.Agents, s.Deliveries, s.Events)
		}
	})
	// No coordinators in config: nothing is touched.
	pruneUnknownCoordinators(st, &config.Config{}, slog.New(slog.NewTextHandler(io.Discard, nil)))
	st.View(func(s *store.State) {
		if s.Agents["real"] == nil {
			t.Fatal("empty config must not prune")
		}
	})
}
