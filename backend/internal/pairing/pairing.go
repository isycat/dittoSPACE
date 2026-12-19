// Package pairing pairs a companion PC with dittoSPACE and serves the
// companion's own endpoints (spec §3.4, §11). The contract follows the
// companion (companion/internal/pairing and companion/internal/backend):
//
//	GET  /pair?device=&challenge=&name=   signed-in owner sees "Connect <name>?"
//	POST /pair/approve                    form post from that page; stores a
//	                                      one-time code for 15 min and redirects
//	                                      to dittospace://paired?code=<code>
//	POST /pair/token {code, verifier, device}
//	     → {custom_token, device, runtimes}  (PKCE S256, code burnt on use)
//	POST /companion/ack       {wake_id, result, error, address, presence}
//	POST /companion/presence  {state, version, quiet, runtimes, last_error}
//	POST /companion/token     {runtime, hash}
//
// The /companion/* routes take the companion's Firebase ID token as bearer:
// uid "companion:<device>", claims {companion: true, device}.
package pairing

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/seen"
	"github.com/isycat/dittoSPACE/backend/internal/serverpage"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

// CodeTTL is how long an approved pairing code stays valid (spec §2.5).
const CodeTTL = 15 * time.Minute

// Code is one approved, not yet used pairing.
type Code struct {
	Device    string
	Challenge string
	Owner     string
	Name      string
	Expires   time.Time
}

// ErrNoCode means the code is unknown, used or expired.
var ErrNoCode = errors.New("no such code")

// Store keeps codes, devices and the companion's view of deliveries
// (Firestore in production, memory in tests).
type Store interface {
	PutCode(ctx context.Context, hash string, c Code) error
	// TakeCode returns and deletes the code in one step.
	TakeCode(ctx context.Context, hash string) (Code, error)
	// PutDevice merges fields into devices/{device}.
	PutDevice(ctx context.Context, device string, fields map[string]any) error
	// DeviceActive reports whether the device is paired and not revoked.
	DeviceActive(ctx context.Context, device string) (bool, error)
	MirrorDelivery(ctx context.Context, d MirroredDelivery) error
	SetDeliveryState(ctx context.Context, wakeID, state string) error
	// GetDelivery reads deliveries/{wake_id}; ok false if there is none.
	GetDelivery(ctx context.Context, wakeID string) (MirroredDelivery, bool, error)
}

// MirroredDelivery is deliveries/{wake_id} as the companion reads it
// (companion/internal/deliveries.Delivery).
type MirroredDelivery struct {
	WakeID      string
	Coordinator string
	Runtime     string
	Route       string
	Device      string
	State       string
	Cmd         string
	Attempts    int
	Quiet       bool
	Session     string
	Created     time.Time

	// Route "notify" only: a notification card on the PC (notify.go).
	Kind, Title, Body, Ref, Link, Detail string
	// Route "start-thread" only (also Kind, Title): the project as the app knows it.
	RuntimeProject string
	// Wakes: the whole wake text (store.State.WakeText): one instruction line,
	// then the events fenced as untrusted. The companion sends it as is.
	Digest string
}

// Signer signs a Firebase custom token.
type Signer interface {
	CustomToken(ctx context.Context, uid string, claims map[string]any) (string, error)
}

// Service serves the routes.
type Service struct {
	Store    Store
	Signer   Signer
	Sessions *webapp.Verifier // __session cookie of a member
	IDTokens *webapp.Verifier // KeysURL = webapp.IDTokenKeysURL
	Config   *config.Config
	State    *store.Store
	Seen     *seen.Tracker // companion presence and acks count as real use
	// TakeCode hands a just-approved OAuth code to the companion of a
	// runtime it serves, once (authz.Server.TakeCode); nil turns it off.
	TakeCode func(runtime, state string) (string, bool)
	// Actions carries out notification-card buttons (notify.go).
	Actions NoticeActions
	Log     *slog.Logger
	Now     func() time.Time

	mu       sync.Mutex
	controls map[string]string // control wake id -> device (in memory; acks only)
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

// Register adds the routes. limit wraps each one in a rate limiter.
func (s *Service) Register(mux *http.ServeMux, limit func(http.Handler) http.Handler) {
	mux.Handle("GET /pair", limit(http.HandlerFunc(s.page)))
	mux.Handle("POST /pair/approve", limit(http.HandlerFunc(s.approve)))
	mux.Handle("POST /pair/token", limit(http.HandlerFunc(s.token)))
	mux.Handle("POST /companion/ack", limit(s.companion(s.ack)))
	mux.Handle("POST /companion/presence", limit(s.companion(s.presence)))
	mux.Handle("GET /companion/coordinators", limit(s.companion(s.coordinators)))
	mux.Handle("GET /companion/oauth-code", limit(s.companion(s.oauthCode)))
	mux.Handle("POST /companion/action", limit(s.companion(s.action)))
	// /companion/token (static runtime tokens) is gone: every runtime signs
	// in with OAuth now, Codex included.
}

var (
	deviceRe    = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
	challengeRe = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`) // base64url of SHA-256
	verifierRe  = regexp.MustCompile(`^[A-Za-z0-9._~-]{43,128}$`)
	codeRe      = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)
)

type pairReq struct{ Device, Challenge, Name string }

func readPair(v url.Values) (pairReq, error) {
	p := pairReq{Device: v.Get("device"), Challenge: v.Get("challenge"), Name: strings.TrimSpace(v.Get("name"))}
	if !deviceRe.MatchString(p.Device) || !challengeRe.MatchString(p.Challenge) {
		return p, errors.New("This pairing link is broken. Start pairing again from the companion.")
	}
	if p.Name == "" {
		p.Name = p.Device
	}
	if r := []rune(p.Name); len(r) > 64 {
		p.Name = string(r[:64])
	}
	return p, nil
}

// --- the page ---

type pageData struct {
	Title, Text, Error string
	Pair               pairReq
	Ask                bool
	SignIn             string
}

func (s *Service) render(w http.ResponseWriter, code int, d pageData) {
	serverpage.Header(w, "dittospace:")
	w.WriteHeader(code)
	_ = pageTmpl.Execute(w, d)
}

func (s *Service) page(w http.ResponseWriter, r *http.Request) {
	p, err := readPair(r.URL.Query())
	if err != nil {
		s.render(w, 400, pageData{Title: "Can't connect", Error: err.Error()})
		return
	}
	m, err := s.Sessions.Member(r)
	if err != nil {
		s.render(w, 401, pageData{Title: "Sign in first", Text: "Sign in to dittoSPACE, then come back to this page to connect " + p.Name + ".",
			SignIn: "/?next=" + url.QueryEscape(r.URL.RequestURI())})
		return
	}
	if m.Role != "owner" {
		s.render(w, 403, pageData{Title: "Ask the owner", Error: "Only the owner of this dittoSPACE can connect a PC."})
		return
	}
	s.render(w, 200, pageData{Title: "Connect " + p.Name + "?", Text: "This PC will be able to receive wakes for your coordinators and report back. You can remove it later.", Pair: p, Ask: true})
}

// sameOrigin blocks cross-site form posts (the session cookie is sent on them).
func sameOrigin(r *http.Request) bool {
	switch r.Header.Get("Sec-Fetch-Site") {
	case "same-origin":
		return true
	case "":
	default:
		return false
	}
	o, err := url.Parse(r.Header.Get("Origin"))
	if err != nil || o.Host == "" {
		return false
	}
	return o.Host == r.Host || o.Host == r.Header.Get("X-Forwarded-Host")
}

func (s *Service) approve(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 4<<10)
	if !sameOrigin(r) {
		s.render(w, 403, pageData{Title: "Can't connect", Error: "This request didn't come from the dittoSPACE page."})
		return
	}
	m, err := s.Sessions.Member(r)
	if err != nil {
		s.render(w, 401, pageData{Title: "Sign in first", Text: "Your sign-in ran out. Sign in again and restart pairing from the companion.", SignIn: "/"})
		return
	}
	// Only the owner approves a pairing (spec §3.4, R16).
	if m.Role != "owner" {
		s.render(w, 403, pageData{Title: "Ask the owner", Error: "Only the owner of this dittoSPACE can connect a PC."})
		return
	}
	if err := r.ParseForm(); err != nil {
		s.render(w, 400, pageData{Title: "Can't connect", Error: "Bad form."})
		return
	}
	p, err := readPair(r.PostForm)
	if err != nil {
		s.render(w, 400, pageData{Title: "Can't connect", Error: err.Error()})
		return
	}
	if r.PostForm.Get("action") != "approve" {
		s.render(w, 200, pageData{Title: "Not connected", Text: p.Name + " was not connected. You can close this tab."})
		return
	}
	code, err := randomCode()
	if err == nil {
		err = s.Store.PutCode(r.Context(), hashCode(code), Code{Device: p.Device, Challenge: p.Challenge, Owner: m.ID, Name: p.Name, Expires: s.now().Add(CodeTTL)})
	}
	if err != nil {
		s.log().Error("pair: store code", "err", err)
		s.render(w, 500, pageData{Title: "Can't connect", Error: "Something went wrong. Try again."})
		return
	}
	s.log().Info("pair: approved", "member", m.ID, "device", p.Device)
	w.Header().Set("Cache-Control", "no-store")
	http.Redirect(w, r, "dittospace://paired?code="+code, http.StatusSeeOther)
}

func randomCode() (string, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// hashCode keys stored codes, so a read of the store can't redeem one.
func hashCode(code string) string {
	sum := sha256.Sum256([]byte(code))
	return hex.EncodeToString(sum[:])
}

func challengeOf(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// --- JSON helpers ---

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, errCode string) {
	reply(w, code, map[string]any{"error": errCode})
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if ct := strings.TrimSpace(strings.Split(r.Header.Get("Content-Type"), ";")[0]); ct != "application/json" {
		fail(w, 415, "json_only")
		return false
	}
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 16<<10))
	if err != nil || json.Unmarshal(b, v) != nil {
		fail(w, 400, "bad_json")
		return false
	}
	return true
}

// --- /pair/token ---

// Runtimes returns the runtimes a companion device serves: those whose
// config names the device, plus companion runtimes (Codex, Antigravity)
// that name no device.
func (s *Service) Runtimes(device string) []string {
	out := []string{}
	for _, rt := range s.Config.Runtimes {
		if rt.Device == device || rt.Device == "" && (rt.Kind == "codex-local" || rt.Kind == "antigravity") {
			out = append(out, rt.ID)
		}
	}
	return out
}

func (s *Service) token(w http.ResponseWriter, r *http.Request) {
	var in struct{ Code, Verifier, Device string }
	if !decode(w, r, &in) {
		return
	}
	if !codeRe.MatchString(in.Code) || !verifierRe.MatchString(in.Verifier) || !deviceRe.MatchString(in.Device) {
		fail(w, 400, "invalid")
		return
	}
	// Burn the code first: a wrong verifier or device also spends it.
	c, err := s.Store.TakeCode(r.Context(), hashCode(in.Code))
	if errors.Is(err, ErrNoCode) {
		fail(w, 400, "invalid_code")
		return
	}
	if err != nil {
		s.log().Error("pair: take code", "err", err)
		fail(w, 500, "unavailable")
		return
	}
	now := s.now()
	if now.After(c.Expires) || c.Device != in.Device ||
		subtle.ConstantTimeCompare([]byte(challengeOf(in.Verifier)), []byte(c.Challenge)) != 1 {
		s.log().Warn("pair: code rejected", "device", in.Device)
		fail(w, 400, "invalid_code")
		return
	}
	rts := s.Runtimes(in.Device)
	tok, err := s.Signer.CustomToken(r.Context(), "companion:"+in.Device, map[string]any{"companion": true, "device": in.Device, "runtimes": rts})
	if err != nil {
		s.log().Error("pair: custom token", "err", err)
		fail(w, 500, "unavailable")
		return
	}
	if err := s.Store.PutDevice(r.Context(), in.Device, map[string]any{"device": in.Device, "name": c.Name, "owner": c.Owner,
		"runtimes": rts, "paired_at": now.UTC(), "revoked": false}); err != nil {
		s.log().Error("pair: device", "err", err)
		fail(w, 500, "unavailable")
		return
	}
	_ = s.State.Update(func(st *store.State) error {
		for _, rt := range rts {
			st.RuntimeDevices[rt] = in.Device
			st.DeviceNames[in.Device] = c.Name
		}
		return nil
	})
	s.log().Info("pair: paired", "device", in.Device, "owner", c.Owner, "runtimes", rts)
	reply(w, 200, map[string]any{"custom_token": tok, "device": in.Device, "runtimes": rts})
}

// --- companion bearer ---

type companionClaims struct {
	jwt.RegisteredClaims
	Companion bool   `json:"companion"`
	Device    string `json:"device"`
}

type deviceKey struct{}

func (s *Service) companion(h func(http.ResponseWriter, *http.Request, string)) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		var cl companionClaims
		if !ok || s.IDTokens.ParseIDToken(r.Context(), strings.TrimSpace(raw), &cl) != nil ||
			!cl.Companion || !deviceRe.MatchString(cl.Device) || cl.Subject != "companion:"+cl.Device {
			fail(w, 401, "not_paired")
			return
		}
		active, err := s.Store.DeviceActive(r.Context(), cl.Device)
		if err != nil {
			fail(w, 500, "unavailable")
			return
		}
		if !active {
			fail(w, 403, "device_removed")
			return
		}
		h(w, r, cl.Device)
	})
}

func (s *Service) serves(device, runtime string) bool {
	ok := false
	s.State.View(func(st *store.State) { ok = s.servesIn(st, device, runtime) })
	return ok
}

// servesIn is serves for callers already inside a store transaction.
func (s *Service) servesIn(st *store.State, device, runtime string) bool {
	return slices.Contains(s.Runtimes(device), runtime) || st.RuntimeDevices[runtime] == device
}

type quiet struct {
	On     bool      `json:"on"`
	Reason string    `json:"reason,omitempty"`
	Since  time.Time `json:"since,omitempty"`
	Until  time.Time `json:"until,omitempty"`
}

type presenceIn struct {
	State     string            `json:"state"`
	Version   string            `json:"version"`
	Quiet     quiet             `json:"quiet"`
	Runtimes  map[string]string `json:"runtimes,omitempty"`
	LastError string            `json:"last_error,omitempty"`
}

func clip(s string, n int) string {
	if r := []rune(s); len(r) > n {
		return string(r[:n])
	}
	return s
}

func (s *Service) savePresence(ctx context.Context, device string, p presenceIn) error {
	if s.State != nil {
		known := false
		s.State.View(func(st *store.State) { _, known = st.DeviceNames[device] })
		if !known { // paired before DeviceNames existed: a live PC is a paired PC
			_ = s.State.Update(func(st *store.State) error {
				if _, ok := st.DeviceNames[device]; !ok {
					st.DeviceNames[device] = "PC"
				}
				return nil
			})
		}
	}
	switch p.State {
	case "online", "offline", "asleep", "paused":
	default:
		return errors.New("invalid state")
	}
	rts := map[string]string{}
	for k, v := range p.Runtimes {
		if v == "running" && s.serves(device, k) {
			s.Seen.Runtime(k)
		}
		if len(rts) < 20 && s.serves(device, k) {
			rts[k] = clip(v, 16)
		}
	}
	q := map[string]any{"on": p.Quiet.On, "reason": clip(p.Quiet.Reason, 16)}
	if !p.Quiet.Since.IsZero() {
		q["since"] = p.Quiet.Since.UTC()
	}
	if !p.Quiet.Until.IsZero() {
		q["until"] = p.Quiet.Until.UTC()
	}
	if s.State != nil {
		_ = s.State.Update(func(st *store.State) error {
			st.DeviceQuiet[device] = p.Quiet.On
			return nil
		})
	}
	return s.Store.PutDevice(ctx, device, map[string]any{"presence": map[string]any{
		"state": p.State, "version": clip(p.Version, 40), "quiet": q, "runtimes": rts,
		"last_error": clip(p.LastError, 500), "at": s.now().UTC(),
	}})
}

// oauthCode gives the companion the code the owner just approved for one
// of its runtimes (?runtime=&state=), so it can finish an app's sign-in
// that would otherwise ask the user to paste the code. 404 until approved.
func (s *Service) oauthCode(w http.ResponseWriter, r *http.Request, device string) {
	rt, state := r.URL.Query().Get("runtime"), r.URL.Query().Get("state")
	if s.TakeCode == nil || rt == "" || state == "" || len(state) > 512 {
		fail(w, 400, "invalid")
		return
	}
	if !s.serves(device, rt) {
		fail(w, 403, "not_this_device")
		return
	}
	code, ok := s.TakeCode(rt, state)
	if !ok {
		fail(w, 404, "not_yet")
		return
	}
	reply(w, 200, map[string]string{"code": code})
}

// Coordinator is one coordinator on a runtime this companion serves, for
// the tray menu.
type Coordinator struct {
	ID      string `json:"id"`
	Project string `json:"project"`
	Runtime string `json:"runtime"`
	Kind    string `json:"kind"`   // claude | codex-local | antigravity | manual
	Label   string `json:"label"`  // the runtime's label, e.g. "Codex"
	Status  string `json:"status"` // idle | woken | working | paused | disabled
}

// coordinators lists the coordinators on the runtimes this device serves,
// plus the Claude Code installs it connected (?claude=claude-1,claude-2:
// the same accounts whether a session runs locally or in the cloud), with
// their live status.
func (s *Service) coordinators(w http.ResponseWriter, r *http.Request, device string) {
	claude := map[string]bool{}
	for _, id := range strings.Split(r.URL.Query().Get("claude"), ",") {
		if id = strings.TrimSpace(id); id != "" && len(claude) < 16 {
			claude[id] = true
		}
	}
	out := []Coordinator{}
	s.State.View(func(st *store.State) {
		for _, rt := range s.Config.Runtimes {
			if !(rt.Kind == "claude" && claude[rt.ID]) && !s.servesIn(st, device, rt.ID) {
				continue
			}
			for _, a := range s.Config.AgentsOn(rt.ID) {
				c := Coordinator{ID: a.ID, Project: a.Project, Runtime: rt.ID, Kind: rt.Kind, Label: rt.Label, Status: "idle"}
				if as := st.Agents[a.ID]; as != nil && as.Status != "" {
					c.Status = as.Status
				}
				if !a.Enabled {
					c.Status = "disabled"
				}
				out = append(out, c)
			}
		}
	})
	reply(w, 200, map[string]any{"coordinators": out})
}

func (s *Service) presence(w http.ResponseWriter, r *http.Request, device string) {
	var in presenceIn
	if !decode(w, r, &in) {
		return
	}
	if err := s.savePresence(r.Context(), device, in); err != nil {
		fail(w, 400, "invalid")
		return
	}
	w.WriteHeader(204)
}

func (s *Service) ack(w http.ResponseWriter, r *http.Request, device string) {
	var in struct {
		WakeID   string      `json:"wake_id"`
		Result   string      `json:"result"`
		Error    string      `json:"error"`
		Address  string      `json:"address"`
		Presence *presenceIn `json:"presence"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.Result != "sent" && in.Result != "failed" || in.WakeID == "" || len(in.Address) > 200 {
		fail(w, 400, "invalid")
		return
	}
	if s.takeControl(in.WakeID, device) || s.ownNotice(r.Context(), in.WakeID, device) || s.ownStart(r.Context(), in.WakeID, device) {
		state := map[string]string{"sent": "sent", "failed": "failed"}[in.Result]
		_ = s.Store.SetDeliveryState(r.Context(), in.WakeID, state)
		w.WriteHeader(204)
		return
	}
	var ackRuntime string
	now := s.now()
	err := s.State.Update(func(st *store.State) error {
		d := st.Deliveries[in.WakeID]
		if d == nil {
			return ErrNoCode
		}
		if !s.servesIn(st, device, d.Runtime) {
			return errForbidden
		}
		if in.Result == "sent" {
			if d.State == "pending" {
				d.State, d.SentAt, d.LastError = "sent", now, ""
			}
		} else {
			d.State, d.LastError = "failed", clip(in.Error, 500)
		}
		if in.Address != "" {
			st.Agent(d.Agent).Session = in.Address
		}
		ackRuntime = d.Runtime
		return nil
	})
	switch {
	case errors.Is(err, ErrNoCode):
		fail(w, 404, "not_found")
		return
	case errors.Is(err, errForbidden):
		fail(w, 403, "not_your_delivery")
		return
	case err != nil:
		fail(w, 500, "unavailable")
		return
	}
	if in.Result == "sent" {
		s.Seen.Runtime(ackRuntime)
	}
	state := map[string]string{"sent": "sent", "failed": "failed"}[in.Result]
	if err := s.Store.SetDeliveryState(r.Context(), in.WakeID, state); err != nil {
		s.log().Warn("companion ack: mirror", "wake_id", in.WakeID, "err", err)
	}
	if in.Presence != nil {
		_ = s.savePresence(r.Context(), device, *in.Presence)
	}
	w.WriteHeader(204)
}

var errForbidden = errors.New("forbidden")

// Mirror copies a companion-route delivery into the store the companion
// listens to. Wire it as wake.Dispatcher.Mirror.
func (s *Service) Mirror(ctx context.Context, d store.Delivery) {
	var dev, session, digest string
	s.State.View(func(st *store.State) {
		dev = st.RuntimeDevices[d.Runtime]
		project := ""
		if cfg, ok := s.Config.Agent(d.Agent); ok {
			project = cfg.Project
		}
		digest, _ = st.WakeText(&d, project)
		if a := st.Agents[d.Agent]; a != nil {
			session = a.Session
		}
	})
	if rt, ok := s.Config.Runtime(d.Runtime); ok && rt.Device != "" {
		dev = rt.Device
	}
	if dev == "" {
		s.log().Warn("mirror: no paired device for runtime", "runtime", d.Runtime, "wake_id", d.WakeID)
		return
	}
	err := s.Store.MirrorDelivery(ctx, MirroredDelivery{WakeID: d.WakeID, Coordinator: d.Agent, Runtime: d.Runtime, Route: d.Route,
		Device: dev, State: d.State,
		Attempts: d.Attempts, Session: session, Created: d.Created, Digest: digest})
	if err != nil {
		s.log().Error("mirror delivery", "wake_id", d.WakeID, "err", err)
	}
}

// CancelDeliveries marks mirrored pending deliveries as skipped so a paired PC
// stops trying to deliver wakes to a deregistered coordinator.
func (s *Service) CancelDeliveries(ctx context.Context, wakeIDs []string) {
	if s == nil || s.Store == nil {
		return
	}
	for _, wid := range wakeIDs {
		if err := s.Store.SetDeliveryState(ctx, wid, "skipped"); err != nil {
			s.log().Warn("cancel mirrored delivery", "wake_id", wid, "err", err)
		}
	}
}

var pageTmpl = serverpage.Page("pair", `{{template "head" .Title}}{{template "pclink"}}
<h1>{{.Title}}</h1>
{{if .Text}}<p>{{.Text}}</p>{{end}}
{{if .Error}}<p class="err" role="alert">{{.Error}}</p>{{end}}
{{if .Ask}}<form method="post" action="/pair/approve" class="acts">
<input type="hidden" name="device" value="{{.Pair.Device}}"><input type="hidden" name="challenge" value="{{.Pair.Challenge}}"><input type="hidden" name="name" value="{{.Pair.Name}}">
<button class="btn fill" name="action" value="approve" autofocus>Connect</button><button class="btn" name="action" value="cancel">Cancel</button>
</form>{{end}}
{{if .SignIn}}<div class="acts"><a class="btn fill" href="{{.SignIn}}">Sign in</a></div>{{end}}
{{template "foot"}}`)

// ControlCmds are the commands the web may send to a paired PC (the
// companion's control route).
var ControlCmds = map[string]bool{"connect_apps": true, "quiet_on": true, "quiet_off": true, "pause": true, "resume": true, "update": true}

// RegisterWeb adds the owner's routes for paired PCs, behind wrap (the
// session check):
//
//	GET  /api/devices                    {devices: [{id, name}]}
//	POST /api/devices/control {cmd, device?}  → 202 {wake_id, device}
func (s *Service) RegisterWeb(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	mux.Handle("GET /api/devices", wrap(http.HandlerFunc(s.devices)))
	mux.Handle("POST /api/devices/control", wrap(http.HandlerFunc(s.sendControl)))
}

func (s *Service) pairedDevices() []map[string]string {
	out := []map[string]string{}
	s.State.View(func(st *store.State) {
		for id, name := range st.DeviceNames {
			out = append(out, map[string]string{"id": id, "name": name})
		}
		// PCs paired before DeviceNames existed are only in RuntimeDevices.
		for _, id := range st.RuntimeDevices {
			if _, ok := st.DeviceNames[id]; !ok && !slices.ContainsFunc(out, func(m map[string]string) bool { return m["id"] == id }) {
				out = append(out, map[string]string{"id": id, "name": "PC"})
			}
		}
	})
	slices.SortFunc(out, func(a, b map[string]string) int { return strings.Compare(a["id"], b["id"]) })
	return out
}

func (s *Service) devices(w http.ResponseWriter, r *http.Request) {
	reply(w, 200, map[string]any{"devices": s.pairedDevices()})
}

func (s *Service) sendControl(w http.ResponseWriter, r *http.Request) {
	m, ok := webapp.MemberFrom(r.Context())
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only")
		return
	}
	var in struct{ Cmd, Device string }
	if !decode(w, r, &in) {
		return
	}
	if !ControlCmds[in.Cmd] {
		fail(w, 400, "unknown_cmd")
		return
	}
	devs := s.pairedDevices()
	switch {
	case in.Device == "" && len(devs) == 1:
		in.Device = devs[0]["id"]
	case in.Device == "" && len(devs) == 0:
		fail(w, 409, "no_paired_pc")
		return
	case in.Device == "":
		fail(w, 400, "pick_a_device")
		return
	}
	known := false
	for _, d := range devs {
		known = known || d["id"] == in.Device
	}
	if !known {
		fail(w, 404, "unknown_device")
		return
	}
	id, err := s.control(r.Context(), in.Device, in.Cmd)
	if err != nil {
		s.log().Error("control delivery", "err", err)
		fail(w, 503, "unavailable")
		return
	}
	s.log().Info("control sent", "cmd", in.Cmd, "device", in.Device, "by", m.ID)
	reply(w, 202, map[string]any{"wake_id": id, "device": in.Device, "cmd": in.Cmd})
}

// takeControl reports (and forgets) a control delivery sent to device.
func (s *Service) takeControl(wakeID, device string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.controls[wakeID] != device || device == "" {
		return false
	}
	delete(s.controls, wakeID)
	return true
}

// control queues one control command for a paired PC.
func (s *Service) control(ctx context.Context, device, cmd string) (string, error) {
	id := "w_ctl_" + hashCode(fmt.Sprint(device, cmd, s.now().UnixNano()))[:12]
	if err := s.Store.MirrorDelivery(ctx, MirroredDelivery{WakeID: id, Route: "control", Device: device, State: "pending",
		Cmd: cmd, Created: s.now().UTC()}); err != nil {
		return "", err
	}
	s.mu.Lock()
	if s.controls == nil {
		s.controls = map[string]string{}
	}
	s.controls[id] = device
	s.mu.Unlock()
	return id, nil
}

// ControlAll queues cmd for every paired PC (e.g. "update" after a release)
// and returns how many it reached.
func (s *Service) ControlAll(ctx context.Context, cmd string) (int, error) {
	n := 0
	for _, d := range s.pairedDevices() {
		if _, err := s.control(ctx, d["id"], cmd); err != nil {
			return n, err
		}
		n++
	}
	return n, nil
}
