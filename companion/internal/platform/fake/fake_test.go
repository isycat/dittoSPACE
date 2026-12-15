package fake

import (
	"errors"
	"testing"

	"github.com/isycat/dittoSPACE/companion/internal/platform"
)

func TestSingleInstanceAndSecrets(t *testing.T) {
	p := New(t.TempDir()).Platform()
	in, err := p.Instance.Acquire()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := p.Instance.Acquire(); !errors.Is(err, platform.ErrRunning) {
		t.Fatal("second acquire should fail")
	}
	var got string
	_ = in.Listen(func(l string) { got = l })
	_ = p.Instance.Handoff("dittospace://paired?code=x")
	if got != "dittospace://paired?code=x" {
		t.Fatal(got)
	}
	if _, err := p.Secrets.Get("refresh_token"); !errors.Is(err, platform.ErrNoSecret) {
		t.Fatal(err)
	}
}
