// Command dittospace is the backend. This build is the proof stub for spec
// §12 proofs 1 (Claude wake) and 2 (MCP auth): OAuth 2.1 server, static
// tokens, /mcp with six tools, Claude routine fire, owner admin endpoints.
//
// Environment:
//
//	DS_PUBLIC_URL   public origin, e.g. https://example.trycloudflare.com (required)
//	DS_OWNER_KEY    owner secret for consent and /admin (required, ≥ 16 chars; stub only)
//	DS_CONFIG_DIR   local runs only: members/runtimes/coordinators YAML (the
//	                deployed service reads config/ from the data repo)
//	DS_STATE_DIR    signing key + state snapshot (default ./.dsstate)
//	DS_SECRETS_FILE YAML with owner_key and signing_key_pem (Cloud Run: a
//	                mounted Secret Manager secret); overrides DS_OWNER_KEY
//	                and the key file in DS_STATE_DIR
//	DS_STATE_GCS    bucket/object for the state snapshot instead of a file
//	                (Cloud Run: the local disk is lost on scale to zero)
//	DS_FIREBASE_PROJECT_ID, DS_FIREBASE_API_KEY (and DS_FIRESTORE_DB)
//	                non-secret Firebase web config served at /companion/config
//	                and, with DS_WEB_DIR, to the web app
//	DS_WEB_DIR      built web bundle; unset serves no web app
//	DS_OWNER_GOOGLE Google account of the owner, kept out of git (members.yaml)
//	DS_OWNER_GITHUB_ID numeric GitHub user id of the owner, kept out of git
//	DS_AUTH_PROVIDERS sign-in buttons shown: google, github (split on , ; or space)
//	                (default google; add github once Firebase Auth has the GitHub provider)
//	DS_FIRESTORE_PROJECT GCP project for Firestore (chat); DS_FIRESTORE_DB database (default dittospace)
//	DS_CHAT_INDEX_GCS bucket/object of the chat search index (unset: chat search off)
//	PORT            listen port (default 8080; Cloud Run sets it)
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strconv"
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
	"github.com/isycat/dittoSPACE/backend/internal/indexsync"
	"github.com/isycat/dittoSPACE/backend/internal/items"
	"github.com/isycat/dittoSPACE/backend/internal/killswitch"
	"github.com/isycat/dittoSPACE/backend/internal/mcpserver"
	"github.com/isycat/dittoSPACE/backend/internal/pairing"
	"github.com/isycat/dittoSPACE/backend/internal/profile"
	"github.com/isycat/dittoSPACE/backend/internal/seen"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/webapi"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
	"golang.org/x/oauth2/google"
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
	var dataAppID int64
	var dataAppKey string
	var dataHookSecret string
	var keys *authz.Keys
	if f := os.Getenv("DS_SECRETS_FILE"); f != "" {
		var sec struct {
			OwnerKey       string `yaml:"owner_key"`
			SigningKeyPEM  string `yaml:"signing_key_pem"`
			DataAppID      int64  `yaml:"data_app_id"`
			DataAppKeyPEM  string `yaml:"data_app_key_pem"`
			DataHookSecret string `yaml:"data_webhook_secret"`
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
		dataAppID, dataAppKey = sec.DataAppID, sec.DataAppKeyPEM
		dataHookSecret = sec.DataHookSecret
	}
	if len(owner) < 16 {
		return errors.New("DS_OWNER_KEY must be at least 16 characters")
	}
	remote, err := dataRemote(dataAppID, dataAppKey)
	if err != nil {
		return err
	}
	var cfgRemote gitstore.Remote
	if remote != nil {
		cfgRemote = remote
	}
	cfg, err := loadConfig(cfgRemote, log)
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
	if s := os.Getenv("DS_OWNER_GITHUB_ID"); s != "" {
		id, err := strconv.ParseInt(s, 10, 64)
		if err != nil || id <= 0 {
			return fmt.Errorf("DS_OWNER_GITHUB_ID must be a numeric GitHub user id, got %q", s)
		}
		for i := range cfg.Members {
			if cfg.Members[i].Role == "owner" && cfg.Members[i].GitHubID == 0 {
				cfg.Members[i].GitHubID = id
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
	// Seed each coordinator's primary address from config until it registers one.
	_ = st.Update(func(s *store.State) error {
		for _, a := range cfg.AgentList() {
			if a.Address != "" && s.Agent(a.ID).Session == "" {
				s.Agent(a.ID).Session = a.Address
			}
		}
		return nil
	})
	if remote != nil {
		moveRenamedCoordinators(st, cfg, log)
		pruneUnknownCoordinators(st, cfg, log)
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
	if remote != nil && fs != nil && len(cfg.AgentList()) > 0 {
		pruneFirestoreCoordinators(fs, cfg, log)
	}
	data, err := openDataRepo(remote, fs, log)
	if err != nil {
		return err
	}
	var ver *webapp.Verifier
	if pid := os.Getenv("DS_FIREBASE_PROJECT_ID"); pid != "" {
		ver = &webapp.Verifier{Project: pid, Members: cfg.Members}
	}
	// Chat search index object: DS_CHAT_INDEX_GCS = "bucket/search/index.bin".
	var chatIndex chat.Blob
	if g := os.Getenv("DS_CHAT_INDEX_GCS"); g != "" {
		if chatIndex, err = store.ParseGCS(g); err != nil {
			return err
		}
	}
	// Companion pairing signs Firebase custom tokens as the service account
	// (DS_SIGNER_EMAIL, else the metadata server); needs Firestore and sign-in.
	var signer pairing.Signer
	if fs != nil && ver != nil {
		hc, err := google.DefaultClient(context.Background(), "https://www.googleapis.com/auth/cloud-platform")
		if err != nil {
			return err
		}
		signer = &pairing.IAMSigner{Email: os.Getenv("DS_SIGNER_EMAIL"), HTTP: hc}
	}
	var chatSvc *chat.Service
	var h http.Handler = NewHandler(Options{Base: base, OwnerKey: owner, Config: cfg, Keys: keys, Store: st, Firestore: fs,
		Items: items.NewMemory(items.ProofItem()), Firer: wake.HTTPFirer{}, Log: log, DataRepo: data, DataHookSecret: dataHookSecret, Verifier: ver, Guard: guardFromEnv(), Signer: signer,
		ChatIndex: chatIndex, ChatReady: func(c *chat.Service) { chatSvc = c }})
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
	if chatSvc != nil {
		// Cold start: load the search index, archive anything left over.
		sctx, cancel := context.WithTimeout(ctx, 30*time.Second)
		if chatSvc.IndexBlob != nil {
			if err := chatSvc.LoadIndex(sctx); err != nil {
				log.Warn("chat search index", "err", err)
			}
		}
		if err := chatSvc.FlushAll(sctx); err != nil {
			log.Warn("chat archive at start", "err", err)
		}
		cancel()
	}
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		if chatSvc != nil { // SIGTERM: archive the last batch (spec §2.11)
			if err := chatSvc.FlushAll(sctx); err != nil {
				log.Warn("chat archive at shutdown", "err", err)
			}
		}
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
	Firestore      *firestore.Client   // nil: chat off
	DataRepo       *gitstore.Writer    // nil: proof items only; set: the backlog tools (internal/backlog)
	DataHookSecret string              // data App webhook secret; empty: no /github/webhook (outside pushes seen at cold start only)
	Verifier       *webapp.Verifier    // session cookie check for the web API; nil: no web API
	Guard          func() webapi.Guard // bill guard for /api/overview; nil: not shown
	Signer         pairing.Signer      // Firebase custom tokens for companion pairing; nil: no pairing routes
	ChatIndex      chat.Blob           // search/index.bin; nil: chat search off
	ChatReady      func(*chat.Service) // called once with the chat service (start-up and shutdown flushes)
	Log            *slog.Logger
	Now            func() time.Time
}

// NewHandler wires every route. Exported shape kept small so tests can use it.
func NewHandler(o Options) http.Handler {
	sn := &seen.Tracker{Store: o.Store, Now: o.Now}
	az := &authz.Server{Base: o.Base, Keys: o.Keys, Store: o.Store, Config: o.Config, OwnerKey: o.OwnerKey, Log: o.Log, Now: o.Now}
	az.Seen = sn
	if v := o.Verifier; v != nil {
		az.Member = func(r *http.Request) (string, string, error) {
			m, err := v.Member(r)
			return m.ID, m.Role, err
		}
	}
	wd := &wake.Dispatcher{Store: o.Store, Config: o.Config, Keys: o.Keys, Firer: o.Firer, Log: o.Log, Now: o.Now}

	var cs *chat.Service
	if o.Firestore != nil {
		dir := chat.DirectoryFrom(o.Config)
		dir.NameOf = func(id string) string { return profile.DisplayName(o.Config, o.Store, id) }
		cs = &chat.Service{FS: o.Firestore, Dir: dir, Waker: wd, Agents: chat.StoreAgents{Store: o.Store}, Log: o.Log, Now: o.Now}
		cs.IndexBlob = o.ChatIndex
		if o.DataRepo != nil {
			cs.Archive = chat.RemoteCommitter{Remote: o.DataRepo.Remote, AuthorName: "dittoSPACE chat", AuthorEmail: "chat@system.dittospace"}
		}
		if o.ChatReady != nil {
			o.ChatReady(cs)
		}
	}
	var bl *backlog.Service
	if o.DataRepo != nil {
		bl = backlog.New(o.DataRepo, mcpserver.ConfigDirectory{Config: o.Config}, mcpserver.WakeEmitter{Wake: wd})
		if o.Store != nil {
			bl.Claims = storeClaims{o.Store}
		}
		if cs != nil {
			// Every project has its main channel, linked by channel.project (owner 16:09).
			go ensureProjectChannels(cs, bl, o.Log)
		}
	}
	webAPI := func(mux *http.ServeMux) {
		if bl != nil && o.Verifier != nil {
			api := &backlog.API{S: bl, Who: func(r *http.Request) (gitstore.Actor, bool) {
				m, ok := webapp.MemberFrom(r.Context())
				return gitstore.Actor{ID: m.ID}, ok
			}}
			api.Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 300}).Wrap(o.Verifier.Require(h)) })
		}
		if o.Verifier != nil {
			pa := &profile.API{Config: o.Config, State: o.Store, Now: o.Now}
			if o.Firestore != nil {
				pa.Images = profile.FirestoreImages{FS: o.Firestore}
			}
			pa.Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 300}).Wrap(o.Verifier.Require(h)) })
		}
		if o.Verifier != nil {
			wa := &webapi.API{Config: o.Config, Store: o.Store, Wake: wd, Guard: o.Guard, Seen: sn, Now: o.Now}
			if bl != nil {
				wa.Items = bl
				wa.ResolveProject = func(ctx context.Context, s string) (string, bool) {
					ps, err := bl.Projects(ctx)
					if err != nil {
						return "", false
					}
					p, ok := backlog.ResolveProject(ps, s)
					return p.ID, ok
				}
			}
			if o.DataRepo != nil {
				wa.SaveSubscriptions = func(ctx context.Context, id string, subs []string) error {
					return saveSubscriptions(ctx, o.DataRepo.Remote, id, subs)
				}
			}
			wa.Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 300}).Wrap(o.Verifier.Require(h)) })
		}
	}

	public := http.NewServeMux()
	az.Register(public)
	(&admin.Admin{OwnerKey: o.OwnerKey, Auth: az, Wake: wd, Store: o.Store}).Register(public)

	mux := http.NewServeMux()
	webAPI(mux)
	if o.Firestore != nil && o.Verifier != nil && o.Signer != nil {
		ps := &pairing.Service{Store: pairing.FirestoreStore{FS: o.Firestore}, Signer: o.Signer, Sessions: o.Verifier,
			IDTokens: &webapp.Verifier{Project: o.Verifier.Project, KeysURL: webapp.IDTokenKeysURL}, Config: o.Config, State: o.Store, Seen: sn, Log: o.Log, Now: o.Now, TakeCode: az.TakeCode}
		wd.Mirror = ps.Mirror
		// Notification cards on the owner's PC (announcements, mentions,
		// paused coordinators); the PCs belong to the owner.
		owner := ""
		for _, m := range o.Config.Members {
			if m.Role == "owner" {
				owner = m.ID
				break
			}
		}
		toPC := func(ctx context.Context, n chat.PCNotice) {
			if owner == "" || (n.User != "" && n.User != owner) {
				return
			}
			ps.Notify(ctx, pairing.Notice{Kind: n.Kind, Title: n.Title, Body: n.Body, Ref: n.Ref, Link: n.Link,
				Coordinator: n.Coordinator, Detail: n.Detail})
		}
		wd.OnPaused = func(ctx context.Context, agent, reason string) { toPC(ctx, chat.PausedNotice(agent, reason)) }
		ps.Actions.Resume = func(_ context.Context, id string) error { wd.Resume(id); return nil }
		if cs != nil && owner != "" {
			cs.Notify = toPC
			ps.Actions.AckAnnouncement = func(ctx context.Context, id string) error {
				_, err := cs.MarkAnnouncement(ctx, chat.Member(owner), id, chat.RcptAcked)
				return err
			}
			ps.Actions.Approve = func(ctx context.Context, ch string, seq int64) error {
				_, err := cs.React(ctx, chat.Member(owner), ch, seq, "👍", true)
				return err
			}
		}
		ps.Register(mux, (&admin.Limiter{PerMinute: 60}).Wrap)
		ps.RegisterWeb(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 60}).Wrap(o.Verifier.Require(h)) })
	}
	if bl != nil && o.DataHookSecret != "" {
		branch := getenv("DS_DATA_BRANCH", "main")
		mux.Handle("POST /github/webhook", &gitstore.PushHook{Secret: []byte(o.DataHookSecret), Branch: branch,
			OnPush: func(ctx context.Context, ref, before, after string) {
				if sy, ok := o.DataRepo.Index.(*indexsync.Sync); ok {
					if err := sy.HandlePush(ctx, indexsync.PushEvent{Ref: ref, Before: before, After: after}); err != nil {
						slog.Error("data repo push: index", "err", err)
					}
				}
				if h, _ := bl.Head(ctx); h != after {
					bl.Reload()
				}
			}})
	}
	mcpDeps := &mcpserver.Deps{Version: version, Config: o.Config, Store: o.Store, Items: o.Items, Wake: wd, Auth: az, Chat: cs, Backlog: bl,
		PublicServer: !isLocal(o.Base), Seen: sn}
	if o.DataRepo != nil {
		mcpDeps.SaveCoordinator = func(ctx context.Context, a config.Agent) error { return saveCoordinator(ctx, o.DataRepo.Remote, a) }
		mcpDeps.SaveSubscriptions = func(ctx context.Context, id string, subs []string) error {
			return saveSubscriptions(ctx, o.DataRepo.Remote, id, subs)
		}
	}
	if bl != nil {
		mcpDeps.ResolveProject = func(ctx context.Context, name string) (string, bool) {
			ps, err := bl.Projects(ctx)
			if err != nil {
				return "", false
			}
			p, ok := backlog.ResolveProject(ps, name)
			return p.ID, ok
		}
		mcpDeps.SimilarProject = func(ctx context.Context, name string) (string, bool) {
			ps, err := bl.Projects(ctx)
			if err != nil {
				return "", false
			}
			p, ok := backlog.CloseProject(ps, name)
			return p.Name, ok
		}
		mcpDeps.CreateProject = func(ctx context.Context, name string) (string, error) {
			ps, err := bl.Projects(ctx)
			if err != nil {
				return "", err
			}
			if len(ps) >= backlog.MaxProjects {
				return "", fmt.Errorf("already %d projects, the most allowed; ask the owner to add %q", len(ps), name)
			}
			p, err := backlog.NewProject(name, ps)
			if err != nil {
				return "", err
			}
			if err := saveProject(ctx, o.DataRepo.Remote, p); err != nil {
				return "", err
			}
			bl.Reload()
			if cs != nil {
				if err := cs.EnsureProjectChannel(ctx, p.ID); err != nil {
					slog.Warn("chat: project channel", "project", p.ID, "err", err)
				}
			}
			slog.Info("project created on register", "project", p.ID, "name", p.Name, "key", p.Key)
			return p.ID, nil
		}
	}
	mux.Handle("/mcp", mcpserver.Handler(mcpDeps))
	// /mcp/<runtime>: the same server; the URL tells the consent page which
	// install is connecting.
	for _, rt := range o.Config.Runtimes {
		if rt.OAuth() {
			mux.Handle("/mcp/"+rt.ID, mcpserver.HandlerAt(mcpDeps, az.ResourceMetadataURL()+"/mcp/"+rt.ID))
		}
	}
	if cs != nil && o.Verifier != nil {
		v := o.Verifier
		(&chat.HTTP{Chat: cs, Log: o.Log, Auth: func(r *http.Request) (string, error) {
			m, err := v.Member(r)
			return m.ID, err
		}}).Register(mux)
	}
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
		_ = json.NewEncoder(w).Encode(map[string]string{"project_id": pid, "api_key": key, "database": getenv("DS_FIRESTORE_DB", "dittospace")})
	})))
	// Not /healthz: Google's front end intercepts that path on Cloud Run.
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte("ok\n")) })
	// Unauthenticated endpoints get a per-IP limit (spec §10).
	mux.Handle("/", (&admin.Limiter{PerMinute: 60}).Wrap(public))
	return noStore404(mux)
}

// noStore404 marks 404s no-store. Firebase Hosting caches a 404 without it for
// 10 min, so a client that asked for a route just before it was deployed kept
// getting "404 page not found" after it went live.
func noStore404(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { h.ServeHTTP(&notFoundWriter{ResponseWriter: w}, r) })
}

type notFoundWriter struct{ http.ResponseWriter }

func (w *notFoundWriter) WriteHeader(code int) {
	if code == http.StatusNotFound && w.Header().Get("Cache-Control") == "" {
		w.Header().Set("Cache-Control", "no-store")
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *notFoundWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *notFoundWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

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
		Providers: authProviders(os.Getenv("DS_AUTH_PROVIDERS")), Board: "sample", BoardName: "Sample project",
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
	for _, a := range cfg.AgentList() {
		if a.Project != "" && !seen[a.Project] && chat.ValidChannelName(a.Project) {
			seen[a.Project] = true
			if err := cs.EnsureProjectChannel(ctx, a.Project); err != nil {
				log.Warn("chat: ensure channel", "channel", a.Project, "err", err)
			}
		}
	}
	// One-time move from one doc per message to chunks; must finish before
	// any post, or older messages would be left behind.
	mctx, mcancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer mcancel()
	if _, err := cs.MigrateToChunks(mctx); err != nil {
		fs.Close()
		return nil, fmt.Errorf("chat: move messages into chunks: %w", err)
	}
	return fs, nil
}

// openDataRepo starts the git writer on the data repo named by DS_DATA_REPO
// ("owner/name", branch DS_DATA_BRANCH, default main), authenticated as the
// data GitHub App: id from DS_DATA_APP_ID (or data_app_id in the secrets
// file), private key from the secrets file only. Unset: nil (backlog tools off).
// With Firestore, the board index is kept in step (internal/indexsync).
func openDataRepo(remote *gitstore.GitHub, fs *firestore.Client, log *slog.Logger) (*gitstore.Writer, error) {
	if remote == nil {
		return nil, nil
	}
	w := &gitstore.Writer{Remote: remote}
	if fs != nil {
		sy := &indexsync.Sync{Remote: remote, Store: &indexsync.FirestoreStore{Client: fs}, Branch: remote.Branch}
		w.Index = sy
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
			defer cancel()
			if err := sy.ColdStart(ctx); err != nil {
				log.Error("data repo index cold start", "err", err)
			}
		}()
	}
	w.Start(context.Background())
	log.Info("data repo", "repo", remote.Owner+"/"+remote.Repo, "branch", remote.Branch, "index", fs != nil)
	return w, nil
}

// dataRemote is the data repo named by DS_DATA_REPO=owner/name (nil when
// unset), authenticated as the data App.
func dataRemote(appID int64, keyPEM string) (*gitstore.GitHub, error) {
	repo := os.Getenv("DS_DATA_REPO")
	if repo == "" {
		return nil, nil
	}
	owner, name, ok := strings.Cut(repo, "/")
	if !ok || owner == "" || name == "" || strings.Contains(name, "/") {
		return nil, fmt.Errorf("DS_DATA_REPO must be owner/name, got %q", repo)
	}
	if s := os.Getenv("DS_DATA_APP_ID"); s != "" {
		id, err := strconv.ParseInt(s, 10, 64)
		if err != nil {
			return nil, fmt.Errorf("DS_DATA_APP_ID: %w", err)
		}
		appID = id
	}
	if appID == 0 || keyPEM == "" {
		return nil, errors.New("DS_DATA_REPO is set but the secrets file has no data_app_id / data_app_key_pem")
	}
	key, err := gitstore.ParseAppKey([]byte(keyPEM))
	if err != nil {
		return nil, fmt.Errorf("data_app_key_pem: %w", err)
	}
	app := &gitstore.AppAuth{AppID: appID, Key: key, Owner: owner, Repo: name}
	return &gitstore.GitHub{Owner: owner, Repo: name, Branch: getenv("DS_DATA_BRANCH", "main"), Token: app.Token}, nil
}

// loadConfig reads members, runtimes, coordinators and limits from the data
// repo's config/ folder, or from DS_CONFIG_DIR for local runs. With neither,
// the config is empty: the app shows empty states, never sample entries.
func loadConfig(remote gitstore.Remote, log *slog.Logger) (*config.Config, error) {
	if remote != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		head, err := remote.Head(ctx)
		if err != nil {
			return nil, fmt.Errorf("data repo config: %w", err)
		}
		cfg, err := config.LoadFrom(func(name string) ([]byte, error) {
			b, _, err := remote.ReadFile(ctx, head, "config/"+name)
			if errors.Is(err, gitstore.ErrNotFound) {
				return nil, config.ErrMissing
			}
			return b, err
		}, false)
		if err == nil {
			log.Info("config from data repo", "commit", head, "members", len(cfg.Members), "runtimes", len(cfg.Runtimes), "coordinators", len(cfg.AgentList()))
		}
		return cfg, err
	}
	if dir := os.Getenv("DS_CONFIG_DIR"); dir != "" {
		return config.Load(dir)
	}
	log.Warn("no DS_DATA_REPO or DS_CONFIG_DIR: empty config")
	return &config.Config{Limits: config.DefaultLimits()}, nil
}

// guardFromEnv reads the bill guard shown on the overview: DS_BUDGET like
// "500SEK" (the same value as budget in deploy.yaml), DS_BUDGET_SOFT_STOP
// (default half the budget). Unset: no guard shown.
func guardFromEnv() func() webapi.Guard {
	g, ok := parseBudget(os.Getenv("DS_BUDGET"))
	if !ok {
		return nil
	}
	g.SoftStop = g.Budget / 2
	if s := os.Getenv("DS_BUDGET_SOFT_STOP"); s != "" {
		if v, err := strconv.ParseFloat(s, 64); err == nil {
			g.SoftStop = v
		}
	}
	return func() webapi.Guard { return g }
}

func parseBudget(s string) (webapi.Guard, bool) {
	s = strings.TrimSpace(s)
	i := strings.IndexFunc(s, func(r rune) bool { return (r < '0' || r > '9') && r != '.' })
	if i <= 0 {
		return webapi.Guard{}, false
	}
	v, err := strconv.ParseFloat(s[:i], 64)
	if err != nil || v <= 0 {
		return webapi.Guard{}, false
	}
	return webapi.Guard{Currency: strings.ToUpper(strings.TrimSpace(s[i:])), Budget: v, HardStop: v}, true
}

// authProviders parses DS_AUTH_PROVIDERS, split on commas, semicolons or
// spaces (gcloud --set-env-vars treats commas as its own separator). Only
// providers the web app knows pass; empty means Google only.
func authProviders(s string) []string {
	var out []string
	for _, p := range strings.FieldsFunc(s, func(r rune) bool { return r == ',' || r == ';' || r == ' ' }) {
		p = strings.ToLower(strings.TrimSpace(p))
		if (p == "google" || p == "github") && !slices.Contains(out, p) {
			out = append(out, p)
		}
	}
	if len(out) == 0 {
		out = []string{"google"}
	}
	return out
}

// saveCoordinator appends a self-registered coordinator to the data repo's
// config/coordinators.yaml, keeping the file's comments and order.
func saveCoordinator(ctx context.Context, remote gitstore.Remote, a config.Agent) error {
	return appendConfig(ctx, remote, "config/coordinators.yaml", "coordinators", []config.Agent{a},
		"# Coordinators register themselves when they first connect.\n",
		"config: coordinator "+a.ID+" registered ("+a.Project+", "+a.Runtime+")")
}

// saveProject appends a project created by a coordinator's register to the
// data repo's config/projects.yaml.
func saveProject(ctx context.Context, remote gitstore.Remote, p backlog.Project) error {
	return appendConfig(ctx, remote, "config/projects.yaml", "projects", []backlog.Project{p},
		"# Projects (spec §2.4). The first id prefix is the default for new items.\n",
		"config: project "+p.ID+" created by a coordinator registering")
}

// appendConfig appends YAML list entries under listKey in a data repo config
// file, keeping the file's comments and order. Retries when the repo moves.
func appendConfig(ctx context.Context, remote gitstore.Remote, path, listKey string, entries any, header, msg string) error {
	entry, err := yaml.Marshal(entries)
	if err != nil {
		return err
	}
	block := "  " + strings.ReplaceAll(strings.TrimRight(string(entry), "\n"), "\n", "\n  ") + "\n"
	for try := 0; try < 3; try++ {
		head, err := remote.Head(ctx)
		if err != nil {
			return err
		}
		old, blob, err := remote.ReadFile(ctx, head, path)
		if errors.Is(err, gitstore.ErrNotFound) {
			old, err = []byte(header+listKey+":\n"), nil
		}
		if err != nil {
			return err
		}
		body := string(old)
		if !strings.HasSuffix(body, "\n") {
			body += "\n"
		}
		if strings.Contains(body, listKey+": []") {
			body = strings.Replace(body, listKey+": []", listKey+":", 1)
		}
		_, err = remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: msg,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace",
			Files: []gitstore.FileChange{{Path: path, Content: []byte(body + block), BaseBlob: blob}}})
		if err == nil {
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errors.New("data repo kept moving; " + path + " not saved")
}

// pruneUnknownCoordinators drops live state left by coordinators that are no
// longer in the config (old test entries; the owner approved removing them,
// 2026-12-15): their state, wake tasks, inbox, deliveries, last-seen times
// and the events they caused. Skipped when the config names no coordinators,
// so a missing file can't wipe real state.
func pruneUnknownCoordinators(st *store.Store, cfg *config.Config, log *slog.Logger) {
	known := map[string]bool{}
	for _, a := range cfg.AgentList() {
		known[a.ID] = true
	}
	if len(known) == 0 {
		return
	}
	isMember := func(id string) bool { _, ok := cfg.Member(id); return ok }
	gone := map[string]bool{}
	_ = st.Update(func(s *store.State) error {
		for id := range s.Agents {
			if !known[id] {
				gone[id] = true
				delete(s.Agents, id)
			}
		}
		for id := range s.WakeTasks {
			if !known[id] {
				gone[id] = true
				delete(s.WakeTasks, id)
			}
		}
		for id := range s.Inbox {
			if !known[id] {
				gone[id] = true
				delete(s.Inbox, id)
			}
		}
		for w, d := range s.Deliveries {
			if !known[d.Agent] {
				gone[d.Agent] = true
				delete(s.Deliveries, w)
			}
		}
		for k := range s.Seen {
			if id, ok := strings.CutPrefix(k, "coordinator:"); ok && !known[id] {
				delete(s.Seen, k)
			}
		}
		for id, e := range s.Events {
			var keep []string
			for _, t := range e.Targets {
				if known[t] || isMember(t) {
					keep = append(keep, t)
				}
			}
			e.Targets = keep
			if gone[e.Actor] || (e.Origin == "coordinator" && !known[e.Actor]) || (len(keep) == 0 && !isMember(e.Actor)) {
				delete(s.Events, id)
			}
		}
		return nil
	})
	if len(gone) > 0 {
		ids := make([]string, 0, len(gone))
		for id := range gone {
			ids = append(ids, id)
		}
		slices.Sort(ids)
		log.Info("removed state of coordinators no longer in config", "coordinators", ids)
	}
}

// pruneFirestoreCoordinators deletes coordinators/{id} docs (chat counters)
// of ids that are no longer in the config.
func pruneFirestoreCoordinators(fs *firestore.Client, cfg *config.Config, log *slog.Logger) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	refs, err := fs.Collection("coordinators").DocumentRefs(ctx).GetAll()
	if err != nil {
		log.Warn("prune coordinators: list", "err", err)
		return
	}
	for _, r := range refs {
		if _, ok := cfg.Agent(r.ID); !ok {
			if n, renamed := cfg.RenamedTo(r.ID); renamed {
				// Keep a renamed coordinator's doc under its new id.
				if snap, err := r.Get(ctx); err == nil {
					if _, err := fs.Collection("coordinators").Doc(n.ID).Create(ctx, snap.Data()); err != nil && status.Code(err) != codes.AlreadyExists {
						log.Warn("prune coordinators: move renamed", "from", r.ID, "to", n.ID, "err", err)
						continue
					}
				}
			}
			if _, err := r.Delete(ctx); err != nil {
				log.Warn("prune coordinators: delete", "id", r.ID, "err", err)
				continue
			}
			log.Info("removed coordinator doc no longer in config", "id", r.ID)
		}
	}
}

// moveRenamedCoordinators moves the live state kept under a coordinator's
// former ids (config aliases) to its current id, before the prune would drop
// it as unknown.
func moveRenamedCoordinators(st *store.Store, cfg *config.Config, log *slog.Logger) {
	to := map[string]string{}
	for _, a := range cfg.AgentList() {
		for _, old := range a.Aliases {
			to[old] = a.ID
		}
	}
	if len(to) == 0 {
		return
	}
	moved := map[string]bool{}
	_ = st.Update(func(s *store.State) error {
		for old, id := range to {
			if v, ok := s.Agents[old]; ok {
				if s.Agents[id] == nil {
					s.Agents[id] = v
				}
				delete(s.Agents, old)
				moved[old] = true
			}
			if v, ok := s.WakeTasks[old]; ok {
				if _, have := s.WakeTasks[id]; !have {
					s.WakeTasks[id] = v
				}
				delete(s.WakeTasks, old)
				moved[old] = true
			}
			if v, ok := s.Inbox[old]; ok {
				if s.Inbox[id] == nil {
					s.Inbox[id] = v
				} else {
					for k, e := range v {
						s.Inbox[id][k] = e
					}
				}
				delete(s.Inbox, old)
				moved[old] = true
			}
			if t, ok := s.Seen["coordinator:"+old]; ok {
				if t.After(s.Seen["coordinator:"+id]) {
					s.Seen["coordinator:"+id] = t
				}
				delete(s.Seen, "coordinator:"+old)
			}
		}
		for _, d := range s.Deliveries {
			if id, ok := to[d.Agent]; ok {
				d.Agent = id
			}
		}
		for _, e := range s.Events {
			if id, ok := to[e.Actor]; ok {
				e.Actor = id
			}
			for i, t := range e.Targets {
				if id, ok := to[t]; ok {
					e.Targets[i] = id
				}
			}
		}
		return nil
	})
	for old := range moved {
		log.Info("moved state of renamed coordinator", "from", old, "to", to[old])
	}
}

// saveSubscriptions sets one coordinator's subscriptions in the data repo's
// config/coordinators.yaml, leaving the rest of the file as it is.
func saveSubscriptions(ctx context.Context, remote gitstore.Remote, id string, subs []string) error {
	const path = "config/coordinators.yaml"
	for try := 0; try < 3; try++ {
		head, err := remote.Head(ctx)
		if err != nil {
			return err
		}
		old, blob, err := remote.ReadFile(ctx, head, path)
		if err != nil {
			return err
		}
		body, err := setSubscriptionsYAML(old, id, subs)
		if err != nil {
			return err
		}
		msg := "config: coordinator " + id + " subscriptions: " + strings.Join(subs, ", ")
		if len(subs) == 0 {
			msg = "config: coordinator " + id + " subscriptions cleared"
		}
		_, err = remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: msg,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace",
			Files: []gitstore.FileChange{{Path: path, Content: body, BaseBlob: blob}}})
		if err == nil {
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errors.New("data repo kept moving; subscriptions not saved")
}

// setSubscriptionsYAML rewrites the subscriptions of coordinator id in a
// coordinators.yaml document (an empty list removes the key).
func setSubscriptionsYAML(src []byte, id string, subs []string) ([]byte, error) {
	var doc yaml.Node
	if err := yaml.Unmarshal(src, &doc); err != nil {
		return nil, err
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return nil, errors.New("coordinators.yaml: not a mapping")
	}
	root := doc.Content[0]
	var list *yaml.Node
	for i := 0; i+1 < len(root.Content); i += 2 {
		if root.Content[i].Value == "coordinators" {
			list = root.Content[i+1]
		}
	}
	if list == nil || list.Kind != yaml.SequenceNode {
		return nil, errors.New("coordinators.yaml: no coordinators list")
	}
	for _, item := range list.Content {
		if item.Kind != yaml.MappingNode {
			continue
		}
		match, at := false, -1
		for i := 0; i+1 < len(item.Content); i += 2 {
			switch item.Content[i].Value {
			case "id":
				match = item.Content[i+1].Value == id
			case "subscriptions":
				at = i
			}
		}
		if !match {
			continue
		}
		val := &yaml.Node{Kind: yaml.SequenceNode, Tag: "!!seq", Style: yaml.FlowStyle}
		for _, s := range subs {
			val.Content = append(val.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: s})
		}
		switch {
		case at >= 0 && len(subs) == 0:
			item.Content = append(item.Content[:at], item.Content[at+2:]...)
		case at >= 0:
			item.Content[at+1] = val
		case len(subs) > 0:
			item.Content = append(item.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: "subscriptions"}, val)
		}
		var b bytes.Buffer
		enc := yaml.NewEncoder(&b)
		enc.SetIndent(2)
		if err := enc.Encode(&doc); err != nil {
			return nil, err
		}
		return b.Bytes(), nil
	}
	return nil, fmt.Errorf("coordinator %s is not in coordinators.yaml", id)
}

// ensureProjectChannels gives every project in the data repo its main chat
// channel (spec §2.11), at start-up, in the background.
func ensureProjectChannels(cs *chat.Service, bl *backlog.Service, log *slog.Logger) {
	if log == nil {
		log = slog.Default()
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	ps, err := bl.Projects(ctx)
	if err != nil {
		log.Warn("chat: project channels", "err", err)
		return
	}
	for _, p := range ps {
		if err := cs.EnsureProjectChannel(ctx, p.ID); err != nil {
			log.Warn("chat: project channel", "project", p.ID, "err", err)
		}
	}
}
