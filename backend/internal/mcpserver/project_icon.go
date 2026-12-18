package mcpserver

import (
	"context"
	"encoding/base64"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
)

// iconView is what project_list shows for an icon: the emoji, "image", or "".
func iconView(p backlog.Project) string {
	if p.IconKind() == "image" {
		return "image"
	}
	return p.IconEmoji()
}

type projectIconIn struct {
	Agent       string `json:"coordinator"`
	Project     string `json:"project" jsonschema:"project id, key or name"`
	Emoji       string `json:"emoji,omitempty" jsonschema:"one emoji, e.g. 🚀"`
	ImageBase64 string `json:"image_base64,omitempty" jsonschema:"PNG, JPEG, WebP, GIF or SVG file, base64, at most 32 KB decoded"`
	Clear       bool   `json:"clear,omitempty" jsonschema:"remove the icon (the web app shows the name's first letter)"`
	Wake        string `json:"wake_id,omitempty"`
}

// projectSetIcon lets a project's owner set its icon (owner 2026-12-16).
// Owners are the coordinators registered to the project; a shared project
// has none, so coordinators active on it may.
func (t *tools) projectSetIcon(ctx context.Context, req *mcp.CallToolRequest, in projectIconIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.Wake)
	if e != nil {
		return e, nil, nil
	}
	a, _ := t.d.Config.Agent(by.ID)
	ps, err := t.d.Backlog.Projects(ctx)
	if err != nil {
		return bErr(err), nil, nil
	}
	p, ok := backlog.ResolveProject(ps, in.Project)
	if !ok {
		return toolErr("not_found", "unknown project "+in.Project+" (see project_list)"), nil, nil
	}
	owner := a.Project == p.ID
	if !owner && p.Shared {
		var isJoined func(string, string) bool
		if t.d.Wake != nil {
			isJoined = t.d.Wake.IsJoined
		}
		owner = Receives(t.d.Config, isJoined, a, p.ID)
	}
	if !owner {
		msg := "only " + p.Name + "'s own coordinators can set its icon; you are " + a.Project + "'s"
		if p.Shared {
			msg = p.Name + " is shared: join it (chat_join) before setting its icon"
		}
		return toolErr("forbidden", msg), nil, nil
	}
	icon := backlog.IconIn{Emoji: strings.TrimSpace(in.Emoji), Clear: in.Clear}
	if s := strings.TrimSpace(in.ImageBase64); s != "" {
		if i := strings.Index(s, ";base64,"); strings.HasPrefix(s, "data:") && i > 0 {
			s = s[i+len(";base64,"):]
		}
		b, err := base64.StdEncoding.DecodeString(s)
		if err != nil {
			if b, err = base64.RawStdEncoding.DecodeString(s); err != nil {
				return toolErr("invalid", "image_base64 is not valid base64"), nil, nil
			}
		}
		icon.Image = b
	}
	np, err := t.d.Backlog.SetProjectIcon(ctx, p.ID, icon, by)
	if err != nil {
		return bErr(err), nil, nil
	}
	return nil, map[string]any{"project": np.ID, "icon": iconView(np),
		"note": "Shown in the web app's project switcher and chat list on next load."}, nil
}
