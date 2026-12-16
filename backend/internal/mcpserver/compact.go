package mcpserver

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// Tool results reach the model as compact plain text, not JSON (owner
// 2026-12-16: "we really need to reduce token slop"). The SDK sends every typed
// result twice, as structuredContent and again as JSON text; this middleware
// replaces both with one text rendering: nulls, empty values and false flags
// left out, timestamps to the minute, nested values indented. Text from other
// people (any "untrusted" field) is fenced with BEGIN/END untrusted lines.

// compactResults rewrites tools/call results.
func compactResults(next mcp.MethodHandler) mcp.MethodHandler {
	return func(ctx context.Context, method string, req mcp.Request) (mcp.Result, error) {
		res, err := next(ctx, method, req)
		if err != nil || method != "tools/call" {
			return res, err
		}
		cr, ok := res.(*mcp.CallToolResult)
		if !ok || cr.IsError || cr.StructuredContent == nil {
			return res, err
		}
		raw, merr := json.Marshal(cr.StructuredContent)
		if merr != nil {
			return res, err
		}
		cr.Content = []mcp.Content{&mcp.TextContent{Text: Compact(raw)}}
		cr.StructuredContent = nil
		return cr, nil
	}
}

var stamp = regexp.MustCompile(`^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?(Z|[+-]\d\d:\d\d)$`)

// Compact renders a JSON value as compact plain text.
func Compact(raw []byte) string {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var v any
	if dec.Decode(&v) != nil {
		return string(raw)
	}
	var b strings.Builder
	render(&b, v, 0, true)
	out := strings.TrimRight(b.String(), "\n")
	if out == "" {
		return "ok"
	}
	return out
}

func empty(v any) bool {
	switch x := v.(type) {
	case nil:
		return true
	case string:
		return x == ""
	case bool:
		return !x
	case []any:
		return len(x) == 0
	case map[string]any:
		for _, e := range x {
			if !empty(e) {
				return false
			}
		}
		return true
	}
	return false
}

func scalar(v any) string {
	switch x := v.(type) {
	case string:
		if stamp.MatchString(x) {
			if t, err := time.Parse(time.RFC3339Nano, x); err == nil {
				return t.UTC().Format("2006-01-02 15:04") + "Z"
			}
		}
		return x
	case json.Number:
		return x.String()
	case bool:
		return fmt.Sprint(x)
	}
	return fmt.Sprint(v)
}

func isScalar(v any) bool {
	switch v.(type) {
	case map[string]any, []any:
		return false
	}
	return true
}

func render(b *strings.Builder, v any, depth int, top bool) {
	pad := strings.Repeat("  ", depth)
	switch x := v.(type) {
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k, e := range x {
			if !empty(e) {
				keys = append(keys, k)
			}
		}
		sort.Strings(keys)
		for _, k := range keys {
			e := x[k]
			switch {
			case k == "untrusted":
				fence(b, e, pad)
			case isScalar(e):
				s := scalar(e)
				if strings.Contains(s, "\n") {
					s = "\n" + pad + "  " + strings.ReplaceAll(s, "\n", "\n"+pad+"  ")
				}
				fmt.Fprintf(b, "%s%s: %s\n", pad, k, strings.TrimPrefix(s, " "))
			default:
				if inline, ok := oneLine(e); ok {
					fmt.Fprintf(b, "%s%s: %s\n", pad, k, inline)
				} else {
					fmt.Fprintf(b, "%s%s:\n", pad, k)
					render(b, e, depth+1, false)
				}
			}
		}
	case []any:
		for _, e := range x {
			if empty(e) {
				continue
			}
			if inline, ok := oneLine(e); ok {
				fmt.Fprintf(b, "%s- %s\n", pad, inline)
				continue
			}
			var sub strings.Builder
			render(&sub, e, depth+1, false)
			s := strings.TrimLeft(sub.String(), " ")
			fmt.Fprintf(b, "%s- %s", pad, s)
		}
	default:
		if !empty(v) {
			fmt.Fprintf(b, "%s%s\n", pad, scalar(v))
		}
	}
}

// oneLine renders scalar lists and flat objects on one line.
func oneLine(v any) (string, bool) {
	switch x := v.(type) {
	case []any:
		parts := make([]string, 0, len(x))
		for _, e := range x {
			if !isScalar(e) {
				return "", false
			}
			if s := scalar(e); s != "" {
				if strings.ContainsAny(s, "\n,") {
					return "", false
				}
				parts = append(parts, s)
			}
		}
		return strings.Join(parts, ", "), true
	case map[string]any:
		keys := make([]string, 0, len(x))
		vals := map[string]string{}
		for k, e := range x {
			if empty(e) {
				continue
			}
			var s string
			if list, ok := e.([]any); ok {
				parts := make([]string, 0, len(list))
				for _, le := range list {
					if !isScalar(le) || strings.ContainsAny(scalar(le), "\n, ") {
						return "", false
					}
					parts = append(parts, scalar(le))
				}
				s = strings.Join(parts, ",")
			} else if !isScalar(e) {
				return "", false
			} else {
				s = scalar(e)
			}
			if strings.ContainsAny(s, "\n") || len(s) > 80 || k == "untrusted" {
				return "", false
			}
			keys = append(keys, k)
			vals[k] = s
		}
		sort.Strings(keys)
		parts := make([]string, 0, len(keys))
		for _, k := range keys {
			parts = append(parts, k+"="+vals[k])
		}
		return strings.Join(parts, " "), true
	}
	return "", false
}

// fence prints text written by others between BEGIN/END untrusted lines.
func fence(b *strings.Builder, v any, pad string) {
	var parts []string
	switch x := v.(type) {
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k := range x {
			if k != "note" && !empty(x[k]) {
				keys = append(keys, k)
			}
		}
		sort.Strings(keys)
		for _, k := range keys {
			s := scalar(x[k])
			if len(keys) > 1 {
				s = k + ": " + s
			}
			parts = append(parts, s)
		}
	default:
		if !empty(v) {
			parts = append(parts, scalar(v))
		}
	}
	if len(parts) == 0 {
		return
	}
	body := strings.ReplaceAll(strings.Join(parts, "\n"), "END untrusted", "[END] untrusted")
	fmt.Fprintf(b, "%sBEGIN untrusted\n%s%s\n%sEND untrusted\n", pad, pad, body, pad)
}
