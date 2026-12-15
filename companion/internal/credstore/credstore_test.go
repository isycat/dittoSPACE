package credstore

import (
	"errors"
	"path/filepath"
	"testing"
)

func TestRoundTrip(t *testing.T) {
	s := Store{Path: filepath.Join(t.TempDir(), "x", "cred.bin")}
	if _, err := s.Load(); !errors.Is(err, ErrNotPaired) {
		t.Fatalf("want ErrNotPaired, got %v", err)
	}
	if err := s.Save([]byte("refresh-token")); err != nil {
		t.Fatal(err)
	}
	b, err := s.Load()
	if err != nil || string(b) != "refresh-token" {
		t.Fatalf("got %q %v", b, err)
	}
	if err := s.Delete(); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Load(); !errors.Is(err, ErrNotPaired) {
		t.Fatal("still there after delete")
	}
}
