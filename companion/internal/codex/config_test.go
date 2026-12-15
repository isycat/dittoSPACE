package codex

import (
	"os"
	"path/filepath"
	"testing"
)

func TestSetMCPServerReplaces(t *testing.T) {
	p := filepath.Join(t.TempDir(), "config.toml")
	_ = os.WriteFile(p, []byte("model = \"gpt\"\n\n[mcp_servers.dittospace]\nurl = \"old\"\n\n[mcp_servers.other]\nurl = \"x\"\n"), 0o600)
	if err := SetMCPServer(p, "https://h.example/mcp"); err != nil {
		t.Fatal(err)
	}
	if err := SetMCPServer(p, "https://h.example/mcp"); err != nil { // idempotent
		t.Fatal(err)
	}
	b, _ := os.ReadFile(p)
	want := "model = \"gpt\"\n\n[mcp_servers.other]\nurl = \"x\"\n\n[mcp_servers.dittospace]\nurl = \"https://h.example/mcp\"\nbearer_token_env_var = \"DITTOSPACE_TOKEN\"\n"
	if string(b) != want {
		t.Fatalf("got:\n%s\nwant:\n%s", b, want)
	}
}
