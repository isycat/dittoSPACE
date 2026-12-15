//go:build !windows

package winsys

import (
	"testing"
	"time"
)

func TestSingleInstanceHandoff(t *testing.T) {
	t.Setenv("XDG_RUNTIME_DIR", t.TempDir())
	in, err := Acquire()
	if err != nil {
		t.Fatal(err)
	}
	defer in.Close()
	if _, err := Acquire(); err != ErrRunning {
		t.Fatalf("second acquire: %v", err)
	}
	got := make(chan string, 1)
	if err := in.Listen(func(l string) { got <- l }); err != nil {
		t.Fatal(err)
	}
	if err := Handoff("dittospace://paired?code=abc"); err != nil {
		t.Fatal(err)
	}
	select {
	case l := <-got:
		if l != "dittospace://paired?code=abc" {
			t.Fatal(l)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no handoff")
	}
}
