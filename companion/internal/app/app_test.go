package app

import (
	"path/filepath"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/credstore"
)

func TestWakeSentenceMatchesSpec(t *testing.T) {
	// spec §5.3
	want := "dittoSPACE wake w_8f2c. Quiet mode: off. Call inbox_read with this wake id and repeat until it returns idle."
	if got := WakeSentence("w_8f2c", false); got != want {
		t.Fatalf("got %q", got)
	}
}

func TestCredsRoundTrip(t *testing.T) {
	s := credstore.Store{Path: filepath.Join(t.TempDir(), "cred.bin")}
	in := Creds{RefreshToken: "r", Device: "pc-main", Runtimes: []string{"codex-local"}, Tokens: map[string]string{"codex-local": "dsp_x"}}
	if err := saveCreds(s, in); err != nil {
		t.Fatal(err)
	}
	out, err := loadCreds(s)
	if err != nil || out.Device != "pc-main" || out.Tokens["codex-local"] != "dsp_x" {
		t.Fatalf("%+v %v", out, err)
	}
}
