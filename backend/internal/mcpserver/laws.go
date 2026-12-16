package mcpserver

import (
	"context"
	"net/http"
	"sync"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/lawbook"
)

// serverFor returns the per-request server getter. The server's instructions
// carry the lawbook, so the server is rebuilt when the laws change (cheap,
// and only on a change).
func serverFor(d *Deps) func(*http.Request) *mcp.Server {
	var mu sync.Mutex
	var cur *mcp.Server
	curLaws := ""
	return func(r *http.Request) *mcp.Server {
		laws := d.lawText(r.Context())
		mu.Lock()
		defer mu.Unlock()
		if cur == nil || laws != curLaws {
			cur, curLaws = newServer(d, laws), laws
		}
		return cur
	}
}

func (d *Deps) lawText(ctx context.Context) string {
	if d.Laws == nil {
		return ""
	}
	return d.Laws(ctx)
}

func withLaws(base, laws string) string {
	if l := lawbook.ForAgents(laws); l != "" {
		return l + "\n\n" + base
	}
	return base
}

// lawTools are the results the lawbook rides on: every session calls one of
// them before it acts (register on own, inbox_read on every wake).
var lawTools = map[string]bool{"register": true, "whoami": true, "inbox_read": true}

// lawResults puts the lawbook first in the results of lawTools, so a
// coordinator sees it even where a client drops the server instructions.
func lawResults(d *Deps) mcp.Middleware {
	return func(next mcp.MethodHandler) mcp.MethodHandler {
		return func(ctx context.Context, method string, req mcp.Request) (mcp.Result, error) {
			res, err := next(ctx, method, req)
			if err != nil || method != "tools/call" {
				return res, err
			}
			cr, ok := res.(*mcp.CallToolResult)
			ctr, ok2 := req.(*mcp.CallToolRequest)
			if !ok || !ok2 || cr.IsError || ctr.Params == nil || !lawTools[ctr.Params.Name] {
				return res, err
			}
			if l := lawbook.ForAgents(d.lawText(ctx)); l != "" {
				cr.Content = append([]mcp.Content{&mcp.TextContent{Text: l}}, cr.Content...)
			}
			return cr, nil
		}
	}
}

func (t *tools) lawbookRead(ctx context.Context, req *mcp.CallToolRequest, _ struct{}) (*mcp.CallToolResult, any, error) {
	if _, ok := identity(req); !ok {
		return toolErr("forbidden", "no identity"), nil, nil
	}
	if l := lawbook.ForAgents(t.d.lawText(ctx)); l != "" {
		return text(l), nil, nil
	}
	return text("The lawbook is empty: your owner has not written any laws yet."), nil, nil
}
