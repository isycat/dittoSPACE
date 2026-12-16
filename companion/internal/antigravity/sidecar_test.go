package antigravity

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func TestSetMCPServerKeepsOtherKeys(t *testing.T) {
	p := filepath.Join(t.TempDir(), "mcp_config.json")
	_ = os.WriteFile(p, []byte(`{"mcpServers":{"other":{"serverUrl":"https://x"}},"keep":1}`), 0o600)
	if err := SetMCPServer(p, "https://h.example/mcp"); err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	b, _ := os.ReadFile(p)
	_ = json.Unmarshal(b, &m)
	srv := m["mcpServers"].(map[string]any)
	ds := srv["dittospace"].(map[string]any)
	if m["keep"] == nil || srv["other"] == nil || ds["serverUrl"] != "https://h.example/mcp" || ds["headers"] != nil {
		t.Fatalf("%s", b)
	}
	if err := RemoveMCPServer(p); err != nil {
		t.Fatal(err)
	}
	b, _ = os.ReadFile(p)
	if strings.Contains(string(b), "dittospace") {
		t.Fatalf("not removed: %s", b)
	}
}

func TestSetMCPServerRefusesBrokenJSON(t *testing.T) {
	p := filepath.Join(t.TempDir(), "mcp_config.json")
	_ = os.WriteFile(p, []byte(`{broken`), 0o600)
	if SetMCPServer(p, "x") == nil {
		t.Fatal("must not overwrite a config it cannot parse")
	}
}

func TestSendRunsAgentAPI(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("shell script stub")
	}
	dir := t.TempDir()
	log := filepath.Join(dir, "args")
	stub := filepath.Join(dir, "agentapi")
	_ = os.WriteFile(stub, []byte("#!/bin/sh\nprintf '%s\\n' \"$@\" \"$ANTIGRAVITY_LS_ADDRESS\" > "+log+"\n"), 0o755)
	home := filepath.Join(dir, "home")
	daemon, _ := Dirs(home)
	_ = os.MkdirAll(daemon, 0o700)
	_ = os.WriteFile(filepath.Join(daemon, "hub_7.json"), []byte(`{"csrfToken":"t","httpPort":7,"pid":1}`), 0o600)
	s := Sender{AgentAPI: stub, Home: home}
	if err := s.Send(context.Background(), "conv-123", ""); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(log)
	if string(b) != "send-message\nconv-123\n"+WakeLine+"\n127.0.0.1:7\n" {
		t.Fatalf("args: %q", b)
	}
	if s.Send(context.Background(), "bad id; rm -rf /", "") == nil {
		t.Fatal("accepted a bad conversation id")
	}
}
