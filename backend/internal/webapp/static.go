package webapp

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
)

// ClientConfig is what config.js hands the bundle: public Firebase values.
type ClientConfig struct {
	ProjectID, APIKey, AuthDomain, Database string
	Providers                               []string // sign-in providers enabled in Firebase Auth
	Board, BoardName                        string   // board the app opens
}

func (c ClientConfig) script() ([]byte, error) {
	b, err := json.Marshal(map[string]any{
		"firebase":    map[string]string{"apiKey": c.APIKey, "authDomain": c.AuthDomain, "projectId": c.ProjectID},
		"database":    c.Database,
		"providers":   c.Providers,
		"project":     c.Board,
		"projectName": c.BoardName,
	})
	return []byte("window.DITTOSPACE_CONFIG = " + string(b) + ";\n"), err
}

// RegisterStatic adds one route per top-level entry of dir, so the bundle
// cannot shadow API routes. config.js comes from cfg, not from the bundle.
func RegisterStatic(mux *http.ServeMux, dir string, cfg ClientConfig) error {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return fmt.Errorf("web bundle: %w", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "index.html")); err != nil {
		return fmt.Errorf("web bundle: %w", err)
	}
	script, err := cfg.script()
	if err != nil {
		return err
	}
	files := assets(dir)
	for _, e := range entries {
		name := e.Name()
		switch {
		case name == "config.js" || name == "index.html" || strings.HasSuffix(name, ".gz"):
		case e.IsDir():
			mux.Handle("GET /"+name+"/", files)
		default:
			mux.Handle("GET /"+name, files)
		}
	}
	mux.Handle("GET /{$}", files)
	mux.HandleFunc("GET /config.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write(script)
	})
	return nil
}

// assets serves files from dir, using the .gz copy the image build makes
// when the browser accepts it.
func assets(dir string) http.Handler {
	plain := http.FileServer(http.Dir(dir))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-cache") // revalidate, so a deploy shows up at once
		w.Header().Set("Vary", "Accept-Encoding")
		if strings.HasSuffix(r.URL.Path, ".js") && strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
			gz := filepath.Join(dir, filepath.FromSlash(filepath.Clean("/"+r.URL.Path))+".gz")
			if _, err := os.Stat(gz); err == nil {
				w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
				w.Header().Set("Content-Encoding", "gzip")
				http.ServeFile(w, r, gz)
				return
			}
		}
		plain.ServeHTTP(w, r)
	})
}
