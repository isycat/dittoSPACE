// Command dittospace is the backend. This build is the proof stub for spec
// §12 proofs 1 (Claude wake) and 2 (MCP auth): OAuth 2.1 server, static
// tokens, /mcp with six tools, Claude routine fire, owner admin endpoints.
//
// Environment:
//
//	DS_PUBLIC_URL   public origin, e.g. https://example.trycloudflare.com (required)
//	DS_OWNER_KEY    owner secret for consent and /admin (required, ≥ 16 chars; stub only)
//	DS_CONFIG_DIR   members/runtimes/agents YAML (default testdata/config)
//	DS_STATE_DIR    signing key + state snapshot (default ./.dsstate)
//	DS_SECRETS_FILE YAML with owner_key and signing_key_pem (Cloud Run: a
//	                mounted Secret Manager secret); overrides DS_OWNER_KEY
//	                and the key file in DS_STATE_DIR
//	DS_STATE_GCS    bucket/object for the state snapshot instead of a file
//	                (Cloud Run: the local disk is lost on scale to zero)
//	DS_FIREBASE_PROJECT_ID, DS_FIREBASE_API_KEY
//	                non-secret Firebase web config served at /companion/config
//	                and, with DS_WEB_DIR, to the web app
//	DS_WEB_DIR      built web bundle; unset serves no web app
//	DS_OWNER_GOOGLE Google account of the owner, kept out of git (members.yaml)
//	DS_FIRESTORE_PROJECT GCP project for Firestore (chat); DS_FIRESTORE_DB database (default dittospace)
//	PORT            listen port (default 8080; Cloud Run sets it)
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"cloud.google.com/go/firestore"
	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/admin"
	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/chat"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/items"
	"github.com/isycat/dittoSPACE/backend/internal/killswitch"
	"github.com/isycat/dittoSPACE/backend/internal/mcpserver"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

var version = "proof-stub-0.1"

func getenv(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	slog.SetDefault(log)
	run := run
	if os.Getenv("DS_MODE") == "killswitch" {
		run = runKillswitch // same image, second Cloud Run service (spec §10)
	}
	if err := run(log); err != nil {
		log.Error("fatal", "err", err)
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	base := strings.TrimRight(os.Getenv("DS_PUBLIC_URL"), "/")
	if !strings.HasPrefix(base, "https://") && !strings.HasPrefix(base, "http://localhost") && !strings.HasPrefix(base, "http://127.0.0.1") {
		return errors.New("DS_PUBLIC_URL must be https:// (or http://localhost for local tests)")
	}
	owner := os.Getenv("DS_OWNER_KEY")
	var keys *authz.Keys
	if f := os.Getenv("DS_SECRETS_FILE"); f != "" {
		var sec struct {
			OwnerKey      string `yaml:"owner_key"`
			SigningKeyPEM string `yaml:"signing_key_pem"`
		}
		b, err := os.ReadFile(f)
		if err != nil {
			return err
		}
		if err := yaml.Unmarshal(b, &sec); err != nil {
			return fmt.Errorf("secrets file: %w", err)
		}
		if keys, err = authz.ParseKeysPEM([]byte(sec.SigningKeyPEM)); err != nil {
			return fmt.Errorf("secrets file signing_key_pem: %w", err)
		}
		owner = sec.OwnerKey
	}
	if len(owner) < 16 {
		return errors.New("DS_OWNER_KEY must be at least 16 characters")
	}
	cfg, err := config.Load(getenv("DS_CONFIG_DIR", "testdata/config"))
	if err != nil {
		return err
	}
	if g := os.Getenv("DS_OWNER_GOOGLE"); g != "" {
		for i := range cfg.Members {
			if cfg.Members[i].Role == "owner" && cfg.Members[i].Google == "" {
				cfg.Members[i].Google = g
			}
		}
	}
	stateDir := getenv("DS_STATE_DIR", ".dsstate")
	if keys == nil {
		if err := os.MkdirAll(stateDir, 0o700); err != nil {
			return err
		}
		if keys, err = authz.LoadOrCreateKeys(filepath.Join(stateDir, "signing-key.pem")); err != nil {
			return err
		}
	}
	var per store.Persister = store.FilePersister(filepath.Join(stateDir, "state.yaml"))
	if g := os.Getenv("DS_STATE_GCS"); g != "" {
		if per, err = store.ParseGCS(g); err != nil {
			return err
		}
	}
	st, err := store.Open(per)
	if err != nil {
		return err
	}
	// Chat needs Firestore: DS_FIRESTORE_PROJECT (database DS_FIRESTORE_DB,
	// default "dittospace"). Unset: chat tools are off.
	var fs *firestore.Client
	if p := os.Getenv("DS_FIRESTORE_PROJECT"); p != "" {
		if fs, err = openChat(p, getenv("DS_FIRESTORE_DB", "dittospace"), cfg, log); err != nil {
			return err
		}
		defer fs.Close()
	}
	var h http.Handler = NewHandler(Options{Base: base, OwnerKey: owner, Config: cfg, Keys: keys, Store: st, Firestore: fs,
		Items: items.NewMemory(items.ProofItem()), Firer: wake.HTTPFirer{}, Log: log})
	if dir := os.Getenv("DS_WEB_DIR"); dir != "" {
		if h, err = withWeb(h, dir, cfg, log); err != nil {
			return err
		}
	}

	srv := &http.Server{
		Addr: ":" + getenv("PORT", "8080"), Handler: h,
		ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 30 * time.Second, WriteTimeout: 60 * time.Second,
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		_ = srv.Shutdown(sctx)
	}()
	log.Info("listening", "addr", srv.Addr, "public", base, "version", version)
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}

type Options struct {
	Base, OwnerKey string
	Config         *config.Config
	Keys           *authz.Keys
	Store          *store.Store
	Items          items.Store
	Firer          wake.Firer
	Firestore      *firestore.Client // nil: chat off
	DataRepo       *gitstore.Writer  // nil: proof items only; set: the backlog tools (internal/backlog)
	Log            *slog.Logger
	Now            func() time.Time
}

// NewHandler wires every route. Exported shape kept small so tests can use it.
func NewHandler(o Options) http.Handler {
	az := &authz.Server{Base: o.Base, Keys: o.Keys, Store: o.Store, Config: o.Config, OwnerKey: o.OwnerKey, Log: o.Log, Now: o.Now}
	wd := &wake.Dispatcher{Store: o.Store, Config: o.Config, Keys: o.Keys, Firer: o.Firer, Log: o.Log, Now: o.Now}

	var cs *chat.Service
	if o.Firestore != nil {
		cs = &chat.Service{FS: o.Firestore, Dir: chat.DirectoryFrom(o.Config), Waker: wd, Agents: chat.StoreAgents{Store: o.Store}, Log: o.Log, Now: o.Now}
	}
	var bl *backlog.Service
	if o.DataRepo != nil {
		bl = backlog.New(o.DataRepo, mcpserver.ConfigDirectory{Config: o.Config}, mcpserver.WakeEmitter{Wake: wd})
	}

	public := http.NewServeMux()
	az.Register(public)
	(&admin.Admin{OwnerKey: o.OwnerKey, Auth: az, Wake: wd, Store: o.Store}).Register(public)

	mux := http.NewServeMux()
	mux.Handle("/mcp", mcpserver.Handler(&mcpserver.Deps{Version: version, Config: o.Config, Store: o.Store, Items: o.Items, Wake: wd, Auth: az, Chat: cs, Backlog: bl,
		PublicServer: !isLocal(o.Base)}))
	// Non-secret Firebase web config for the companion (same values the web
	// bundle ships). 503 until set.
	mux.Handle("GET /companion/config", (&admin.Limiter{PerMinute: 30}).Wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		pid, key := os.Getenv("DS_FIREBASE_PROJECT_ID"), os.Getenv("DS_FIREBASE_API_KEY")
		if pid == "" || key == "" {
			http.Error(w, "firebase config not set", http.StatusServiceUnavailable)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "public, max-age=300")
		_ = json.NewEncoder(w).Encode(map[string]string{"project_id": pid, "api_key": key})
	})))
	// Not /healthz: Google's front end intercepts that path on Cloud Run.
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte("ok\n")) })
	// Unauthenticated endpoints get a per-IP limit (spec §10).
	mux.Handle("/", (&admin.Limiter{PerMinute: 60}).Wrap(public))
	return mux
}

// withWeb adds the web app and its sign-in check in front of the API routes.
func withWeb(api http.Handler, dir string, cfg *config.Config, log *slog.Logger) (http.Handler, error) {
	pid, key := os.Getenv("DS_FIREBASE_PROJECT_ID"), os.Getenv("DS_FIREBASE_API_KEY")
	if pid == "" || key == "" {
		return nil, errors.New("DS_WEB_DIR needs DS_FIREBASE_PROJECT_ID and DS_FIREBASE_API_KEY")
	}
	mux := http.NewServeMux()
	mux.Handle("/", api)
	mux.Handle("POST /api/session", (&admin.Limiter{PerMinute: 30}).Wrap(&webapp.Session{
		Project: pid, APIKey: key, Members: cfg.Members, Token: killswitch.MetadataToken, Log: log}))
	err := webapp.RegisterStatic(mux, dir, webapp.ClientConfig{
		ProjectID: pid, APIKey: key, AuthDomain: pid + ".firebaseapp.com", Database: "dittospace",
		Providers: []string{"google"}, Board: "sample", BoardName: "Sample project",
	})
	return mux, err
}

func isLocal(base string) bool {
	return strings.HasPrefix(base, "http://localhost") || strings.HasPrefix(base, "http://127.0.0.1")
}

// runKillswitch serves the budget Pub/Sub push endpoint.
//
//	DS_KILL_PROJECT, DS_KILL_REGION, DS_KILL_SERVICE (default dittospace),
//	DS_KILL_BUDGET (budget display name, default dittoSPACE),
//	DS_KILL_FIRESTORE_DB (named database locked to deny-all at the hard stop; empty skips),
//	DS_KILL_SIMULATE (default true; set "false" to arm)
func runKillswitch(log *slog.Logger) error {
	cfg := killswitch.Config{
		Project: os.Getenv("DS_KILL_PROJECT"), Region: os.Getenv("DS_KILL_REGION"),
		Service: getenv("DS_KILL_SERVICE", "dittospace"), Budget: getenv("DS_KILL_BUDGET", "dittoSPACE"),
		Simulate:    os.Getenv("DS_KILL_SIMULATE") != "false",
		FirestoreDB: os.Getenv("DS_KILL_FIRESTORE_DB"),
	}
	if cfg.Project == "" || cfg.Region == "" {
		return errors.New("DS_KILL_PROJECT and DS_KILL_REGION are required")
	}
	h := &killswitch.Handler{Cfg: cfg, Token: killswitch.MetadataToken, Log: log}
	srv := &http.Server{Addr: ":" + getenv("PORT", "8080"), Handler: h, ReadHeaderTimeout: 10 * time.Second}
	log.Info("killswitch listening", "project", cfg.Project, "service", cfg.Service, "simulate", cfg.Simulate)
	return srv.ListenAndServe()
}

// openChat connects to Firestore and makes sure #general and one channel
// per agent project exist (spec §2.11).
func openChat(project, db string, cfg *config.Config, log *slog.Logger) (*firestore.Client, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	fs, err := firestore.NewClientWithDatabase(context.Background(), project, db)
	if err != nil {
		return nil, err
	}
	cs := &chat.Service{FS: fs, Dir: chat.DirectoryFrom(cfg), Log: log}
	seen := map[string]bool{"general": true}
	if err := cs.EnsureChannel(ctx, "general", "", ""); err != nil {
		log.Warn("chat: ensure #general", "err", err)
	}
	for _, a := range cfg.Agents {
		if a.Project != "" && !seen[a.Project] && chat.ValidChannelName(a.Project) {
			seen[a.Project] = true
			if err := cs.EnsureChannel(ctx, a.Project, a.Project, ""); err != nil {
				log.Warn("chat: ensure channel", "channel", a.Project, "err", err)
			}
		}
	}
	return fs, nil
}
