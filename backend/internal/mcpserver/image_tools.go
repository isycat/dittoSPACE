package mcpserver

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/isycat/dittoSPACE/backend/internal/images"
)

func registerImages(s *mcp.Server, t *tools) {
	mcp.AddTool(s, &mcp.Tool{Name: "image_upload", Description: "Upload a PNG, JPEG, WebP or GIF image (base64, fits in the 2 MB MCP body limit). Returns {id, url, markdown} to embed in items, comments, or wiki pages. For larger images up to 10 MB, call image_upload_url."}, t.imageUpload)
	mcp.AddTool(s, &mcp.Tool{Name: "image_upload_url", Description: "Returns the authenticated HTTP upload endpoint (POST /api/images, up to 10 MB) for images too large for base64 over MCP."}, t.imageUploadURL)
	mcp.AddTool(s, &mcp.Tool{Name: "image_get", Description: "Fetch a private dittoSPACE image by its id or /img/<id> path and return it as image content."}, t.imageGet)
}

type imageUploadIn struct {
	Agent      string `json:"coordinator"`
	WakeID     string `json:"wake_id,omitempty"`
	DataBase64 string `json:"data_base64" jsonschema:"base64-encoded PNG, JPEG, WebP or GIF image"`
}

func (t *tools) imageUpload(ctx context.Context, req *mcp.CallToolRequest, in imageUploadIn) (*mcp.CallToolResult, any, error) {
	by, e := t.actor(req, in.Agent, in.WakeID)
	if e != nil {
		return e, nil, nil
	}
	b64 := strings.TrimSpace(in.DataBase64)
	if i := strings.Index(b64, ","); strings.HasPrefix(b64, "data:") && i > 0 {
		b64 = b64[i+1:]
	}
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		return toolErr("invalid", "data_base64 is not valid base64"), nil, nil
	}
	meta, err := t.d.Images.Put(ctx, by.ID, raw)
	if err != nil {
		return imgErr(err), nil, nil
	}
	return nil, map[string]any{
		"id":           meta.ID,
		"url":          meta.URL,
		"markdown":     "![image](" + meta.URL + ")",
		"content_type": meta.ContentType,
		"width":        meta.Width,
		"height":       meta.Height,
		"bytes":        meta.Bytes,
	}, nil
}

func (t *tools) imageUploadURL(ctx context.Context, req *mcp.CallToolRequest, in agentIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	u := "/api/images"
	if t.d.PublicURL != "" {
		u = strings.TrimRight(t.d.PublicURL, "/") + "/api/images"
	}
	return nil, map[string]any{
		"upload_url": u,
		"method":     "POST",
		"max_bytes":  images.MaxBytes,
		"auth":       "Send your MCP bearer token in Authorization: Bearer <token>, with multipart/form-data (field 'file') or raw image/* body.",
	}, nil
}

type imageGetIn struct {
	Agent string `json:"coordinator"`
	ID    string `json:"id" jsonschema:"image id (e.g. 2026-<hex>.png) or /img/<id>"`
}

func (t *tools) imageGet(ctx context.Context, req *mcp.CallToolRequest, in imageGetIn) (*mcp.CallToolResult, any, error) {
	if _, e := t.checkAgent(req, in.Agent); e != nil {
		return e, nil, nil
	}
	ct, data, err := t.d.Images.Get(ctx, in.ID)
	if err != nil {
		return imgErr(err), nil, nil
	}
	return &mcp.CallToolResult{
		Content: []mcp.Content{
			&mcp.TextContent{Text: fmt.Sprintf("image %s (%s, %d bytes)", strings.TrimPrefix(in.ID, "/img/"), ct, len(data))},
			&mcp.ImageContent{Data: data, MIMEType: ct},
		},
	}, nil, nil
}

func imgErr(err error) *mcp.CallToolResult {
	switch {
	case errors.Is(err, images.ErrInvalid):
		return toolErr("invalid", err.Error())
	case errors.Is(err, images.ErrTooLarge):
		return toolErr("too_large", err.Error())
	case errors.Is(err, images.ErrRate):
		return toolErr("rate_limited", err.Error())
	case errors.Is(err, images.ErrNotFound):
		return toolErr("not_found", err.Error())
	default:
		return toolErr("unavailable", err.Error())
	}
}
