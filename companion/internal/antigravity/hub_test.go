package antigravity

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestFindHub(t *testing.T) {
	d := t.TempDir()
	w := func(name, body string, age time.Duration) {
		p := filepath.Join(d, name)
		if err := os.WriteFile(p, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
		ts := time.Now().Add(-age)
		_ = os.Chtimes(p, ts, ts)
	}
	w("hub_1.json", `{"csrfToken":"old","httpPort":1,"pid":10}`, 2*time.Hour)
	w("hub_2.json", `{"csrfToken":"dead","httpPort":2,"pid":20}`, 0)
	w("hub_3.json", `{"csrfToken":"live","httpPort":50387,"pid":30}`, time.Hour)
	w("hub_4.json", `not json`, 0)
	alive := func(pid int) bool { return pid != 20 }
	h, err := FindHub(d, alive)
	if err != nil || h.CSRFToken != "live" {
		t.Fatalf("got %+v, %v", h, err)
	}
	if env := h.Env(); env[0] != "ANTIGRAVITY_LS_ADDRESS=127.0.0.1:50387" {
		t.Fatalf("env %v", env)
	}
	if _, err := FindHub(d, func(int) bool { return false }); err != ErrNotRunning {
		t.Fatalf("want ErrNotRunning, got %v", err)
	}
}
