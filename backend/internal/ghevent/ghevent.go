// Package ghevent handles GitHub webhooks and Resync for project repos
// (spec §5.2, §7, DS-12), plus unified /github/webhook dispatch with the data
// repo's PushHook.
package ghevent

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

const maxWebhookBody = 2 << 20 // spec §7: 2 MB body cap

var itemIDRe = regexp.MustCompile(`\b([A-Z][A-Z0-9]{0,11})-(\d{1,6})\b`)

// Service handles GitHub App webhooks for project repos (dittospace-events),
// unified /github/webhook routing (with dittospace-data PushHook), status
// reporting, and manual Resync.
type Service struct {
	Backlog   *backlog.Service
	Config    *config.Config
	Wake      *wake.Dispatcher
	BaseURL   string // GitHub API base (default https://api.github.com)
	PublicURL string // dittoSPACE public origin (for status webhook_url)
	HTTP      *http.Client
	Log       *slog.Logger
	Now       func() time.Time

	// Data repo App status & push hook delegation.
	DataRepo       string
	DataBranch     string
	DataAppID      int64
	DataHookSecret []byte
	DataPushHook   http.Handler

	// Project repos App (dittospace-events).
	EventsAppID      int64
	EventsAppKey     *rsa.PrivateKey
	EventsHookSecret []byte
	// TokenForRepo overrides GitHub App token minting (used in tests).
	TokenForRepo func(ctx context.Context, owner, repo string) (string, error)

	// Target resolution callbacks (kept decoupled from mcpserver).
	ProjectTargets func(project string, includeSubscribers bool) []string
	PRTargets      func(project string) []string

	// OnDataResync reloads the data repo (backlog, wiki, board index).
	OnDataResync func(ctx context.Context) error

	// SyncForTest runs webhook event processing synchronously inside ServeHTTP.
	SyncForTest bool

	mu               sync.Mutex
	auths            map[string]*gitstore.AppAuth
	lastDataPushAt   time.Time
	lastEventAt      time.Time
	lastEventSummary string
	lastResyncAt     time.Time
}

// RepoMapping is one project's mapped GitHub repos shown in Settings > GitHub.
type RepoMapping struct {
	Project string   `json:"project"`
	Name    string   `json:"name"`
	Repos   []string `json:"repos"`
}

// Status is returned by GET /api/github/status.
type Status struct {
	DataRepo                string        `json:"data_repo"`
	DataBranch              string        `json:"data_branch"`
	DataAppConfigured       bool          `json:"data_app_configured"`
	DataWebhookConfigured   bool          `json:"data_webhook_configured"`
	EventsAppConfigured     bool          `json:"events_app_configured"`
	EventsWebhookConfigured bool          `json:"events_webhook_configured"`
	WebhookURL              string        `json:"webhook_url"`
	Repos                   []RepoMapping `json:"repos"`
	LastDataPushAt          string        `json:"last_data_push_at,omitempty"`
	LastEventAt             string        `json:"last_event_at,omitempty"`
	LastEventSummary        string        `json:"last_event_summary,omitempty"`
	LastResyncAt            string        `json:"last_resync_at,omitempty"`
}

// ResyncResult is returned by POST /api/github/resync.
type ResyncResult struct {
	DataReloaded        bool     `json:"data_reloaded"`
	EventsAppConfigured bool     `json:"events_app_configured"`
	ReposChecked        int      `json:"repos_checked"`
	CommitsLinked       int      `json:"commits_linked"`
	PRsLinked           int      `json:"prs_linked"`
	IssuesLinked        int      `json:"issues_linked"`
	Errors              []string `json:"errors,omitempty"`
	ResyncedAt          string   `json:"resynced_at"`
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *Service) log() *slog.Logger {
	if s.Log != nil {
		return s.Log
	}
	return slog.Default()
}

func (s *Service) baseURL() string {
	if s.BaseURL != "" {
		return strings.TrimRight(s.BaseURL, "/")
	}
	return "https://api.github.com"
}

func (s *Service) httpClient() *http.Client {
	if s.HTTP != nil {
		return s.HTTP
	}
	return &http.Client{Timeout: 15 * time.Second}
}

func (s *Service) eventsAppConfigured() bool {
	return (s.EventsAppID > 0 && s.EventsAppKey != nil) || s.TokenForRepo != nil
}

func verifySig(secret, body []byte, hdr string) bool {
	if len(secret) == 0 {
		return false
	}
	sig, ok := strings.CutPrefix(hdr, "sha256=")
	if !ok {
		return false
	}
	got, err := hex.DecodeString(sig)
	if err != nil {
		return false
	}
	mac := hmac.New(sha256.New, secret)
	mac.Write(body)
	return hmac.Equal(got, mac.Sum(nil))
}

// Webhook handles POST /github/webhook for both dittospace-data and
// dittospace-events (spec §7 R33), selecting the app secret by
// X-GitHub-Hook-Installation-Target-ID (or falling back to signature match
// when the header is omitted).
func (s *Service) Webhook(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxWebhookBody))
	if err != nil {
		http.Error(w, "too large", http.StatusRequestEntityTooLarge)
		return
	}
	sig := r.Header.Get("X-Hub-Signature-256")
	targetID, _ := strconv.ParseInt(strings.TrimSpace(r.Header.Get("X-GitHub-Hook-Installation-Target-ID")), 10, 64)

	switch {
	case targetID > 0 && s.DataAppID > 0 && targetID == s.DataAppID:
		if !verifySig(s.DataHookSecret, body, sig) {
			http.Error(w, "bad signature", http.StatusUnauthorized)
			return
		}
		s.forwardDataHook(w, r, body)
		return

	case targetID > 0 && s.EventsAppID > 0 && targetID == s.EventsAppID:
		if !verifySig(s.EventsHookSecret, body, sig) {
			http.Error(w, "bad signature", http.StatusUnauthorized)
			return
		}
		s.acceptProjectEvent(w, r.Header.Get("X-GitHub-Event"), body)
		return
	}

	// Fallback when target ID header is absent or not bound to an App ID.
	if verifySig(s.EventsHookSecret, body, sig) {
		s.acceptProjectEvent(w, r.Header.Get("X-GitHub-Event"), body)
		return
	}
	if verifySig(s.DataHookSecret, body, sig) {
		s.forwardDataHook(w, r, body)
		return
	}
	http.Error(w, "bad signature", http.StatusUnauthorized)
}

// EventsWebhook handles POST /github/events directly for dittospace-events.
func (s *Service) EventsWebhook(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxWebhookBody))
	if err != nil {
		http.Error(w, "too large", http.StatusRequestEntityTooLarge)
		return
	}
	if !verifySig(s.EventsHookSecret, body, r.Header.Get("X-Hub-Signature-256")) {
		http.Error(w, "bad signature", http.StatusUnauthorized)
		return
	}
	s.acceptProjectEvent(w, r.Header.Get("X-GitHub-Event"), body)
}

func (s *Service) forwardDataHook(w http.ResponseWriter, r *http.Request, body []byte) {
	if s.DataPushHook == nil {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	if r.Header.Get("X-GitHub-Event") == "push" {
		s.mu.Lock()
		s.lastDataPushAt = s.now().UTC()
		s.mu.Unlock()
	}
	r2 := r.Clone(r.Context())
	r2.Body = io.NopCloser(bytes.NewReader(body))
	s.DataPushHook.ServeHTTP(w, r2)
}

func (s *Service) acceptProjectEvent(w http.ResponseWriter, event string, body []byte) {
	switch event {
	case "ping":
		w.WriteHeader(http.StatusNoContent)
		return
	case "push", "pull_request", "issues", "issue_comment", "pull_request_review":
		if !json.Valid(body) {
			http.Error(w, "bad json", http.StatusBadRequest)
			return
		}
	default:
		w.WriteHeader(http.StatusAccepted)
		return
	}
	w.WriteHeader(http.StatusAccepted)
	run := func() {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		defer cancel()
		s.handleProjectEvent(ctx, event, body)
	}
	if s.SyncForTest {
		run()
	} else {
		go run()
	}
}

type ghUser struct {
	ID    int64  `json:"id"`
	Login string `json:"login"`
}

type ghRepo struct {
	FullName      string `json:"full_name"`
	DefaultBranch string `json:"default_branch"`
}

func (s *Service) handleProjectEvent(ctx context.Context, event string, body []byte) {
	if s.Backlog == nil {
		return
	}
	switch event {
	case "push":
		s.handlePush(ctx, body)
	case "pull_request":
		s.handlePullRequest(ctx, body)
	case "pull_request_review":
		s.handlePullRequestReview(ctx, body)
	case "issues":
		s.handleIssues(ctx, body)
	case "issue_comment":
		s.handleIssueComment(ctx, body)
	}
}

func (s *Service) recordEvent(summary string) {
	s.mu.Lock()
	s.lastEventAt = s.now().UTC()
	s.lastEventSummary = summary
	s.mu.Unlock()
}

func (s *Service) projectForRepo(ctx context.Context, fullName string) (backlog.Project, bool) {
	if s.Backlog == nil || strings.TrimSpace(fullName) == "" {
		return backlog.Project{}, false
	}
	ps, err := s.Backlog.Projects(ctx)
	if err != nil {
		s.log().Warn("ghevent: list projects", "err", err)
		return backlog.Project{}, false
	}
	for _, p := range ps {
		for _, r := range p.Repos {
			if strings.EqualFold(strings.TrimSpace(r), strings.TrimSpace(fullName)) {
				return p, true
			}
		}
	}
	return backlog.Project{}, false
}

func (s *Service) resolveMember(login string, id int64) (config.Member, bool) {
	if s.Config == nil {
		return config.Member{}, false
	}
	for _, m := range s.Config.Members {
		if id > 0 && m.GitHubID == id {
			return m, true
		}
		if login != "" && m.GitHub != "" && strings.EqualFold(m.GitHub, login) {
			return m, true
		}
	}
	return config.Member{}, false
}

func isTrustedAssoc(assoc string) bool {
	switch strings.ToUpper(strings.TrimSpace(assoc)) {
	case "OWNER", "MEMBER", "COLLABORATOR":
		return true
	}
	return false
}

func (s *Service) isTrusted(assoc string, u ghUser) bool {
	if isTrustedAssoc(assoc) {
		return true
	}
	_, ok := s.resolveMember(u.Login, u.ID)
	return ok
}

func (s *Service) actorFor(u ghUser) gitstore.Actor {
	if m, ok := s.resolveMember(u.Login, u.ID); ok {
		return gitstore.Actor{ID: m.ID}
	}
	if u.Login != "" {
		return gitstore.Actor{ID: "gh:" + strings.ToLower(u.Login)}
	}
	return gitstore.Actor{ID: "github"}
}

// extractProjectItemIDs finds unique item IDs in text whose prefix belongs to proj.
func extractProjectItemIDs(proj backlog.Project, text string) []string {
	prefixes := proj.Prefixes()
	if len(prefixes) == 0 || text == "" {
		return nil
	}
	matches := itemIDRe.FindAllStringSubmatch(text, -1)
	var out []string
	seen := map[string]bool{}
	for _, m := range matches {
		prefix := m[1]
		full := m[0]
		if !slices.Contains(prefixes, prefix) || seen[full] {
			continue
		}
		seen[full] = true
		out = append(out, full)
	}
	return out
}

func truncate(s string, maxRunes int) string {
	s = strings.TrimSpace(s)
	if utf8.RuneCountInString(s) <= maxRunes {
		return s
	}
	r := []rune(s)
	return strings.TrimSpace(string(r[:maxRunes-1])) + "…"
}

func commitLabel(sha, msg string) string {
	short := sha
	if len(short) > 7 {
		short = short[:7]
	}
	first, _, _ := strings.Cut(strings.TrimSpace(msg), "\n")
	if first == "" {
		return short
	}
	return truncate(short+" "+first, 96)
}

func numberedLabel(num int, title string) string {
	return truncate(fmt.Sprintf("#%d %s", num, strings.TrimSpace(title)), 96)
}

// addLinkIfMissing adds link to itemID only when the item exists in proj and
// does not already carry link.URL. Returns true if a new link was written.
func (s *Service) addLinkIfMissing(ctx context.Context, proj backlog.Project, actor gitstore.Actor, itemID string, link gitstore.Link) bool {
	if link.URL == "" {
		return false
	}
	e, err := s.Backlog.Get(ctx, itemID)
	if err != nil || e == nil || e.Project != proj.ID {
		return false
	}
	for _, existing := range e.Meta.Links {
		if existing.URL == link.URL {
			return false
		}
	}
	if _, err := s.Backlog.AddLink(ctx, actor, e.ID, link); err != nil {
		s.log().Warn("ghevent: add link failed", "item", e.ID, "type", link.Type, "url", link.URL, "err", err)
		return false
	}
	return true
}

func (s *Service) handlePush(ctx context.Context, body []byte) {
	var ev struct {
		Ref        string `json:"ref"`
		Repository ghRepo `json:"repository"`
		Sender     ghUser `json:"sender"`
		Commits    []struct {
			ID      string `json:"id"`
			Message string `json:"message"`
			URL     string `json:"url"`
			Author  struct {
				Username string `json:"username"`
			} `json:"author"`
		} `json:"commits"`
	}
	if json.Unmarshal(body, &ev) != nil {
		return
	}
	proj, ok := s.projectForRepo(ctx, ev.Repository.FullName)
	if !ok {
		return
	}
	defBranch := ev.Repository.DefaultBranch
	if defBranch == "" {
		defBranch = "main"
	}
	if ev.Ref != "refs/heads/"+defBranch {
		return
	}
	linked := 0
	for _, c := range ev.Commits {
		ids := extractProjectItemIDs(proj, c.Message)
		if len(ids) == 0 {
			continue
		}
		actor := s.actorFor(ev.Sender)
		if c.Author.Username != "" {
			if m, ok := s.resolveMember(c.Author.Username, 0); ok {
				actor = gitstore.Actor{ID: m.ID}
			}
		}
		linkURL := c.URL
		if linkURL == "" && c.ID != "" {
			linkURL = "https://github.com/" + ev.Repository.FullName + "/commit/" + c.ID
		}
		link := gitstore.Link{Type: "commit", URL: linkURL, Label: commitLabel(c.ID, c.Message)}
		for _, id := range ids {
			if s.addLinkIfMissing(ctx, proj, actor, id, link) {
				linked++
			}
		}
	}
	s.recordEvent(fmt.Sprintf("push %s (%d commits, %d linked)", ev.Repository.FullName, len(ev.Commits), linked))
	// Spec §5.2: gh.push wakes nobody by default; record in activity log when linked.
	if linked > 0 && s.Wake != nil {
		_, _, _ = s.Wake.Emit(ctx, wake.EventIn{
			Type:    "gh.push",
			Project: proj.ID,
			Origin:  "github",
			Actor:   s.actorFor(ev.Sender).ID,
			Title:   fmt.Sprintf("push to %s linked %d commit(s)", ev.Repository.FullName, linked),
		})
	}
}

func (s *Service) handlePullRequest(ctx context.Context, body []byte) {
	var ev struct {
		Action      string `json:"action"`
		Repository  ghRepo `json:"repository"`
		Sender      ghUser `json:"sender"`
		PullRequest struct {
			Number            int    `json:"number"`
			Title             string `json:"title"`
			Body              string `json:"body"`
			HTMLURL           string `json:"html_url"`
			Merged            bool   `json:"merged"`
			AuthorAssociation string `json:"author_association"`
			User              ghUser `json:"user"`
		} `json:"pull_request"`
	}
	if json.Unmarshal(body, &ev) != nil {
		return
	}
	proj, ok := s.projectForRepo(ctx, ev.Repository.FullName)
	if !ok {
		return
	}
	pr := ev.PullRequest
	// Spec §7 R20: strangers' PRs add nothing and do not wake coordinators directly.
	if !s.isTrusted(pr.AuthorAssociation, pr.User) && !s.isTrusted("", ev.Sender) {
		s.recordEvent(fmt.Sprintf("ignored untrusted PR #%d on %s", pr.Number, ev.Repository.FullName))
		return
	}
	actor := s.actorFor(pr.User)
	ids := extractProjectItemIDs(proj, pr.Title+"\n"+pr.Body)
	link := gitstore.Link{Type: "pr", URL: pr.HTMLURL, Label: numberedLabel(pr.Number, pr.Title)}
	linked := 0
	for _, id := range ids {
		if s.addLinkIfMissing(ctx, proj, actor, id, link) {
			linked++
		}
	}
	evAction := ev.Action
	if evAction == "closed" && pr.Merged {
		evAction = "merged"
	}
	s.recordEvent(fmt.Sprintf("PR #%d %s on %s (%d linked)", pr.Number, evAction, ev.Repository.FullName, linked))

	switch evAction {
	case "opened", "reopened", "merged", "closed":
		if s.Wake != nil {
			firstItem := ""
			if len(ids) > 0 {
				firstItem = ids[0]
			}
			targets := s.prTargets(proj.ID)
			_, _, _ = s.Wake.Emit(ctx, wake.EventIn{
				Type:    "gh.pr." + evAction,
				Project: proj.ID,
				Item:    firstItem,
				Origin:  "github",
				Actor:   actor.ID,
				Title:   fmt.Sprintf("PR #%d %s: %s", pr.Number, evAction, truncate(pr.Title, 100)),
				Link:    pr.HTMLURL,
				Body:    truncate(pr.Body, 400),
				Targets: targets,
			})
		}
	}
}

func (s *Service) handlePullRequestReview(ctx context.Context, body []byte) {
	var ev struct {
		Action     string `json:"action"`
		Repository ghRepo `json:"repository"`
		Sender     ghUser `json:"sender"`
		Review     struct {
			State             string `json:"state"`
			Body              string `json:"body"`
			HTMLURL           string `json:"html_url"`
			AuthorAssociation string `json:"author_association"`
			User              ghUser `json:"user"`
		} `json:"review"`
		PullRequest struct {
			Number  int    `json:"number"`
			Title   string `json:"title"`
			HTMLURL string `json:"html_url"`
		} `json:"pull_request"`
	}
	if json.Unmarshal(body, &ev) != nil || ev.Action != "submitted" {
		return
	}
	proj, ok := s.projectForRepo(ctx, ev.Repository.FullName)
	if !ok {
		return
	}
	if !s.isTrusted(ev.Review.AuthorAssociation, ev.Review.User) && !s.isTrusted("", ev.Sender) {
		return
	}
	actor := s.actorFor(ev.Review.User)
	s.recordEvent(fmt.Sprintf("PR #%d review (%s) on %s", ev.PullRequest.Number, ev.Review.State, ev.Repository.FullName))
	if s.Wake != nil {
		link := ev.Review.HTMLURL
		if link == "" {
			link = ev.PullRequest.HTMLURL
		}
		_, _, _ = s.Wake.Emit(ctx, wake.EventIn{
			Type:    "gh.pr.review",
			Project: proj.ID,
			Origin:  "github",
			Actor:   actor.ID,
			Title:   fmt.Sprintf("PR #%d review (%s): %s", ev.PullRequest.Number, ev.Review.State, truncate(ev.PullRequest.Title, 90)),
			Link:    link,
			Body:    truncate(ev.Review.Body, 400),
			Targets: s.prTargets(proj.ID),
		})
	}
}

func (s *Service) handleIssues(ctx context.Context, body []byte) {
	var ev struct {
		Action     string `json:"action"`
		Repository ghRepo `json:"repository"`
		Sender     ghUser `json:"sender"`
		Issue      struct {
			Number            int    `json:"number"`
			Title             string `json:"title"`
			Body              string `json:"body"`
			HTMLURL           string `json:"html_url"`
			AuthorAssociation string `json:"author_association"`
			User              ghUser `json:"user"`
		} `json:"issue"`
	}
	if json.Unmarshal(body, &ev) != nil {
		return
	}
	proj, ok := s.projectForRepo(ctx, ev.Repository.FullName)
	if !ok {
		return
	}
	iss := ev.Issue
	if !s.isTrusted(iss.AuthorAssociation, iss.User) && !s.isTrusted("", ev.Sender) {
		s.recordEvent(fmt.Sprintf("ignored untrusted issue #%d on %s", iss.Number, ev.Repository.FullName))
		return
	}
	actor := s.actorFor(iss.User)
	ids := extractProjectItemIDs(proj, iss.Title+"\n"+iss.Body)
	if ev.Action == "opened" || ev.Action == "edited" {
		link := gitstore.Link{Type: "issue", URL: iss.HTMLURL, Label: numberedLabel(iss.Number, iss.Title)}
		for _, id := range ids {
			s.addLinkIfMissing(ctx, proj, actor, id, link)
		}
	}
	s.recordEvent(fmt.Sprintf("issue #%d %s on %s", iss.Number, ev.Action, ev.Repository.FullName))
	if ev.Action == "opened" && s.Wake != nil {
		firstItem := ""
		if len(ids) > 0 {
			firstItem = ids[0]
		}
		_, _, _ = s.Wake.Emit(ctx, wake.EventIn{
			Type:    "gh.issue.opened",
			Project: proj.ID,
			Item:    firstItem,
			Origin:  "github",
			Actor:   actor.ID,
			Title:   fmt.Sprintf("Issue #%d opened: %s", iss.Number, truncate(iss.Title, 100)),
			Link:    iss.HTMLURL,
			Body:    truncate(iss.Body, 400),
			Targets: s.projectTargets(proj.ID, true),
		})
	}
}

func (s *Service) handleIssueComment(ctx context.Context, body []byte) {
	var ev struct {
		Action     string `json:"action"`
		Repository ghRepo `json:"repository"`
		Sender     ghUser `json:"sender"`
		Issue      struct {
			Number      int             `json:"number"`
			Title       string          `json:"title"`
			HTMLURL     string          `json:"html_url"`
			PullRequest json.RawMessage `json:"pull_request"`
		} `json:"issue"`
		Comment struct {
			Body              string `json:"body"`
			HTMLURL           string `json:"html_url"`
			AuthorAssociation string `json:"author_association"`
			User              ghUser `json:"user"`
		} `json:"comment"`
	}
	if json.Unmarshal(body, &ev) != nil || ev.Action != "created" {
		return
	}
	proj, ok := s.projectForRepo(ctx, ev.Repository.FullName)
	if !ok {
		return
	}
	if !s.isTrusted(ev.Comment.AuthorAssociation, ev.Comment.User) && !s.isTrusted("", ev.Sender) {
		return
	}
	actor := s.actorFor(ev.Comment.User)
	isPR := len(ev.Issue.PullRequest) > 0 && string(ev.Issue.PullRequest) != "null"
	evType := "gh.issue.commented"
	var targets []string
	if isPR {
		evType = "gh.pr.commented"
		targets = s.prTargets(proj.ID)
	} else {
		targets = s.projectTargets(proj.ID, false)
	}
	s.recordEvent(fmt.Sprintf("%s #%d comment on %s", map[bool]string{true: "PR", false: "issue"}[isPR], ev.Issue.Number, ev.Repository.FullName))
	if s.Wake != nil {
		link := ev.Comment.HTMLURL
		if link == "" {
			link = ev.Issue.HTMLURL
		}
		_, _, _ = s.Wake.Emit(ctx, wake.EventIn{
			Type:    evType,
			Project: proj.ID,
			Origin:  "github",
			Actor:   actor.ID,
			Title:   fmt.Sprintf("Comment on #%d: %s", ev.Issue.Number, truncate(ev.Issue.Title, 90)),
			Link:    link,
			Body:    truncate(ev.Comment.Body, 400),
			Targets: targets,
		})
	}
}

func (s *Service) projectTargets(project string, includeSubscribers bool) []string {
	if s.ProjectTargets != nil {
		return s.ProjectTargets(project, includeSubscribers)
	}
	if s.Config == nil {
		return nil
	}
	var out []string
	for _, a := range s.Config.AgentList() {
		if !a.Enabled {
			continue
		}
		if a.Project == project || (includeSubscribers && slices.Contains(a.Subscriptions, project)) {
			out = append(out, a.ID)
		}
	}
	return out
}

func (s *Service) prTargets(project string) []string {
	if s.PRTargets != nil {
		return s.PRTargets(project)
	}
	if s.Config == nil {
		return nil
	}
	var out []string
	for _, a := range s.Config.AgentList() {
		if !a.Enabled || !strings.EqualFold(strings.TrimSpace(a.PREvents), "dittospace") {
			continue
		}
		if a.Project == project {
			out = append(out, a.ID)
		}
	}
	return out
}

func (s *Service) tokenFor(ctx context.Context, owner, repo string) (string, error) {
	if s.TokenForRepo != nil {
		return s.TokenForRepo(ctx, owner, repo)
	}
	if s.EventsAppID <= 0 || s.EventsAppKey == nil {
		return "", fmt.Errorf("dittospace-events app is not configured")
	}
	key := strings.ToLower(owner + "/" + repo)
	s.mu.Lock()
	if s.auths == nil {
		s.auths = map[string]*gitstore.AppAuth{}
	}
	a := s.auths[key]
	if a == nil {
		a = &gitstore.AppAuth{
			AppID:   s.EventsAppID,
			Key:     s.EventsAppKey,
			Owner:   owner,
			Repo:    repo,
			BaseURL: s.baseURL(),
			HTTP:    s.httpClient(),
			Now:     s.Now,
		}
		s.auths[key] = a
	}
	s.mu.Unlock()
	return a.Token(ctx)
}

func (s *Service) ghGet(ctx context.Context, token, path string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, s.baseURL()+path, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("X-GitHub-Api-Version", "2022-11-28")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := s.httpClient().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if resp.StatusCode >= 300 {
		return fmt.Errorf("github HTTP %d: %s", resp.StatusCode, truncate(string(b), 200))
	}
	return json.Unmarshal(b, out)
}

// Resync reloads the data repo and, when dittospace-events is configured, scans
// recent default-branch commits, pull requests, and open issues across mapped
// project repos to link any missed item references (spec §7, DS-12).
func (s *Service) Resync(ctx context.Context, projectFilter string) (ResyncResult, error) {
	res := ResyncResult{
		EventsAppConfigured: s.eventsAppConfigured(),
		ResyncedAt:          s.now().UTC().Format(time.RFC3339),
	}
	if s.OnDataResync != nil {
		if err := s.OnDataResync(ctx); err != nil {
			res.Errors = append(res.Errors, "data repo reload: "+err.Error())
		} else {
			res.DataReloaded = true
		}
	} else if s.Backlog != nil {
		s.Backlog.Reload()
		res.DataReloaded = true
	}
	if s.Backlog != nil && s.eventsAppConfigured() {
		ps, err := s.Backlog.Projects(ctx)
		if err != nil {
			res.Errors = append(res.Errors, "projects: "+err.Error())
		} else {
			for _, p := range ps {
				if p.Hidden {
					continue
				}
				if projectFilter != "" && !strings.EqualFold(p.ID, projectFilter) && !strings.EqualFold(p.Key, projectFilter) {
					continue
				}
				for _, full := range p.Repos {
					owner, repo, ok := strings.Cut(strings.TrimSpace(full), "/")
					if !ok || owner == "" || repo == "" || strings.Contains(repo, "/") {
						continue
					}
					res.ReposChecked++
					c, pr, iss, rerr := s.resyncRepo(ctx, p, owner, repo)
					res.CommitsLinked += c
					res.PRsLinked += pr
					res.IssuesLinked += iss
					if rerr != nil {
						res.Errors = append(res.Errors, owner+"/"+repo+": "+rerr.Error())
					}
				}
			}
		}
	}
	s.mu.Lock()
	s.lastResyncAt = s.now().UTC()
	s.mu.Unlock()
	return res, nil
}

func (s *Service) resyncRepo(ctx context.Context, proj backlog.Project, owner, repo string) (commitsLinked, prsLinked, issuesLinked int, err error) {
	tok, err := s.tokenFor(ctx, owner, repo)
	if err != nil {
		return 0, 0, 0, err
	}
	prefix := "/repos/" + url.PathEscape(owner) + "/" + url.PathEscape(repo)
	var repoMeta struct {
		DefaultBranch string `json:"default_branch"`
	}
	if err := s.ghGet(ctx, tok, prefix, &repoMeta); err != nil {
		return 0, 0, 0, err
	}
	branch := repoMeta.DefaultBranch
	if branch == "" {
		branch = "main"
	}

	var commits []struct {
		SHA     string `json:"sha"`
		HTMLURL string `json:"html_url"`
		Commit  struct {
			Message string `json:"message"`
		} `json:"commit"`
		Author *ghUser `json:"author"`
	}
	if err := s.ghGet(ctx, tok, prefix+"/commits?sha="+url.QueryEscape(branch)+"&per_page=30", &commits); err != nil {
		return 0, 0, 0, err
	}
	for _, c := range commits {
		ids := extractProjectItemIDs(proj, c.Commit.Message)
		if len(ids) == 0 {
			continue
		}
		var u ghUser
		if c.Author != nil {
			u = *c.Author
		}
		actor := s.actorFor(u)
		linkURL := c.HTMLURL
		if linkURL == "" {
			linkURL = "https://github.com/" + owner + "/" + repo + "/commit/" + c.SHA
		}
		link := gitstore.Link{Type: "commit", URL: linkURL, Label: commitLabel(c.SHA, c.Commit.Message)}
		for _, id := range ids {
			if s.addLinkIfMissing(ctx, proj, actor, id, link) {
				commitsLinked++
			}
		}
	}

	var prs []struct {
		Number            int    `json:"number"`
		Title             string `json:"title"`
		Body              string `json:"body"`
		HTMLURL           string `json:"html_url"`
		AuthorAssociation string `json:"author_association"`
		User              ghUser `json:"user"`
	}
	if err := s.ghGet(ctx, tok, prefix+"/pulls?state=all&sort=updated&direction=desc&per_page=30", &prs); err == nil {
		for _, pr := range prs {
			if !s.isTrusted(pr.AuthorAssociation, pr.User) {
				continue
			}
			ids := extractProjectItemIDs(proj, pr.Title+"\n"+pr.Body)
			if len(ids) == 0 {
				continue
			}
			actor := s.actorFor(pr.User)
			link := gitstore.Link{Type: "pr", URL: pr.HTMLURL, Label: numberedLabel(pr.Number, pr.Title)}
			for _, id := range ids {
				if s.addLinkIfMissing(ctx, proj, actor, id, link) {
					prsLinked++
				}
			}
		}
	}

	var issues []struct {
		Number            int             `json:"number"`
		Title             string          `json:"title"`
		Body              string          `json:"body"`
		HTMLURL           string          `json:"html_url"`
		AuthorAssociation string          `json:"author_association"`
		User              ghUser          `json:"user"`
		PullRequest       json.RawMessage `json:"pull_request"`
	}
	if err := s.ghGet(ctx, tok, prefix+"/issues?state=open&per_page=30", &issues); err == nil {
		for _, iss := range issues {
			if len(iss.PullRequest) > 0 && string(iss.PullRequest) != "null" {
				continue
			}
			if !s.isTrusted(iss.AuthorAssociation, iss.User) {
				continue
			}
			ids := extractProjectItemIDs(proj, iss.Title+"\n"+iss.Body)
			if len(ids) == 0 {
				continue
			}
			actor := s.actorFor(iss.User)
			link := gitstore.Link{Type: "issue", URL: iss.HTMLURL, Label: numberedLabel(iss.Number, iss.Title)}
			for _, id := range ids {
				if s.addLinkIfMissing(ctx, proj, actor, id, link) {
					issuesLinked++
				}
			}
		}
	}
	return commitsLinked, prsLinked, issuesLinked, nil
}

// Status returns the current GitHub Apps status and repo mappings.
func (s *Service) Status(ctx context.Context) Status {
	st := Status{
		DataRepo:                s.DataRepo,
		DataBranch:              s.DataBranch,
		DataAppConfigured:       s.DataRepo != "" && (s.DataAppID > 0 || s.Backlog != nil),
		DataWebhookConfigured:   len(s.DataHookSecret) > 0,
		EventsAppConfigured:     s.eventsAppConfigured(),
		EventsWebhookConfigured: len(s.EventsHookSecret) > 0,
		Repos:                   []RepoMapping{},
	}
	if s.PublicURL != "" {
		st.WebhookURL = strings.TrimRight(s.PublicURL, "/") + "/github/webhook"
	}
	if s.Backlog != nil {
		if ps, err := s.Backlog.Projects(ctx); err == nil {
			for _, p := range ps {
				if p.Hidden {
					continue
				}
				repos := p.Repos
				if repos == nil {
					repos = []string{}
				}
				st.Repos = append(st.Repos, RepoMapping{Project: p.ID, Name: p.Name, Repos: repos})
			}
		}
	}
	s.mu.Lock()
	if !s.lastDataPushAt.IsZero() {
		st.LastDataPushAt = s.lastDataPushAt.Format(time.RFC3339)
	}
	if !s.lastEventAt.IsZero() {
		st.LastEventAt = s.lastEventAt.Format(time.RFC3339)
	}
	st.LastEventSummary = s.lastEventSummary
	if !s.lastResyncAt.IsZero() {
		st.LastResyncAt = s.lastResyncAt.Format(time.RFC3339)
	}
	s.mu.Unlock()
	return st
}

// RegisterWeb mounts GET /api/github/status and POST /api/github/resync.
func (s *Service) RegisterWeb(mux *http.ServeMux, wrap func(http.Handler) http.Handler, isOwner func(*http.Request) bool) {
	mux.Handle("GET /api/github/status", wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(s.Status(r.Context()))
	})))
	mux.Handle("POST /api/github/resync", wrap(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if isOwner != nil && !isOwner(r) {
			writeErr(w, http.StatusForbidden, "owner_only")
			return
		}
		var in struct {
			Project string `json:"project"`
		}
		if r.Body != nil {
			_ = json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&in)
		}
		res, err := s.Resync(r.Context(), strings.TrimSpace(in.Project))
		if err != nil {
			writeErr(w, http.StatusInternalServerError, err.Error())
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(res)
	})))
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": msg})
}
