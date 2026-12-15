package mcpserver

import (
	"context"
	"errors"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
)

func registerClaims(s *mcp.Server, t *tools) {
	mcp.AddTool(s, &mcp.Tool{Name: "claim_acquire", Description: "Claim an item before you work on it (a lease, ≤120 min, default 60). Another coordinator holding it gives claim_conflict {held_by, until}: then don't work on it; comment instead. Moving an item to in_progress also claims it."}, t.claimAcquire)
	mcp.AddTool(s, &mcp.Tool{Name: "claim_renew", Description: "Extend your claim while you keep working (≤120 min from now)."}, t.claimAcquire)
	mcp.AddTool(s, &mcp.Tool{Name: "claim_release", Description: "Give up your claim on an item. Moving it out of in_progress releases it too."}, t.claimRelease)
}

type claimIn struct {
	Agent   string `json:"coordinator"`
	WakeID  string `json:"wake_id,omitempty"`
	ID      string `json:"id" jsonschema:"item id, or project/id when ambiguous"`
	Minutes int    `json:"minutes,omitempty" jsonschema:"lease length, ≤120 (default 60)"`
}

func (t *tools) claimAcquire(ctx context.Context, req *mcp.CallToolRequest, in claimIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, c, err := t.d.Backlog.Acquire(ctx, by, in.ID, in.Minutes)
	var ce *backlog.ClaimConflictError
	if errors.As(err, &ce) {
		r := toolErr(backlog.CodeClaimConflict, err.Error())
		r.StructuredContent = map[string]any{"code": backlog.CodeClaimConflict, "message": err.Error(), "held_by": ce.Claim.By, "until": ce.Claim.Until}
		return r, nil, nil
	}
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"id": it.ID, "project": it.Project, "held_by": c.By, "until": c.Until}, nil
}

func (t *tools) claimRelease(ctx context.Context, req *mcp.CallToolRequest, in claimIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	it, err := t.d.Backlog.Release(ctx, by, in.ID)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"id": it.ID, "project": it.Project, "released": true}, nil
}
