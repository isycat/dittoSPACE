package logfile

import (
	"os"
	"testing"
)

func TestRotate(t *testing.T) {
	w := &Writer{Dir: t.TempDir(), Name: "c", Max: 10, Keep: 3}
	for i := 0; i < 10; i++ {
		if _, err := w.Write([]byte("123456")); err != nil {
			t.Fatal(err)
		}
	}
	for i := 0; i < 3; i++ {
		if _, err := os.Stat(w.path(i)); err != nil {
			t.Fatalf("missing %s", w.path(i))
		}
	}
	if _, err := os.Stat(w.path(3)); err == nil {
		t.Fatal("kept too many files")
	}
}
