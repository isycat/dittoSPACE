// Package logfile is a size-rotated log file: %LOCALAPPDATA%\dittoSPACE\logs,
// 5 files of 5 MB (spec §6.6).
package logfile

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
)

// Writer rotates name.log -> name.1.log ... name.<Keep-1>.log.
type Writer struct {
	Dir, Name string
	Max       int64
	Keep      int

	mu   sync.Mutex
	f    *os.File
	size int64
}

// Default returns the companion's log writer.
func Default(name string) (*Writer, error) {
	base, err := os.UserCacheDir() // %LOCALAPPDATA% on Windows
	if err != nil {
		return nil, err
	}
	w := &Writer{Dir: filepath.Join(base, "dittoSPACE", "logs"), Name: name, Max: 5 << 20, Keep: 5}
	return w, w.open()
}

func (w *Writer) path(i int) string {
	if i == 0 {
		return filepath.Join(w.Dir, w.Name+".log")
	}
	return filepath.Join(w.Dir, fmt.Sprintf("%s.%d.log", w.Name, i))
}

func (w *Writer) open() error {
	if err := os.MkdirAll(w.Dir, 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(w.path(0), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	st, _ := f.Stat()
	w.f, w.size = f, st.Size()
	return nil
}

// Write implements io.Writer.
func (w *Writer) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.f == nil {
		if err := w.open(); err != nil {
			return 0, err
		}
	}
	if w.size+int64(len(p)) > w.Max {
		w.f.Close()
		for i := w.Keep - 1; i > 0; i-- {
			_ = os.Rename(w.path(i-1), w.path(i))
		}
		if err := w.open(); err != nil {
			return 0, err
		}
	}
	n, err := w.f.Write(p)
	w.size += int64(n)
	return n, err
}
