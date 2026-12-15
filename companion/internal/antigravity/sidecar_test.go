package antigravity

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestInstallKeepsOtherKeys(t *testing.T) {
	dir := t.TempDir()
	cfg := filepath.Join(dir, "config.json")
	_ = os.WriteFile(cfg, []byte(`{"theme":"dark","sidecars":{"other":{"enabled":true}}}`), 0o600)
	if err := Install(dir, `C:\Program Files\dittoSPACE\dittospace-companion.exe`); err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	b, _ := os.ReadFile(cfg)
	_ = json.Unmarshal(b, &m)
	sc := m["sidecars"].(map[string]any)
	if m["theme"] != "dark" || sc["other"] == nil || sc[SidecarID].(map[string]any)["enabled"] != true {
		t.Fatalf("config.json: %s", b)
	}
	b, _ = os.ReadFile(filepath.Join(dir, "sidecars", SidecarID, "sidecar.json"))
	var def map[string]any
	_ = json.Unmarshal(b, &def)
	if def["args"].([]any)[0] != "--antigravity-sidecar" || def["restart_policy"] != "always" {
		t.Fatalf("sidecar.json: %s", b)
	}
	if err := Uninstall(dir); err != nil {
		t.Fatal(err)
	}
}

func TestInstallRefusesBrokenJSON(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "config.json"), []byte(`{broken`), 0o600)
	if Install(dir, "x") == nil {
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
	_ = os.WriteFile(stub, []byte("#!/bin/sh\nprintf '%s\\n' \"$@\" > "+log+"\n"), 0o755)
	s := Sender{AgentAPI: stub}
	if err := s.Send(context.Background(), "conv-123"); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(log)
	if string(b) != "send-message\nconv-123\n"+WakeLine+"\n" {
		t.Fatalf("args: %q", b)
	}
	if s.Send(context.Background(), "bad id; rm -rf /") == nil {
		t.Fatal("accepted a bad conversation id")
	}
}
