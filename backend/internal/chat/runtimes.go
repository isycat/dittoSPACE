package chat

import (
	"context"
	"sort"
	"strings"

	"cloud.google.com/go/firestore"
)

// Runtime channels (owner 2026-12-16 21:43): #claude, #codex and
// #antigravity, one per kind of app. Every coordinator on that kind of
// runtime is a member, always: membership comes from live config at the time
// of each post, so a coordinator that registers later is in at once, and it
// cannot leave. A notify=true post there wakes all of them (except the
// author), like a project channel wakes the project's followers; a quiet post
// wakes nobody but @mentions. Use: guidance for every Claude coordinator at
// once ("use Haiku for lookups").
const (
	RuntimeClaude      = "claude"
	RuntimeCodex       = "codex"
	RuntimeAntigravity = "antigravity"
)

// RuntimeChannels lists the runtime channels with their topics.
var RuntimeChannels = []struct{ Name, Topic string }{
	{RuntimeClaude, "Every Claude coordinator, always. Guidance for all Claude coordinators goes here."},
	{RuntimeCodex, "Every Codex coordinator, always. Guidance for all Codex coordinators goes here."},
	{RuntimeAntigravity, "Every Antigravity coordinator, always. Guidance for all Antigravity coordinators goes here."},
}

// RuntimeFamily maps a runtime kind or id (claude, claude-2, codex-local,
// antigravity) to its runtime channel, or "" (manual, unknown).
func RuntimeFamily(s string) string {
	s = strings.ToLower(s)
	for _, f := range []string{RuntimeClaude, RuntimeCodex, RuntimeAntigravity} {
		if s == f || strings.HasPrefix(s, f+"-") || strings.HasPrefix(s, f+"_") {
			return f
		}
	}
	return ""
}

// runtimeFamilyOf is the runtime channel of runtime id rt: from its kind in
// config, else from the id itself.
func (d Directory) runtimeFamilyOf(rt string) string {
	for _, r := range d.Runtimes {
		if r.ID == rt {
			if f := RuntimeFamily(r.Kind); f != "" {
				return f
			}
			break
		}
	}
	return RuntimeFamily(rt)
}

// RuntimeChannelOf is the runtime channel coordinator id belongs to ("" if
// none), from live config so self-registered coordinators count.
func (d Directory) RuntimeChannelOf(agent string) string {
	for _, a := range d.liveAgents() {
		if a.ID == agent {
			return d.runtimeFamilyOf(a.Runtime)
		}
	}
	if a, ok := d.Agents[agent]; ok {
		return d.runtimeFamilyOf(a.Runtime)
	}
	return ""
}

// RuntimeMembers lists the enabled coordinators in runtime channel family,
// sorted.
func (d Directory) RuntimeMembers(family string) []string {
	if family == "" {
		return nil
	}
	var out []string
	for _, a := range d.liveAgents() {
		if d.runtimeFamilyOf(a.Runtime) == family {
			out = append(out, a.ID)
		}
	}
	sort.Strings(out)
	return out
}

// EnsureRuntimeChannels creates #claude, #codex and #antigravity (runtime
// set) if missing, and marks a same-named channel made earlier as the runtime
// channel. A project channel of that name is left alone.
func (s *Service) EnsureRuntimeChannels(ctx context.Context) error {
	for _, rc := range RuntimeChannels {
		if err := s.EnsureChannel(ctx, rc.Name, "", rc.Topic); err != nil {
			return err
		}
		snap, err := s.chanRef(rc.Name).Get(ctx)
		if err != nil {
			return err
		}
		if r, _ := snap.DataAt("runtime"); r == rc.Name {
			continue
		}
		if p, _ := snap.DataAt("project"); p != nil && p != "" {
			s.log().Warn("chat: runtime channel name taken by a project channel", "channel", rc.Name, "project", p)
			continue
		}
		if k, _ := snap.DataAt("kind"); k != ChanChannel {
			continue
		}
		if _, err := s.chanRef(rc.Name).Update(ctx, []firestore.Update{{Path: "runtime", Value: rc.Name}}); err != nil {
			return err
		}
		s.forget(rc.Name)
	}
	return nil
}
