package antigravity

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// StartSignIn asks the running Antigravity to start the OAuth sign-in for
// one of its MCP servers and returns the page to open in the browser. In
// redirect mode Antigravity catches the browser's callback itself, so the
// user only approves.
//
// [V] the RPC and its fields are read from Antigravity's language server
// (2026-12-15): exa.language_server_pb.LanguageServerService/
// StartMcpOAuthSignIn {server_name, mode} -> {auth_url, mode}, over Connect
// HTTP+JSON with the x-antigravity-csrf-token header from the hub file.
func StartSignIn(ctx context.Context, hub Hub, server string) (string, error) {
	b, err := call(ctx, hub, "StartMcpOAuthSignIn", map[string]string{"serverName": server, "mode": "PLUGIN_AUTH_SIGN_IN_MODE_REDIRECT"})
	if err != nil {
		return "", err
	}
	var out struct {
		AuthURL string `json:"authUrl"`
	}
	if err := json.Unmarshal(b, &out); err != nil {
		return "", err
	}
	if !strings.HasPrefix(out.AuthURL, "https://") && !strings.HasPrefix(out.AuthURL, "http://") {
		return "", errors.New("Antigravity returned no sign-in page")
	}
	return out.AuthURL, nil
}

// CompleteSignIn hands Antigravity the authorization code, as its "paste
// the code" box would. [V] CompleteMcpOAuth {server_name, authorization_code}.
func CompleteSignIn(ctx context.Context, hub Hub, server, code string) error {
	_, err := call(ctx, hub, "CompleteMcpOAuth", map[string]string{"serverName": server, "authorizationCode": code})
	return err
}

// call posts one LanguageServerService method over Connect HTTP+JSON.
func call(ctx context.Context, hub Hub, method string, in any) ([]byte, error) {
	body, _ := json.Marshal(in)
	url := fmt.Sprintf("http://127.0.0.1:%d/exa.language_server_pb.LanguageServerService/%s", hub.HTTPPort, method)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Connect-Protocol-Version", "1")
	req.Header.Set("x-antigravity-csrf-token", hub.CSRFToken)
	req.Header.Set("x-codeium-csrf-token", hub.CSRFToken)
	resp, err := (&http.Client{Timeout: 20 * time.Second}).Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("Antigravity %s: HTTP %d: %s", method, resp.StatusCode, strings.TrimSpace(string(b)))
	}
	return b, nil
}
