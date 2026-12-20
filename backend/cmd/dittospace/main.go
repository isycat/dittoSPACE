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
//	DS_UPDATE_GCS   bucket/prefix/ of companion releases (latest.json there);
//	                with update_key in the secrets file it turns on
//	                /companion/update (unset: no self-update)
//	PORT            listen port (default 8080; Cloud Run sets it)
package main

import (
	"context"
	"crypto/rsa"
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
	"sync"
	"syscall"
	"time"

	"cloud.google.com/go/firestore"
	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/admin"
	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/chat"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/configapi"
	"github.com/isycat/dittoSPACE/backend/internal/ghevent"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/images"
	"github.com/isycat/dittoSPACE/backend/internal/indexsync"
	"github.com/isycat/dittoSPACE/backend/internal/items"
	"github.com/isycat/dittoSPACE/backend/internal/killswitch"
	"github.com/isycat/dittoSPACE/backend/internal/lawbook"
	"github.com/isycat/dittoSPACE/backend/internal/mcpserver"
	"github.com/isycat/dittoSPACE/backend/internal/pairing"
	"github.com/isycat/dittoSPACE/backend/internal/profile"
	"github.com/isycat/dittoSPACE/backend/internal/seen"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/updates"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/webapi"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
	"github.com/isycat/dittoSPACE/backend/internal/wiki"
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
	var eventsAppID int64
	var eventsAppKeyPEM string
	var eventsHookSecret string
	var updateKey string
	var keys *authz.Keys
	if f := os.Getenv("DS_SECRETS_FILE"); f != "" {
		var sec struct {
			OwnerKey         string `yaml:"owner_key"`
			SigningKeyPEM    string `yaml:"signing_key_pem"`
			DataAppID        int64  `yaml:"data_app_id"`
			DataAppKeyPEM    string `yaml:"data_app_key_pem"`
			DataHookSecret   string `yaml:"data_webhook_secret"`
			EventsAppID      int64  `yaml:"events_app_id"`
			EventsAppKeyPEM  string `yaml:"events_app_key_pem"`
			EventsHookSecret string `yaml:"events_webhook_secret"`
			UpdateKey        string `yaml:"update_key"` // base64 ed25519 seed signing companion releases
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
		eventsAppID, eventsAppKeyPEM = sec.EventsAppID, sec.EventsAppKeyPEM
		eventsHookSecret = sec.EventsHookSecret
		updateKey = sec.UpdateKey
	}
	if s := os.Getenv("DS_EVENTS_APP_ID"); s != "" {
		id, err := strconv.ParseInt(s, 10, 64)
		if err != nil {
			return fmt.Errorf("DS_EVENTS_APP_ID: %w", err)
		}
		eventsAppID = id
	}
	if s := os.Getenv("DS_EVENTS_WEBHOOK_SECRET"); s != "" {
		eventsHookSecret = s
	}
	var eventsAppKey *rsa.PrivateKey
	if eventsAppKeyPEM != "" {
		var err error
		if eventsAppKey, err = gitstore.ParseAppKey([]byte(eventsAppKeyPEM)); err != nil {
			return fmt.Errorf("events_app_key_pem: %w", err)
		}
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
	if fs != nil && (len(cfg.Members) > 0 || len(cfg.AgentList()) > 0) {
		syncPeopleDoc(fs, cfg, st, log)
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
	var upd *updates.Server
	if g := os.Getenv("DS_UPDATE_GCS"); g != "" && updateKey != "" {
		b, err := store.ParseGCS(g)
		if err != nil {
			return err
		}
		k, err := updates.ParseKey(updateKey)
		if err != nil {
			return err
		}
		upd = &updates.Server{Bucket: b, Prefix: b.Object, Key: k, Log: log}
	}
	var chatSvc *chat.Service
	// Claude routine fire tokens live only in Secret Manager (DS_WAKE_SECRET =
	// projects/<p>/secrets/<name>), never in the state store.
	var wakeSecrets wake.Secrets
	if sec := os.Getenv("DS_WAKE_SECRET"); sec != "" {
		hc, err := google.DefaultClient(context.Background(), "https://www.googleapis.com/auth/cloud-platform")
		if err != nil {
			return err
		}
		wakeSecrets = &wake.SecretManager{Secret: sec, HTTP: hc}
	} else if os.Getenv("DS_CONFIG_DIR") != "" {
		wakeSecrets = &wake.MemSecrets{} // local runs
	}
	var imgStore images.Store = images.NewMemStore()
	if b := strings.TrimSpace(os.Getenv("DS_IMAGE_BUCKET")); b != "" {
		imgStore = &images.GCSStore{Bucket: b}
	} else if g := strings.TrimSpace(os.Getenv("DS_STATE_GCS")); g != "" {
		if b, _, ok := strings.Cut(g, "/"); ok && b != "" {
			imgStore = &images.GCSStore{Bucket: b}
		}
	}
	imgSvc := &images.Service{Store: imgStore}
	var h http.Handler = NewHandler(Options{Updates: upd, Base: base, OwnerKey: owner, Config: cfg, Keys: keys, Store: st, Firestore: fs,
		Items: items.NewMemory(), Firer: wake.HTTPFirer{}, WakeSecrets: wakeSecrets, Log: log, DataRepo: data, DataRepoName: os.Getenv("DS_DATA_REPO"), DataAppID: dataAppID, DataHookSecret: dataHookSecret,
		EventsAppID: eventsAppID, EventsAppKey: eventsAppKey, EventsHookSecret: eventsHookSecret,
		Verifier: ver, Guard: guardFromEnv(fs, log), Signer: signer,
		ChatIndex: chatIndex, Images: imgSvc, ChatReady: func(c *chat.Service) { chatSvc = c }})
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
	RawJSON        bool // MCP results as JSON (tests)
	Base, OwnerKey string
	Config         *config.Config
	Keys           *authz.Keys
	Store          *store.Store
	Items          items.Store
	Firer          wake.Firer
	WakeSecrets    wake.Secrets        // fire tokens (Secret Manager); nil: wake tasks refused
	Firestore      *firestore.Client   // nil: chat off
	DataRepo         *gitstore.Writer    // nil: proof items only; set: the backlog tools (internal/backlog)
	DataRepoName     string              // owner/name of the data repo (for Settings > GitHub status)
	DataAppID        int64               // data App id (disambiguates unified /github/webhook)
	DataHookSecret   string              // data App webhook secret; empty: outside pushes seen on cold start / Resync only
	EventsAppID      int64               // dittospace-events App id for project repos (spec §7, DS-12)
	EventsAppKey     *rsa.PrivateKey     // dittospace-events App private key
	EventsHookSecret string              // dittospace-events webhook secret
	Verifier       *webapp.Verifier    // session cookie check for the web API; nil: no web API
	Guard          func() webapi.Guard // bill guard for /api/overview; nil: not shown
	Signer         pairing.Signer      // Firebase custom tokens for companion pairing; nil: no pairing routes
	ChatIndex      chat.Blob           // search/index.bin; nil: chat search off
	Images         *images.Service     // /api/images, /img/{id}, MCP image_*; nil: memory store
	ChatReady      func(*chat.Service) // called once with the chat service (start-up and shutdown flushes)
	Updates        *updates.Server     // companion releases; nil: no /companion/update
	Log            *slog.Logger
	Now            func() time.Time
}

// NewHandler wires every route. Exported shape kept small so tests can use it.
func NewHandler(o Options) http.Handler {
	sn := &seen.Tracker{Store: o.Store, Now: o.Now}
	var laws *lawbook.Book
	if o.DataRepo != nil && o.DataRepo.Remote != nil {
		laws = &lawbook.Book{Remote: o.DataRepo.Remote, Now: o.Now}
		if o.Keys != nil {
			laws.Key = o.Keys.Sign // versions saved on the website are signed; nothing else is served
		}
	}
	az := &authz.Server{Base: o.Base, Keys: o.Keys, Store: o.Store, Config: o.Config, OwnerKey: o.OwnerKey, Log: o.Log, Now: o.Now}
	az.Seen = sn
	if v := o.Verifier; v != nil {
		az.Member = func(r *http.Request) (string, string, error) {
			m, err := v.Member(r)
			return m.ID, m.Role, err
		}
	}
	wd := &wake.Dispatcher{Store: o.Store, Config: o.Config, Keys: o.Keys, Secrets: o.WakeSecrets, Firer: o.Firer, Log: o.Log, Now: o.Now}
	if ids, err := wd.PurgeRuntimeWakeTasks(context.Background()); err != nil {
		slog.Error("purge retired relay tasks", "err", err)
	} else if len(ids) > 0 {
		slog.Info("purged retired relay tasks", "runtimes", ids)
	}

	var cs *chat.Service
	if o.Firestore != nil {
		dir := chat.DirectoryFrom(o.Config)
		dir.NameOf = func(id string) string { return profile.DisplayName(o.Config, o.Store, id) }
		dir.Follows = func(agent, project string) bool {
			a, ok := o.Config.Agent(agent)
			return ok && a.Enabled && mcpserver.Receives(o.Config, wd.IsJoined, a, project)
		}
		dir.Followers = func(project string) []string {
			var out []string
			for _, a := range o.Config.AgentList() {
				if a.Enabled && mcpserver.Receives(o.Config, wd.IsJoined, a, project) {
					out = append(out, a.ID)
				}
			}
			return out
		}
		cs = &chat.Service{FS: o.Firestore, Dir: dir, Waker: wd, Agents: chat.StoreAgents{Store: o.Store}, Log: o.Log, Now: o.Now}
		cs.OnJoin = func(agent, project string, joined bool) error {
			if err := wd.SetJoined(agent, project, joined); err != nil {
				return err
			}
			if changed := o.Config.SetSubscription(agent, project, joined); changed && o.DataRepo != nil {
				if err := setCoordinatorSubscription(context.Background(), o.DataRepo.Remote, agent, project, joined); err != nil {
					slog.Warn("chat: sync coordinator subscription", "coordinator", agent, "project", project, "joined", joined, "err", err)
				}
			}
			return nil
		}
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
		bl = backlog.New(o.DataRepo, mcpserver.ConfigDirectory{Config: o.Config, Active: wd.IsJoined}, mcpserver.WakeEmitter{Wake: wd})
		wd.ClaudeProjectName = func(project string) string {
			if ps, err := bl.Projects(context.Background()); err == nil {
				if p, ok := backlog.ResolveProject(ps, project); ok && p.Name != "" {
					return p.Name
				}
			}
			return project
		}
		if o.Store != nil {
			bl.Claims = storeClaims{o.Store}
		}
		if cs != nil {
			// Every project has its main channel, linked by channel.project (owner 16:09).
			go ensureProjectChannels(cs, bl, o.Log)
		}
	}
	var wk *wiki.Service
	if o.DataRepo != nil {
		wk = newWiki(o.DataRepo.Remote, bl, o.Config, wd, o.Base, o.Log)
	}
	var dataPushHook http.Handler
	dataBranch := getenv("DS_DATA_BRANCH", "main")
	if bl != nil && o.DataHookSecret != "" {
		dataPushHook = &gitstore.PushHook{Secret: []byte(o.DataHookSecret), Branch: dataBranch,
			OnPush: func(ctx context.Context, ref, before, after string) {
				if sy, ok := o.DataRepo.Index.(*indexsync.Sync); ok {
					if err := sy.HandlePush(ctx, indexsync.PushEvent{Ref: ref, Before: before, After: after}); err != nil {
						slog.Error("data repo push: index", "err", err)
					}
				}
				if h, _ := bl.Head(ctx); h != after {
					bl.Reload()
				}
				if wk != nil {
					wk.Reload()
				}
			}}
	}
	ghSvc := &ghevent.Service{
		Backlog:          bl,
		Config:           o.Config,
		Wake:             wd,
		PublicURL:        o.Base,
		Log:              o.Log,
		Now:              o.Now,
		DataRepo:         o.DataRepoName,
		DataBranch:       dataBranch,
		DataAppID:        o.DataAppID,
		DataHookSecret:   []byte(o.DataHookSecret),
		DataPushHook:     dataPushHook,
		EventsAppID:      o.EventsAppID,
		EventsAppKey:     o.EventsAppKey,
		EventsHookSecret: []byte(o.EventsHookSecret),
		ProjectTargets: func(project string, includeSubscribers bool) []string {
			var out []string
			for _, a := range o.Config.AgentList() {
				if !a.Enabled {
					continue
				}
				if includeSubscribers {
					if mcpserver.Receives(o.Config, wd.IsJoined, a, project) {
						out = append(out, a.ID)
					}
				} else if mcpserver.Receives(o.Config, wd.IsJoined, a, project) {
					out = append(out, a.ID)
				}
			}
			return out
		},
		PRTargets: func(project string) []string {
			var out []string
			for _, a := range o.Config.AgentList() {
				if !a.Enabled || !strings.EqualFold(strings.TrimSpace(a.PREvents), "dittospace") {
					continue
				}
				if mcpserver.Receives(o.Config, wd.IsJoined, a, project) {
					out = append(out, a.ID)
				}
			}
			return out
		},
		OnDataResync: func(ctx context.Context) error {
			if bl != nil {
				bl.Reload()
			}
			if wk != nil {
				wk.Reload()
			}
			if o.DataRepo != nil {
				if sy, ok := o.DataRepo.Index.(*indexsync.Sync); ok {
					return sy.ColdStart(ctx)
				}
			}
			return nil
		},
	}
	var cancelMirrored func(context.Context, []string)
	deregisterCoord := func(ctx context.Context, id, reason string) (wake.DeregisterResult, error) {
		a, ok := o.Config.Agent(id)
		if !ok {
			return wake.DeregisterResult{}, errors.New("unknown coordinator " + id)
		}
		if o.DataRepo != nil {
			if err := removeCoordinator(ctx, o.DataRepo.Remote, id, reason); err != nil {
				return wake.DeregisterResult{}, err
			}
		}
		o.Config.RemoveAgent(id)
		res, err := wd.Deregister(ctx, id)
		if err != nil {
			slog.Warn("deregister: store cleanup", "coordinator", id, "err", err)
		}
		if bl != nil {
			for _, k := range bl.ReleaseAll(id) {
				if !slices.Contains(res.ReleasedClaims, k) {
					res.ReleasedClaims = append(res.ReleasedClaims, k)
				}
			}
			slices.Sort(res.ReleasedClaims)
		}
		bgCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		go func() {
			defer cancel()
			if cs != nil {
				cs.RemoveCoordinator(bgCtx, id)
			}
			if cancelMirrored != nil && len(res.CancelledDeliveries) > 0 {
				cancelMirrored(bgCtx, res.CancelledDeliveries)
			}
			if o.Firestore != nil {
				syncPeopleDoc(o.Firestore, o.Config, o.Store, o.Log)
			}
		}()
		slog.Info("coordinator deregistered", "coordinator", id, "project", a.Project, "runtime", a.Runtime,
			"released_claims", len(res.ReleasedClaims), "left_projects", len(res.LeftProjects), "reason", reason)
		return res, nil
	}
	webAPI := func(mux *http.ServeMux) {
		if wk != nil && o.Verifier != nil {
			(&wiki.API{S: wk, Who: func(r *http.Request) (gitstore.Actor, bool) {
				m, ok := webapp.MemberFrom(r.Context())
				return gitstore.Actor{ID: m.ID}, ok
			}}).Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 300}).Wrap(o.Verifier.Require(h)) })
		}
		if bl != nil && o.Verifier != nil {
			api := &backlog.API{
				S: bl,
				Who: func(r *http.Request) (gitstore.Actor, bool) {
					m, ok := webapp.MemberFrom(r.Context())
					return gitstore.Actor{ID: m.ID}, ok
				},
				IsOwner: func(r *http.Request) bool {
					m, ok := webapp.MemberFrom(r.Context())
					return ok && m.Role == "owner"
				},
				CreateProject: func(ctx context.Context, p backlog.Project) error {
					if err := saveProject(ctx, o.DataRepo.Remote, p); err != nil {
						return err
					}
					bl.Reload()
					if cs != nil {
						if err := cs.EnsureProjectChannel(ctx, p.ID); err != nil {
							slog.Warn("chat: project channel", "project", p.ID, "err", err)
						}
					}
					return nil
				},
			}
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
			wa := &webapi.API{Config: o.Config, Store: o.Store, Wake: wd, Guard: o.Guard, Seen: sn, Now: o.Now,
				DeleteCoordinator: func(ctx context.Context, id string) (wake.DeregisterResult, error) {
					return deregisterCoord(ctx, id, "removed from the web")
				}}
			if bl != nil {
				wa.Items = bl
			}
			wa.Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 300}).Wrap(o.Verifier.Require(h)) })
		}
		if o.Verifier != nil && laws != nil {
			// The lawbook: every member reads it, only the owner's own web session writes it.
			laws.Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 60}).Wrap(o.Verifier.Require(h)) })
		}
		if o.Verifier != nil && o.DataRepo != nil {
			// Members and runtimes from the web (owner). The config is copied into sign-in, chat and
			// wake routing at startup, so a change restarts the server to load it everywhere.
			(&configapi.API{Remote: o.DataRepo.Remote, Config: o.Config, Restart: selfRestart(o.Log)}).
				Register(mux, func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 30}).Wrap(o.Verifier.Require(h)) })
		}
		if o.Verifier != nil {
			ghSvc.RegisterWeb(mux,
				func(h http.Handler) http.Handler { return (&admin.Limiter{PerMinute: 60}).Wrap(o.Verifier.Require(h)) },
				func(r *http.Request) bool { m, ok := webapp.MemberFrom(r.Context()); return ok && m.Role == "owner" },
			)
		}
	}

	public := http.NewServeMux()
	az.Register(public)
	(&admin.Admin{OwnerKey: o.OwnerKey, Auth: az, Wake: wd, Store: o.Store}).Register(public)
	if cs != nil {
		public.Handle("POST /admin/announce", adminAnnounce(o.OwnerKey, o.Config, cs))
	}

	mux := http.NewServeMux()
	webAPI(mux)
	if o.Firestore != nil && o.Verifier != nil && o.Signer != nil {
		ps := &pairing.Service{Store: pairing.FirestoreStore{FS: o.Firestore}, Signer: o.Signer, Sessions: o.Verifier,
			IDTokens: &webapp.Verifier{Project: o.Verifier.Project, KeysURL: webapp.IDTokenKeysURL}, Config: o.Config, State: o.Store, Seen: sn, Log: o.Log, Now: o.Now, TakeCode: az.TakeCode}
		wd.Mirror = ps.Mirror
		cancelMirrored = ps.CancelDeliveries
		if cs != nil {
			// @all-runtimes: a runtime with no coordinator for the project gets
			// a new Codex thread / Antigravity conversation via its PC.
			cs.Spawn = func(ctx context.Context, r chat.SpawnRequest) (string, error) {
				rt, ok := o.Config.Runtime(r.Runtime)
				if !ok {
					return "", fmt.Errorf("unknown runtime %q", r.Runtime)
				}
				if rt.Kind == "claude" {
					// A new cloud session through the runtime's own relay routine (2402f3c).
					res, err := wd.FireRuntime(ctx, r.Runtime, wake.NewSessionText(chat.SpawnPrompt(r)))
					if err != nil {
						return "", err
					}
					return res.SessionID, nil
				}
				kind := map[string]string{"codex-local": "codex", "codex": "codex", "antigravity": "antigravity"}[rt.Kind]
				name := r.Project
				if bl != nil {
					if projs, err := bl.Projects(ctx); err == nil {
						if p, ok := backlog.ResolveProject(projs, r.Project); ok && p.Name != "" {
							name = p.Name
						}
					}
				}
				return ps.StartThread(ctx, r.Runtime, kind, name, name+" coordinator", chat.SpawnPrompt(r))
			}
		}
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
		// Per-wake unread/error diagnostics stay in logs and the Coordinators / Deliveries
		// screens instead of popping up desktop notification cards.
		ps.Actions.Resume = func(_ context.Context, id string) error { wd.Resume(id); return nil }
		if laws != nil {
			laws.OnTamper = func(ctx context.Context, msg string) {
				toPC(ctx, chat.PCNotice{Kind: "lawbook_rejected", Title: "Lawbook changed outside the website", Link: "/lawbook", Body: msg})
			}
		}
		if o.Updates != nil {
			// After release.sh publish: tell every paired PC to update now
			// (pushed, so the companion never polls).
			public.Handle("POST /admin/companion-release", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if !authz.CheckOwnerKey(o.OwnerKey, r.Header.Get("X-DS-Owner-Key")) {
					http.Error(w, "owner key required", http.StatusUnauthorized)
					return
				}
				o.Updates.Forget()
				n, err := ps.ControlAll(r.Context(), "update")
				if err != nil {
					http.Error(w, "unavailable", http.StatusServiceUnavailable)
					return
				}
				w.Header().Set("Content-Type", "application/json")
				fmt.Fprintf(w, "{\"devices\":%d}\n", n)
			}))
		}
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
	// GitHub webhooks (spec §7, DS-12): /github/webhook dispatches both dittospace-data
	// and dittospace-events by app id/signature; /github/events handles project events directly.
	hookLim := (&admin.Limiter{PerMinute: 120}).Wrap
	mux.Handle("POST /github/webhook", hookLim(http.HandlerFunc(ghSvc.Webhook)))
	mux.Handle("POST /github/events", hookLim(http.HandlerFunc(ghSvc.EventsWebhook)))
	imgSvc := o.Images
	if imgSvc == nil {
		imgSvc = &images.Service{Store: images.NewMemStore(), Now: o.Now}
	}
	mcpDeps := &mcpserver.Deps{Version: version, Config: o.Config, Store: o.Store, Items: o.Items, Wake: wd, Auth: az, Chat: cs, Backlog: bl, Wiki: wk, Images: imgSvc,
		PublicServer: !isLocal(o.Base), Seen: sn, PublicURL: o.Base, RawJSON: o.RawJSON}
	if laws != nil {
		mcpDeps.Laws = laws.Text
	}
	if o.DataRepo != nil {
		mcpDeps.SaveCoordinator = func(ctx context.Context, a config.Agent) error {
			err := saveCoordinator(ctx, o.DataRepo.Remote, a)
			if o.Firestore != nil {
				go syncPeopleDoc(o.Firestore, o.Config, o.Store, o.Log)
			}
			return err
		}
	}
	mcpDeps.DeregisterCoordinator = func(ctx context.Context, id string) (wake.DeregisterResult, error) {
		return deregisterCoord(ctx, id, "deregistered")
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
		mcpDeps.SharedProject = func(ctx context.Context, id string) bool {
			ps, err := bl.Projects(ctx)
			if err != nil {
				return false
			}
			p, ok := backlog.ResolveProject(ps, id)
			return ok && p.Shared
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
			mux.Handle("/mcp/"+rt.ID, mcpserver.HandlerForRuntime(mcpDeps, az.ResourceMetadataURL()+"/mcp/"+rt.ID, rt.ID))
		}
	}
	if cs != nil && o.Verifier != nil {
		v := o.Verifier
		(&chat.HTTP{Chat: cs, Log: o.Log, Auth: func(r *http.Request) (string, error) {
			m, err := v.Member(r)
			return m.ID, err
		}}).Register(mux)
	}
	// Private images (spec §8, DS-14): accessible to signed-in web members OR valid MCP bearer tokens.
	(&images.API{Svc: imgSvc, Auth: func(r *http.Request) (string, error) {
		if o.Verifier != nil {
			if m, err := o.Verifier.Member(r); err == nil && m.ID != "" {
				return m.ID, nil
			}
		}
		if h := r.Header.Get("Authorization"); strings.HasPrefix(h, "Bearer ") {
			tok := strings.TrimSpace(strings.TrimPrefix(h, "Bearer "))
			if ti, err := az.Verify(r.Context(), tok, r); err == nil {
				if id, ok := authz.IdentityFrom(ti); ok && id.Runtime != "" {
					return "runtime:" + id.Runtime, nil
				}
			}
		}
		return "", errors.New("unauthorized")
	}}).Register(mux, (&admin.Limiter{PerMinute: 120}).Wrap)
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
		cfg := map[string]string{"project_id": pid, "api_key": key, "database": getenv("DS_FIRESTORE_DB", "dittospace")}
		if o.Updates != nil {
			cfg["update_key"] = o.Updates.PublicKey() // the companion pins it on first sight
		}
		_ = json.NewEncoder(w).Encode(cfg)
	})))
	if o.Updates != nil {
		o.Updates.Register(mux, (&admin.Limiter{PerMinute: 30}).Wrap)
	}
	// Not /healthz: Google's front end intercepts that path on Cloud Run.
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte("ok\n")) })
	// Unauthenticated endpoints get a per-IP limit (spec §10).
	mux.Handle("/", (&admin.Limiter{PerMinute: 60}).Wrap(public))
	// Timers for held and unread wakes can be lost to a restart or to Cloud
	// Run's CPU throttling between requests: catch up at start and while a
	// request runs (Sweep runs at most every few seconds).
	go wd.Sweep()
	h := noStore404(mux)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		go wd.Sweep()
		h.ServeHTTP(w, r)
	})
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
	if err := cs.EnsureGeneralChannel(ctx); err != nil {
		log.Warn("chat: ensure #general", "err", err)
	}
	if err := cs.EnsureRuntimeChannels(ctx); err != nil {
		log.Warn("chat: ensure runtime channels", "err", err)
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
	w := &gitstore.Writer{Remote: gitstore.NewAsyncRemote(remote, log)}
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
// (default half the budget). When fs is set, it also reads the latest monthly
// spend written to Firestore sys/spend by the killswitch service (cached 5 min).
// Unset: no guard shown.
func guardFromEnv(fs *firestore.Client, log *slog.Logger) func() webapi.Guard {
	base, ok := parseBudget(os.Getenv("DS_BUDGET"))
	if !ok {
		return nil
	}
	base.SoftStop = base.Budget / 2
	if s := os.Getenv("DS_BUDGET_SOFT_STOP"); s != "" {
		if v, err := strconv.ParseFloat(s, 64); err == nil {
			base.SoftStop = v
		}
	}
	if fs == nil {
		return func() webapi.Guard { return base }
	}
	var mu sync.Mutex
	var cached webapi.Guard = base
	var fetchedAt time.Time
	return func() webapi.Guard {
		mu.Lock()
		defer mu.Unlock()
		if !fetchedAt.IsZero() && time.Since(fetchedAt) < 5*time.Minute {
			return cached
		}
		g := base
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		snap, err := fs.Collection("sys").Doc("spend").Get(ctx)
		if err == nil {
			var doc struct {
				CostAmount   float64   `firestore:"cost_amount"`
				BudgetAmount float64   `firestore:"budget_amount"`
				Currency     string    `firestore:"currency"`
				UpdatedAt    time.Time `firestore:"updated_at"`
			}
			if derr := snap.DataTo(&doc); derr == nil {
				v := doc.CostAmount
				g.Spent = &v
				if !doc.UpdatedAt.IsZero() {
					g.SpentAt = doc.UpdatedAt.UTC().Format(time.RFC3339)
				}
				if doc.Currency != "" && g.Currency == "" {
					g.Currency = doc.Currency
				}
			}
		} else if status.Code(err) != codes.NotFound && log != nil {
			log.Warn("guard: read sys/spend", "err", err)
		}
		cached = g
		fetchedAt = time.Now()
		return cached
	}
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

// selfRestart stops the server gracefully (SIGTERM: in-flight requests finish,
// chat is archived) a moment after the answer went out. Cloud Run starts a new
// instance on the next request, which reads the config from the data repo.
func selfRestart(log *slog.Logger) func() {
	var once sync.Once
	return func() {
		once.Do(func() {
			go func() {
				time.Sleep(time.Second)
				log.Info("restarting to load the changed config")
				_ = syscall.Kill(os.Getpid(), syscall.SIGTERM)
			}()
		})
	}
}

// saveCoordinator appends a self-registered coordinator to the data repo's
// config/coordinators.yaml, keeping the file's comments and order.
func saveCoordinator(ctx context.Context, remote gitstore.Remote, a config.Agent) error {
	return appendConfig(ctx, remote, "config/coordinators.yaml", "coordinators", []config.Agent{a},
		"# Coordinators register themselves when they first connect.\n",
		"config: coordinator "+a.ID+" registered ("+a.Project+", "+a.Runtime+")")
}

// removeCoordinator deletes coordinator id from the data repo's
// config/coordinators.yaml, keeping the file's comments and order.
func removeCoordinator(ctx context.Context, remote gitstore.Remote, id, reason string) error {
	const path = "config/coordinators.yaml"
	for try := 0; try < 3; try++ {
		head, err := remote.Head(ctx)
		if err != nil {
			return err
		}
		old, blob, err := remote.ReadFile(ctx, head, path)
		if errors.Is(err, gitstore.ErrNotFound) {
			return nil
		}
		if err != nil {
			return err
		}
		removed := false
		body, err := configapi.Edit(old, "coordinators", func(list *yaml.Node) error {
			for i, c := range list.Content {
				if yamlScalar(c, "id") == id {
					list.Content = append(list.Content[:i:i], list.Content[i+1:]...)
					removed = true
					return nil
				}
			}
			return nil
		})
		if err != nil {
			return err
		}
		if !removed {
			return nil
		}
		_, err = remote.Commit(ctx, gitstore.CommitRequest{
			Parent: head, Message: "config: coordinator " + id + " " + reason,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace",
			Files: []gitstore.FileChange{{Path: path, Content: body, BaseBlob: blob}},
		})
		if err == nil {
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errors.New("data repo kept moving; " + path + " not saved")
}

// setCoordinatorSubscription adds or removes project in coordinator id's
// subscriptions list in config/coordinators.yaml, keeping comments and order.
func setCoordinatorSubscription(ctx context.Context, remote gitstore.Remote, id, project string, on bool) error {
	const path = "config/coordinators.yaml"
	for try := 0; try < 3; try++ {
		head, err := remote.Head(ctx)
		if err != nil {
			return err
		}
		old, blob, err := remote.ReadFile(ctx, head, path)
		if errors.Is(err, gitstore.ErrNotFound) {
			return nil
		}
		if err != nil {
			return err
		}
		changed := false
		body, err := configapi.Edit(old, "coordinators", func(list *yaml.Node) error {
			for _, c := range list.Content {
				if yamlScalar(c, "id") != id || c.Kind != yaml.MappingNode {
					continue
				}
				idx := -1
				for i := 0; i+1 < len(c.Content); i += 2 {
					if c.Content[i].Value == "subscriptions" {
						idx = i
						break
					}
				}
				if idx < 0 {
					if !on {
						return nil
					}
					seq := &yaml.Node{Kind: yaml.SequenceNode, Style: yaml.FlowStyle, Content: []*yaml.Node{
						{Kind: yaml.ScalarNode, Value: project},
					}}
					c.Content = append(c.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: "subscriptions"}, seq)
					changed = true
					return nil
				}
				seq := c.Content[idx+1]
				if seq.Kind != yaml.SequenceNode {
					return nil
				}
				pos := -1
				for j, item := range seq.Content {
					if item.Value == project {
						pos = j
						break
					}
				}
				if on && pos < 0 {
					seq.Content = append(seq.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: project})
					changed = true
				} else if !on && pos >= 0 {
					seq.Content = append(seq.Content[:pos:pos], seq.Content[pos+1:]...)
					if len(seq.Content) == 0 {
						c.Content = append(c.Content[:idx:idx], c.Content[idx+2:]...)
					}
					changed = true
				}
				return nil
			}
			return nil
		})
		if err != nil {
			return err
		}
		if !changed {
			return nil
		}
		action := "joined"
		if !on {
			action = "left"
		}
		_, err = remote.Commit(ctx, gitstore.CommitRequest{
			Parent: head, Message: "config: " + id + " " + action + " " + project,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace",
			Files: []gitstore.FileChange{{Path: path, Content: body, BaseBlob: blob}},
		})
		if err == nil {
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errors.New("data repo kept moving; " + path + " not saved")
}

func yamlScalar(m *yaml.Node, key string) string {
	if m == nil || m.Kind != yaml.MappingNode {
		return ""
	}
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1].Value
		}
	}
	return ""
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

// syncPeopleDoc writes Firestore sys/people from live config so the web app's
// directory never carries stale or sample entries.
func syncPeopleDoc(fs *firestore.Client, cfg *config.Config, st *store.Store, log *slog.Logger) {
	if fs == nil || cfg == nil {
		return
	}
	if log == nil {
		log = slog.Default()
	}
	rows := make([]map[string]any, 0, len(cfg.Members)+len(cfg.AgentList()))
	for _, m := range cfg.Members {
		name := m.Name
		if st != nil {
			name = profile.DisplayName(cfg, st, m.ID)
		}
		if name == "" {
			name = m.ID
		}
		role := m.Role
		if role == "" {
			role = "member"
		}
		rows = append(rows, map[string]any{
			"id": m.ID, "name": name, "kind": "member", "role": role,
		})
	}
	for _, a := range cfg.AgentList() {
		if !a.Enabled {
			continue
		}
		rows = append(rows, map[string]any{
			"id": a.ID, "name": a.ID, "kind": "coordinator", "role": a.Project,
		})
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if _, err := fs.Collection("sys").Doc("people").Set(ctx, map[string]any{"people": rows}); err != nil {
		log.Warn("sync sys/people", "err", err)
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

// adminAnnounce sends an announcement as a named coordinator, authorised by
// the owner key (headless use, e.g. from a script): {from, text, kind?,
// ack_required?, recipients?, groups?}. "from" must be a coordinator and is
// the sender everyone sees. The owner key can never author as a person: only
// the owner's own signed-in web session (POST /api/announcements) does that.
func adminAnnounce(ownerKey string, cfg *config.Config, cs *chat.Service) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !authz.CheckOwnerKey(ownerKey, r.Header.Get("X-DS-Owner-Key")) {
			http.Error(w, "owner key required", http.StatusUnauthorized)
			return
		}
		var in struct {
			From        string   `json:"from"`
			Kind        string   `json:"kind"`
			Text        string   `json:"text"`
			AckRequired bool     `json:"ack_required"`
			Recipients  []string `json:"recipients"`
			Groups      []string `json:"groups"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&in); err != nil {
			http.Error(w, "bad request", http.StatusBadRequest)
			return
		}
		if _, ok := cfg.Agent(in.From); !ok {
			http.Error(w, "from must be a coordinator id: announcements are sent by their real sender", http.StatusBadRequest)
			return
		}
		ann, rc, err := cs.Announce(r.Context(), chat.Agent(in.From, ""), chat.AnnounceIn{Kind: in.Kind, Text: in.Text,
			AckRequired: in.AckRequired, Recipients: in.Recipients, Groups: in.Groups})
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusCreated)
		_ = json.NewEncoder(w).Encode(map[string]any{"announcement": ann, "receipts": rc})
	})
}
