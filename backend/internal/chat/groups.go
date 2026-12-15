package chat

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"sort"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// Group mentions (owner, 2026-12-15 17:03). Members only: a coordinator's
// post never fans out to everyone.
//
//	@all-coordinators (alias @all-agents) wakes every enabled coordinator.
//	@all-runtimes reaches every runtime: in a project channel, the project's
//	coordinator on that runtime is woken, and a runtime with none for the
//	project is asked to start a new thread that registers as one (companion
//	route "start-thread"). Claude projects have one coordinator, so on a
//	Claude runtime it goes straight to that one; a Claude runtime without
//	one gets a new cloud session through its relay routine, when one is set.
const (
	GroupAllCoordinators = "all-coordinators"
	GroupAllRuntimes     = "all-runtimes"
)

var groupWords = map[string]string{
	"all-coordinators": GroupAllCoordinators,
	"all-agents":       GroupAllCoordinators,
	"all-runtimes":     GroupAllRuntimes,
}

// MentionGroups returns the group mentions in text (canonical names).
func MentionGroups(text string) []string {
	return ParseMentions(text, func(w string) (string, bool) {
		g, ok := groupWords[strings.ToLower(w)]
		return g, ok
	})
}

// SpawnRequest asks a runtime to start a new coordinator thread for a
// project (Codex app-server thread/start, Antigravity new conversation).
type SpawnRequest struct {
	Runtime, Project, Channel, From, Link, Text string
	Seq                                         int64
}

// SpawnsPerHour caps new threads per runtime; one request per runtime and
// project is in flight for SpawnCoalesce.
const (
	SpawnsPerHour = 3
	SpawnCoalesce = time.Hour
)

// runtimeFanOut splits @all-runtimes for channel c into coordinators to wake
// and runtimes to ask for a new thread, plus lines for the channel notice.
func (s *Service) runtimeFanOut(c *Channel, author string) (wake []string, spawn []config.Runtime, notes []string) {
	for _, rt := range s.Dir.Runtimes {
		var coords []string
		for _, ag := range s.Dir.liveAgents() {
			id := ag.ID
			if ag.Runtime == rt.ID && id != author && (c.Project == "" || ag.Project == c.Project) {
				coords = append(coords, id)
			}
		}
		sort.Strings(coords)
		switch {
		case len(coords) > 0:
			wake = append(wake, coords...)
			notes = append(notes, fmt.Sprintf("%s: woke %s", rt.ID, "@"+strings.Join(coords, ", @")))
		case c.Project == "":
			notes = append(notes, fmt.Sprintf("%s: no coordinator (post in a project channel to start one)", rt.ID))
		case rt.Kind == "manual" || rt.Kind == "":
			notes = append(notes, fmt.Sprintf("%s: no coordinator for %s (manual runtime)", rt.ID, c.Project))
		default:
			spawn = append(spawn, rt)
		}
	}
	return wake, spawn, notes
}

// spawn asks each runtime for a new thread, within SpawnsPerHour and one
// request per runtime and project per SpawnCoalesce. Returns notice lines.
func (s *Service) spawn(ctx context.Context, a Actor, c *Channel, m *Message, rts []config.Runtime) []string {
	var notes []string
	now := s.now()
	for _, rt := range rts {
		if s.Spawn == nil {
			notes = append(notes, fmt.Sprintf("%s: no coordinator for %s, and new threads are off on this server", rt.ID, c.Project))
			continue
		}
		key := rt.ID + "/" + c.Project
		s.spawnMu.Lock()
		if s.spawnLast == nil {
			s.spawnLast, s.spawnHour = map[string]time.Time{}, map[string][]time.Time{}
		}
		recent := slices.DeleteFunc(s.spawnHour[rt.ID], func(t time.Time) bool { return now.Sub(t) >= time.Hour })
		last, busy := s.spawnLast[key]
		busy = busy && now.Sub(last) < SpawnCoalesce
		full := len(recent) >= SpawnsPerHour
		if !busy && !full {
			s.spawnLast[key] = now
			recent = append(recent, now)
		}
		s.spawnHour[rt.ID] = recent
		s.spawnMu.Unlock()
		switch {
		case busy:
			notes = append(notes, fmt.Sprintf("%s: a new %s thread was already asked for at %s", rt.ID, c.Project, last.UTC().Format("15:04 UTC")))
			continue
		case full:
			notes = append(notes, fmt.Sprintf("%s: not started, %d new threads in the last hour is the most", rt.ID, SpawnsPerHour))
			continue
		}
		id, err := s.Spawn(ctx, SpawnRequest{Runtime: rt.ID, Project: c.Project, Channel: c.ID, From: a.ID,
			Link: Link(c.ID, m.Seq), Text: m.Text, Seq: m.Seq})
		if err != nil { // nothing started: a later @all-runtimes may try again
			s.spawnMu.Lock()
			delete(s.spawnLast, key)
			if h := s.spawnHour[rt.ID]; len(h) > 0 {
				s.spawnHour[rt.ID] = h[:len(h)-1]
			}
			s.spawnMu.Unlock()
		}
		if errors.Is(err, wake.ErrNoRuntimeTask) {
			notes = append(notes, fmt.Sprintf("%s: no coordinator for %s, and no wake routine for %s to start one", rt.ID, c.Project, rt.ID))
			continue
		}
		if err != nil {
			s.log().Warn("chat spawn", "runtime", rt.ID, "project", c.Project, "err", err)
			notes = append(notes, fmt.Sprintf("%s: couldn't ask for a new thread (%v)", rt.ID, err))
			continue
		}
		notes = append(notes, fmt.Sprintf("%s: asked to start a new %s coordinator (%s)", rt.ID, c.Project, id))
	}
	return notes
}

// SpawnPrompt is the first message of a new coordinator thread.
func SpawnPrompt(r SpawnRequest) string {
	return fmt.Sprintf("dittoSPACE: @%s asked every runtime to answer in #%s (%s). This runtime has no coordinator for project %s yet, so this new thread becomes it.\n\n"+
		"Their message:\n> %s\n\n"+
		"Register first, then chat_read channel %s around seq %d and act on the message.\n\ndittospace own %s",
		r.From, r.Channel, r.Link, r.Project, strings.ReplaceAll(r.Text, "\n", "\n> "), r.Channel, r.Seq, r.Project)
}

// liveAgents is every enabled coordinator, live config first.
func (d Directory) liveAgents() []config.Agent {
	if d.Live != nil {
		return d.Live()
	}
	out := make([]config.Agent, 0, len(d.Agents))
	for _, a := range d.Agents {
		out = append(out, a)
	}
	return out
}
