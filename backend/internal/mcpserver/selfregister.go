package mcpserver

import (
	"context"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// MaxNewProjectsPerDay caps the projects one runtime creates by registering.
const MaxNewProjectsPerDay = 5

var newProjects = struct {
	sync.Mutex
	at map[string][]time.Time
}{at: map[string][]time.Time{}}

// newCoordinator checks a coordinator seen for the first time (owner
// 2026-12-15 13:20: each conversation self-registers) without adding it. It
// becomes the coordinator of the named project on the caller's runtime.
func (t *tools) newCoordinator(req *mcp.CallToolRequest, in registerIn) (config.Agent, *mcp.CallToolResult) {
	id, ok := identity(req)
	if !ok {
		return config.Agent{}, toolErr("forbidden", "no identity")
	}
	if t.d.SaveCoordinator == nil {
		return config.Agent{}, toolErr("not_found", "unknown coordinator, and self-registration is off")
	}
	if !coordIDRe.MatchString(in.Agent) {
		return config.Agent{}, toolErr("invalid", "coordinator id: 2-40 characters, a-z, 0-9 and -")
	}
	if in.Project == "" {
		return config.Agent{}, toolErr("invalid", "project is required to register a new coordinator")
	}
	rt, ok := t.d.Config.Runtime(id.Runtime)
	if !ok {
		return config.Agent{}, toolErr("forbidden", "unknown runtime")
	}
	if len(t.d.Config.AgentsOn(rt.ID)) >= MaxCoordinatorsPerRuntime {
		return config.Agent{}, toolErr("limit", "this runtime already has the most coordinators allowed")
	}
	route := map[string]string{"claude": wake.RouteClaude, "codex-local": "codex-app-server", "antigravity": "antigravity-sidecar"}[rt.Kind]
	if route == "" {
		route = wake.RouteManual
	}
	a := config.Agent{ID: in.Agent, Project: in.Project, Runtime: rt.ID, Route: route, Address: in.Address.ID, Enabled: true,
		Budget: config.Budget{WakesPerHour: 12, WakesPerDay: 80, WritesPerHour: 120, WritesPerDay: 400}}
	if err := t.d.Config.CheckAgent(a); err != nil {
		return config.Agent{}, toolErr("invalid", err.Error())
	}
	return a, nil
}

// createProject makes a project for a name not known yet, at most
// MaxNewProjectsPerDay per runtime.
func (t *tools) createProject(ctx context.Context, runtime, name string) (string, *mcp.CallToolResult) {
	newProjects.Lock()
	defer newProjects.Unlock()
	cut := time.Now().Add(-24 * time.Hour)
	var recent []time.Time
	for _, at := range newProjects.at[runtime] {
		if at.After(cut) {
			recent = append(recent, at)
		}
	}
	if len(recent) >= MaxNewProjectsPerDay {
		return "", toolErr("limit", fmt.Sprintf("this runtime already created %d projects today; ask the owner to add %q", MaxNewProjectsPerDay, name))
	}
	pid, err := t.d.CreateProject(ctx, name)
	if err != nil {
		return "", toolErr("invalid", err.Error())
	}
	newProjects.at[runtime] = append(recent, time.Now())
	return pid, nil
}

// saveCoordinator adds a checked coordinator and saves it to the data repo so
// it survives restarts.
func (t *tools) saveCoordinator(ctx context.Context, a config.Agent) *mcp.CallToolResult {
	if err := t.d.Config.AddAgent(a); err != nil {
		return toolErr("invalid", err.Error())
	}
	if err := t.d.SaveCoordinator(ctx, a); err != nil {
		// Kept for this run; logged so the owner can see it wasn't saved.
		slog.Error("self-registration: save to data repo", "coordinator", a.ID, "err", err)
	}
	slog.Info("coordinator self-registered", "coordinator", a.ID, "project", a.Project, "runtime", a.Runtime)
	return nil
}

// coordinatorAt finds the caller's runtime's coordinator that lives in the
// thread or conversation addr (its configured or registered address).
func (t *tools) coordinatorAt(req *mcp.CallToolRequest, addr string) string {
	id, ok := identity(req)
	if !ok || addr == "" {
		return ""
	}
	sessions := map[string]string{}
	if t.d.Store != nil {
		t.d.Store.View(func(s *store.State) {
			for aid, st := range s.Agents {
				if st != nil {
					sessions[aid] = st.Session
				}
			}
		})
	}
	for _, a := range t.d.Config.AgentsOn(id.Runtime) {
		if a.Address == addr || sessions[a.ID] == addr {
			return a.ID
		}
	}
	return ""
}

type subscribeIn struct {
	Agent       string `json:"coordinator" jsonschema:"your coordinator id"`
	Project     string `json:"project" jsonschema:"project id or name to follow"`
	Unsubscribe bool   `json:"unsubscribe,omitempty" jsonschema:"true stops following it"`
}

func (t *tools) subscribe(ctx context.Context, req *mcp.CallToolRequest, in subscribeIn) (*mcp.CallToolResult, any, error) {
	a, e := t.checkAgent(req, in.Agent)
	if e != nil {
		return e, nil, nil
	}
	p := in.Project
	if t.d.ResolveProject != nil {
		id, ok := t.d.ResolveProject(ctx, p)
		if !ok {
			return toolErr("not_found", "unknown project "+p+" (see project_list)"), nil, nil
		}
		p = id
	}
	if p == a.Project {
		return toolErr("invalid", "that is your own project"), nil, nil
	}
	n, err := config.Subscribe(ctx, t.d.Config, a.ID, p, !in.Unsubscribe, t.d.SaveSubscriptions)
	if err != nil {
		return toolErr("invalid", err.Error()), nil, nil
	}
	return nil, map[string]any{"coordinator": n.ID, "subscriptions": nonNil(n.Subscriptions),
		"follows": p, "on": t.d.Config.Follows(n, p)}, nil
}

// autoRegister makes a coordinator on its first call to any tool, without a
// register call first (owner 16:13: "where is our autocreate?"). The project
// comes from the id: "compost-codex" belongs to project compost, trying the
// longest known prefix first ("ditto-cad-codex" can be ditto-cad). An id whose
// prefix names no project is refused with how to register.
func (t *tools) autoRegister(req *mcp.CallToolRequest, agent string) *mcp.CallToolResult {
	hint := toolErr("not_found", "unknown coordinator "+agent+": call register with your project name first")
	if t.d.SaveCoordinator == nil || t.d.ResolveProject == nil || !coordIDRe.MatchString(agent) {
		return hint
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	parts := strings.Split(agent, "-")
	for n := len(parts) - 1; n >= 1; n-- {
		p, ok := t.d.ResolveProject(ctx, strings.Join(parts[:n], "-"))
		if !ok {
			continue
		}
		a, e := t.newCoordinator(req, registerIn{Agent: agent, Project: p})
		if e != nil {
			return e
		}
		return t.saveCoordinator(ctx, a)
	}
	return hint
}
