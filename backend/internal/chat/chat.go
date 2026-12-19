// Package chat is dittoSPACE's Slack-style chat (spec §2.11) with
// reactions (§2.7), people and 🤖 agents as equal users (§2.8) and
// announcements (§2.9).
//
// Storage is Firestore (database "dittospace", spec §2.5):
//
//	channels/{c}                  channel, DM or group DM; seq counter
//	channels/{c}/chunks/{n}       ~200 messages per doc, permanent (chunks.go)
//	chat_state/{user}             per channel: last_read_seq, mentions, muted, starred
//	agents/{agent}                counters.chat: posts in the current hour (§5.6)
//	announcements/{id}            + receipts/{user}: the delivery log (§2.9)
//	announce_quota/{member}       announcements sent today (limit 20)
//
// Every write is by the backend. Agent wakes go through the wake pipeline
// (Waker), so depth, pair cap, self-wake and wake budgets apply unchanged.
// Plain channel chat never wakes; a mention or a DM does.
//
// Indexes: deploy/firestore.indexes.json (announcement lists only).
//
// Not in this package yet: the git archive flush of chat/<channel>/...
// (Archive renders the day files; the git writer commits them), full-text
// search (spec §2.11 search index) and file uploads.
package chat

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"log/slog"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"cloud.google.com/go/firestore"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// Limits (spec §2.9, §2.11, §5.6).
const (
	MaxText            = 4000
	MaxPage            = 50
	AgentPostsPerHour  = 60
	MaxRecipients      = 100
	AnnouncementsDaily = 20
	MaxChannelName     = 40
	MaxTopic           = 250
	MaxPins            = 50
	MaxGroupDM         = 9
)

// Errors carry the MCP error codes of spec §4.
var (
	ErrNotFound  = errors.New("not_found")
	ErrForbidden = errors.New("forbidden")
	ErrInvalid   = errors.New("invalid")
	ErrTooLarge  = errors.New("too_large")
	ErrPaused    = errors.New("paused")
	ErrBudget    = errors.New("budget_exceeded")
	ErrRate      = errors.New("rate_limited")
)

// Code maps an error from this package to its spec §4 code.
func Code(err error) string {
	for _, e := range []error{ErrNotFound, ErrForbidden, ErrInvalid, ErrTooLarge, ErrPaused, ErrBudget, ErrRate} {
		if errors.Is(err, e) {
			return e.Error()
		}
	}
	return "unavailable"
}

func errf(kind error, format string, a ...any) error {
	return fmt.Errorf("%w: %s", kind, fmt.Sprintf(format, a...))
}

// Kinds of users and channels.
const (
	KindMember = "member"
	KindAgent  = "coordinator"
	KindSystem = "system"

	ChanChannel = "channel"
	ChanDM      = "dm"
	ChanGroupDM = "group_dm"
)

// Actor is who is acting. CauseWake binds an agent's action to the wake it
// is working on (loop depth, spec §5.6).
type Actor struct {
	ID        string
	Kind      string // member | coordinator
	CauseWake string
}

func Member(id string) Actor { return Actor{ID: id, Kind: KindMember} }
func Agent(id, wakeID string) Actor {
	return Actor{ID: id, Kind: KindAgent, CauseWake: wakeID}
}

// Waker is the event pipeline (wake.Dispatcher).
type Waker interface {
	Emit(ctx context.Context, in wake.EventIn) (string, []wake.Outcome, error)
}

// Agents reports and sets agent pause state (spec §5.6). StoreAgents
// adapts the wake store.
type Agents interface {
	Paused(id string) bool
	Pause(id, reason string)
}

// Directory is the people directory (spec §2.8): members and agents in one
// id namespace, plus saved groups and collaborative-project participants.
type Directory struct {
	Members      map[string]bool
	Names        map[string]string // member id -> display name
	Agents       map[string]config.Agent
	Groups       map[string][]string // config/groups.yaml
	Participants map[string][]string // project -> participant agent ids
	// Follows, when set, says whether a coordinator follows a project like its
	// own (its project, a subscription, or one everyone subscribes to).
	Follows func(agent, project string) bool
	// Followers lists the enabled coordinators that follow a project (nil: none).
	Followers func(project string) []string
	// ProjectOf, when set, gives a coordinator's own project from live config
	// (self-registered ones included); else Agents is used.
	ProjectOf func(agent string) (string, bool)
	// Live, when set, lists the enabled coordinators from live config
	// (self-registered ones included), for group mentions; else Agents.
	Live func() []config.Agent
	// Runtimes are the configured runtimes, for @all-runtimes.
	Runtimes []config.Runtime
	// Renamed maps a coordinator's former ids (config aliases) to its current id.
	Renamed map[string]string
	// NameOf, when set, gives a member's current display name (profile name,
	// then config name, then handle). Names is the config-only fallback.
	NameOf func(id string) string
}

// DirectoryFrom builds the directory from the compiled config.
func DirectoryFrom(c *config.Config) Directory {
	d := Directory{Members: map[string]bool{}, Names: map[string]string{}, Agents: map[string]config.Agent{}, Groups: map[string][]string{}, Participants: map[string][]string{}}
	for _, m := range c.Members {
		d.Members[m.ID] = true
		d.Names[m.ID] = m.Name
	}
	for _, a := range c.AgentList() {
		if a.Enabled {
			d.Agents[a.ID] = a
		}
	}
	d.Runtimes = append([]config.Runtime(nil), c.Runtimes...)
	d.Live = func() []config.Agent {
		var out []config.Agent
		for _, a := range c.AgentList() {
			if a.Enabled {
				out = append(out, a)
			}
		}
		return out
	}
	d.Renamed = map[string]string{}
	for _, a := range c.AgentList() {
		for _, x := range a.Aliases {
			d.Renamed[x] = a.ID
		}
	}
	d.Follows = c.FollowsID
	d.ProjectOf = func(id string) (string, bool) {
		a, ok := c.Agent(id)
		return a.Project, ok
	}
	d.Followers = func(project string) []string {
		var out []string
		for _, a := range c.AgentList() {
			if a.Enabled && c.Follows(a, project) {
				out = append(out, a.ID)
			}
		}
		return out
	}
	return d
}

// Name is a member's display name.
func (d Directory) Name(id string) string {
	if d.NameOf != nil {
		return d.NameOf(id)
	}
	if n := d.Names[id]; n != "" {
		return n
	}
	return id
}

// agent returns the enabled coordinator with id, preferring live config so
// coordinators that self-registered after startup work in chat right away.
func (d Directory) agent(id string) (config.Agent, bool) {
	if d.Live != nil {
		for _, a := range d.Live() {
			if a.ID == id {
				return a, true
			}
		}
		return config.Agent{}, false
	}
	a, ok := d.Agents[id]
	return a, ok
}

// Kind returns member, agent or "" for an unknown id.
func (d Directory) Kind(id string) string {
	if d.Members[id] {
		return KindMember
	}
	if _, ok := d.agent(id); ok {
		return KindAgent
	}
	return ""
}

// Service is the chat backend.
type Service struct {
	FS  *firestore.Client
	Dir Directory
	// OnJoin records a coordinator joining or leaving a project channel (the
	// wake side reads it). nil: only the channel doc changes.
	OnJoin    func(agent, project string, joined bool) error
	Waker     Waker     // nil: no wakes (tests of storage only)
	Agents    Agents    // nil: nobody is ever paused
	Index     *Index    // nil: search off
	IndexBlob Blob      // where the index is saved (search/index.bin)
	Archive   Committer // nil: no git archive (flush is a no-op)
	Log       *slog.Logger
	Now       func() time.Time
	// Notify, when set, shows a notification card on the PCs of member
	// User (an announcement, a mention, or a paused coordinator).
	Notify func(ctx context.Context, n PCNotice)
	// Spawn, when set, asks a runtime for a new coordinator thread (@all-runtimes
	// where the project has none there); it returns the request id.
	Spawn func(ctx context.Context, r SpawnRequest) (string, error)

	spawnMu   sync.Mutex
	spawnLast map[string]time.Time   // runtime/project -> last request
	spawnHour map[string][]time.Time // runtime -> requests in the last hour

	flushMu sync.Mutex
	cache   cache

	// Stats counts chunk reads and cache hits (tests and logs).
	Stats struct{ CacheHits, ChunkReads atomic.Int64 }
}

func (s *Service) now() time.Time {
	if s.Now != nil {
		return s.Now().UTC()
	}
	return time.Now().UTC()
}

func (s *Service) log() *slog.Logger {
	if s.Log != nil {
		return s.Log
	}
	return slog.Default()
}

func newID(prefix string) string {
	b := make([]byte, 6)
	_, _ = rand.Read(b)
	return prefix + hex.EncodeToString(b)
}

func notFound(err error) bool { return status.Code(err) == codes.NotFound }

// Channel is channels/{c}.
type Channel struct {
	ID      string `firestore:"-" json:"id"`
	Kind    string `firestore:"kind" json:"kind"`
	Name    string `firestore:"name" json:"name"`
	Project string `firestore:"project,omitempty" json:"project,omitempty"`
	// Runtime: claude | codex | antigravity for the runtime channels
	// (runtimes.go): every coordinator of that runtime kind is a member.
	Runtime            string     `firestore:"runtime,omitempty" json:"runtime,omitempty"`
	Members            []string   `firestore:"members,omitempty" json:"members,omitempty"`           // dm / group_dm: who is in it
	Agents             []string   `firestore:"coordinators,omitempty" json:"coordinators,omitempty"` // channel: coordinators added besides the project's own
	Owners             []string   `firestore:"owners,omitempty" json:"owners,omitempty"`             // channel: explicit human/coordinator owners (admins, pinged by @owners)
	Seq                int64      `firestore:"seq" json:"seq"`
	LastAt             time.Time  `firestore:"last_at" json:"last_at"`
	ArchivedThroughSeq int64      `firestore:"archived_through_seq" json:"archived_through_seq"`
	DirtyDays          []string   `firestore:"dirty_days,omitempty" json:"-"` // archived days changed since (edits, deletes, reactions)
	Chunks             []ChunkRef `firestore:"chunks" json:"chunks"`          // message chunks, oldest first
	Topic              string     `firestore:"topic,omitempty" json:"topic,omitempty"`
	// WakeOn: "" or "all" = a member's plain message wakes the project's
	// coordinators; "mentions" = only @mentions wake.
	WakeOn    string    `firestore:"wake_on,omitempty" json:"wake_on,omitempty"`
	Pins      []int64   `firestore:"pins,omitempty" json:"pins,omitempty"`
	CreatedBy string    `firestore:"created_by" json:"created_by"`
	CreatedAt time.Time `firestore:"created_at" json:"created_at"`
}

// Message is channels/{c}/msgs/{seq}.
type Message struct {
	Seq          int64               `firestore:"seq" json:"seq"`
	Author       string              `firestore:"author" json:"author"`
	Kind         string              `firestore:"kind" json:"kind"` // member | coordinator | system
	Text         string              `firestore:"text" json:"text"`
	Mentions     []string            `firestore:"mentions,omitempty" json:"mentions,omitempty"`
	ThreadOf     int64               `firestore:"thread_of" json:"thread_of,omitempty"`
	AlsoChannel  bool                `firestore:"also_channel,omitempty" json:"also_channel,omitempty"`
	InChannel    bool                `firestore:"in_channel" json:"-"` // top level or also sent to channel
	ReplyCount   int                 `firestore:"reply_count" json:"reply_count"`
	LastReplyAt  *time.Time          `firestore:"last_reply_at,omitempty" json:"last_reply_at,omitempty"`
	LastReplySeq int64               `firestore:"last_reply_seq,omitempty" json:"last_reply_seq,omitempty"`
	Reactions    map[string][]string `firestore:"reactions,omitempty" json:"reactions"`
	EditedAt     *time.Time          `firestore:"edited_at,omitempty" json:"edited_at,omitempty"`
	Deleted      bool                `firestore:"deleted,omitempty" json:"deleted,omitempty"`
	At           time.Time           `firestore:"at" json:"at"`
}

func (s *Service) chanRef(id string) *firestore.DocumentRef {
	return s.FS.Collection("channels").Doc(id)
}

func (s *Service) getChannel(ctx context.Context, tx *firestore.Transaction, id string) (*Channel, error) {
	var snap *firestore.DocumentSnapshot
	var err error
	if tx != nil {
		snap, err = tx.Get(s.chanRef(id))
	} else {
		snap, err = s.chanRef(id).Get(ctx)
	}
	if notFound(err) {
		return nil, errf(ErrNotFound, "no channel %s", id)
	}
	if err != nil {
		return nil, err
	}
	var c Channel
	if err := snap.DataTo(&c); err != nil {
		return nil, err
	}
	c.ID = id
	return &c, nil
}

// Channel returns one channel if the actor may read it.
func (s *Service) Channel(ctx context.Context, a Actor, id string) (*Channel, error) {
	c, err := s.channelCached(ctx, id)
	if err != nil {
		return nil, err
	}
	if !s.canRead(a, c) {
		return nil, errf(ErrForbidden, "not in %s", id)
	}
	return c, nil
}

// --- access (spec §2.11, §3.6) ---

// canRead: open channels are readable by every member and agent; DMs only
// by their members.
func (s *Service) canRead(a Actor, c *Channel) bool {
	if c.Kind == ChanChannel {
		return a.Kind == KindMember || a.Kind == KindAgent
	}
	return contains(c.Members, a.ID)
}

// canPost: anyone posts where they can read. Channels are public, so a
// coordinator can post in any project's channel (to raise a bug or request
// there without knowing who works on it; owner, 2026-12-15), and in its DMs.
func (s *Service) canPost(a Actor, c *Channel) bool {
	return s.canRead(a, c)
}

func (s *Service) agentInChannel(agent string, c *Channel) bool {
	if c.Kind != ChanChannel {
		return contains(c.Members, agent)
	}
	if contains(c.Agents, agent) {
		return true
	}
	if c.Runtime != "" && s.Dir.RuntimeChannelOf(agent) == c.Runtime {
		return true
	}
	if c.Project != "" {
		if ag, ok := s.Dir.agent(agent); ok && ag.Project == c.Project {
			return true
		}
		if s.Dir.Follows != nil && s.Dir.Follows(agent, c.Project) {
			return true
		}
		if contains(s.Dir.Participants[c.Project], agent) {
			return true
		}
	}
	return false
}

func contains(xs []string, x string) bool {
	for _, v := range xs {
		if v == x {
			return true
		}
	}
	return false
}

func (s *Service) checkActor(a Actor) error {
	switch a.Kind {
	case KindMember:
		if !s.Dir.Members[a.ID] {
			return errf(ErrForbidden, "unknown member %s", a.ID)
		}
	case KindAgent:
		if _, ok := s.Dir.agent(a.ID); !ok {
			return errf(ErrForbidden, "unknown agent %s", a.ID)
		}
		if s.Agents != nil && s.Agents.Paused(a.ID) {
			return errf(ErrPaused, "agent %s is paused; a member must resume it", a.ID)
		}
	default:
		return errf(ErrForbidden, "bad actor kind %q", a.Kind)
	}
	return nil
}

// --- channel management ---

// ValidChannelName: lower-case letters, digits, '-' and '_', like Slack.
func ValidChannelName(n string) bool {
	if n == "" || len(n) > MaxChannelName {
		return false
	}
	for _, r := range n {
		if !(r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '-' || r == '_') {
			return false
		}
	}
	return n != "dm" && !strings.HasPrefix(n, "dm~") && !strings.HasPrefix(n, "gdm~")
}

// CreateChannel makes an open channel (members only). project ties it to a
// project, so that project's agent belongs to it.
func (s *Service) CreateChannel(ctx context.Context, a Actor, name, project, topic string) (*Channel, error) {
	if a.Kind != KindMember {
		return nil, errf(ErrForbidden, "only members create channels")
	}
	if err := s.checkActor(a); err != nil {
		return nil, err
	}
	name = strings.TrimPrefix(strings.ToLower(strings.TrimSpace(name)), "#")
	if !ValidChannelName(name) {
		return nil, errf(ErrInvalid, "channel name must be 1-%d of a-z 0-9 - _", MaxChannelName)
	}
	if len(topic) > MaxTopic {
		return nil, errf(ErrTooLarge, "topic over %d bytes", MaxTopic)
	}
	now := s.now()
	c := &Channel{ID: name, Kind: ChanChannel, Name: name, Project: project, Topic: topic, Owners: []string{a.ID}, WakeOn: WakeOnMentions, CreatedBy: a.ID, CreatedAt: now, LastAt: now}
	_, err := s.chanRef(name).Create(ctx, c)
	if status.Code(err) == codes.AlreadyExists {
		return nil, errf(ErrInvalid, "channel %s exists", name)
	}
	if err == nil {
		s.forget(name)
	}
	return c, err
}

// EnsureChannel creates a system channel (#general, one per project) if it
// does not exist. Idempotent; used at start-up and by config sync.
func (s *Service) EnsureChannel(ctx context.Context, name, project, topic string) error {
	if !ValidChannelName(name) {
		return errf(ErrInvalid, "bad channel name %q", name)
	}
	now := s.now()
	wakeOn := ""
	if name == "general" {
		wakeOn = WakeOnMentions
	}
	_, err := s.chanRef(name).Create(ctx, &Channel{Kind: ChanChannel, Name: name, Project: project, Topic: topic, WakeOn: wakeOn, CreatedBy: KindSystem, CreatedAt: now, LastAt: now})
	if status.Code(err) == codes.AlreadyExists {
		return nil
	}
	if err == nil {
		s.forget(name)
	}
	return err
}

// EnsureGeneralChannel ensures #general exists as a mentions-only channel with
// no subscribed coordinators (owner 2026-12-18). Plain messages in #general
// alert no one; use @id, @all, @all-coordinators, or @all-runtimes.
func (s *Service) EnsureGeneralChannel(ctx context.Context) error {
	if err := s.EnsureChannel(ctx, "general", "", ""); err != nil {
		return err
	}
	snap, err := s.chanRef("general").Get(ctx)
	if err != nil {
		return err
	}
	var updates []firestore.Update
	if w, _ := snap.DataAt("wake_on"); w != WakeOnMentions {
		updates = append(updates, firestore.Update{Path: "wake_on", Value: WakeOnMentions})
	}
	if raw, err := snap.DataAt("coordinators"); err == nil {
		if xs, ok := raw.([]any); ok && len(xs) > 0 {
			updates = append(updates, firestore.Update{Path: "coordinators", Value: []string{}})
		}
	}
	if len(updates) == 0 {
		return nil
	}
	defer s.forget("general")
	_, err = s.chanRef("general").Update(ctx, updates)
	return err
}

// DMID is the channel id of a DM or group DM between users (sorted, so
// the same set always maps to the same channel).
func DMID(users []string) (string, string) {
	u := uniqSorted(users)
	if len(u) == 2 {
		return "dm~" + strings.Join(u, "~"), ChanDM
	}
	return "gdm~" + strings.Join(u, "~"), ChanGroupDM
}

func uniqSorted(xs []string) []string {
	m := map[string]bool{}
	var out []string
	for _, x := range xs {
		if x != "" && !m[x] {
			m[x] = true
			out = append(out, x)
		}
	}
	sort.Strings(out)
	return out
}

// OpenDM returns (creating if needed) the DM between the actor and others.
// Any user may DM any user, people and agents alike (spec §2.11, §4).
func (s *Service) OpenDM(ctx context.Context, a Actor, others []string) (*Channel, error) {
	if err := s.checkActor(a); err != nil {
		return nil, err
	}
	others = append([]string(nil), others...)
	for i, u := range others {
		if id, ok := s.Dir.Renamed[u]; ok {
			others[i] = id
		}
	}
	users := uniqSorted(append([]string{a.ID}, others...))
	if len(users) < 2 {
		return nil, errf(ErrInvalid, "a DM needs at least one other user")
	}
	if len(users) > MaxGroupDM {
		return nil, errf(ErrInvalid, "a group DM has at most %d users", MaxGroupDM)
	}
	for _, u := range users {
		if s.Dir.Kind(u) == "" {
			return nil, errf(ErrNotFound, "no user %s", u)
		}
	}
	id, kind := DMID(users)
	now := s.now()
	c := &Channel{ID: id, Kind: kind, Name: strings.Join(users, ", "), Members: users, CreatedBy: a.ID, CreatedAt: now, LastAt: now}
	_, err := s.chanRef(id).Create(ctx, c)
	if status.Code(err) == codes.AlreadyExists {
		return s.getChannel(ctx, nil, id)
	}
	if err != nil {
		return nil, err
	}
	return c, nil
}

// AddAgent adds a coordinator to a project channel (a member's action).
func (s *Service) AddAgent(ctx context.Context, a Actor, channel, agent string) error {
	return s.Join(ctx, a, channel, agent, true)
}

// Join adds (join) or removes a coordinator from a project channel's members.
// Membership is the "actively working on it" flag (owner, 2026-12-15): members
// get the project's broadcast wakes (channel posts, new items). Anyone can
// still read and post in any channel, and mentions, DMs and assignments wake
// anyone. A coordinator joins or leaves for itself; a member can do it for any
// coordinator. A project's own coordinators are always members.
func (s *Service) Join(ctx context.Context, a Actor, channel, agent string, join bool) error {
	if a.Kind == KindAgent {
		agent = a.ID
	} else if a.Kind != KindMember {
		return errf(ErrForbidden, "unknown actor")
	}
	own, known := s.Dir.AgentProject(agent)
	if !known {
		return errf(ErrNotFound, "no coordinator %s", agent)
	}
	c, err := s.getChannel(ctx, nil, channel)
	if err != nil {
		return err
	}
	if c.Kind == ChanChannel && c.Runtime != "" {
		if s.Dir.RuntimeChannelOf(agent) != c.Runtime {
			return errf(ErrInvalid, "#%s is only for %s coordinators", c.Name, c.Runtime)
		}
		if join {
			return nil
		}
		return errf(ErrForbidden, "%s is a %s coordinator and always a member of #%s", agent, c.Runtime, c.Name)
	}
	if c.Kind != ChanChannel || c.Project == "" {
		return errf(ErrInvalid, "only project channels can be joined; #%s has no project", c.Name)
	}
	if own == c.Project {
		if join {
			return nil
		}
		return errf(ErrForbidden, "%s is %s's own coordinator and always a member", agent, c.Project)
	}
	var op any = firestore.ArrayUnion(agent)
	if !join {
		op = firestore.ArrayRemove(agent)
	}
	if _, err := s.chanRef(c.ID).Update(ctx, []firestore.Update{{Path: "coordinators", Value: op}}); err != nil {
		return err
	}
	s.forget(c.ID)
	if s.OnJoin != nil {
		if err := s.OnJoin(agent, c.Project, join); err != nil {
			return err
		}
	}
	return nil
}

// RemoveCoordinator drops a deregistered coordinator from every channel's
// coordinators array and deletes its chat counter and read-state docs.
func (s *Service) RemoveCoordinator(ctx context.Context, agent string) {
	if s == nil || s.FS == nil || agent == "" {
		return
	}
	chans, err := s.listChannels(ctx, s.FS.Collection("channels").Where("coordinators", "array-contains", agent))
	if err != nil {
		s.log().Warn("chat: list joined channels on deregister", "coordinator", agent, "err", err)
	} else {
		for _, c := range chans {
			if _, err := s.chanRef(c.ID).Update(ctx, []firestore.Update{{Path: "coordinators", Value: firestore.ArrayRemove(agent)}}); err != nil && status.Code(err) != codes.NotFound {
				s.log().Warn("chat: remove coordinator from channel", "coordinator", agent, "channel", c.ID, "err", err)
			}
			s.forget(c.ID)
		}
	}
	if _, err := s.FS.Collection("coordinators").Doc(agent).Delete(ctx); err != nil && status.Code(err) != codes.NotFound {
		s.log().Warn("chat: delete coordinator doc", "coordinator", agent, "err", err)
	}
	if _, err := s.FS.Collection("chat_state").Doc(agent).Delete(ctx); err != nil && status.Code(err) != codes.NotFound {
		s.log().Warn("chat: delete chat_state doc", "coordinator", agent, "err", err)
	}
}

// SetTopic sets a channel topic (members only).
func (s *Service) SetTopic(ctx context.Context, a Actor, channel, topic string) error {
	if a.Kind != KindMember {
		return errf(ErrForbidden, "only members set topics")
	}
	if len(topic) > MaxTopic {
		return errf(ErrTooLarge, "topic over %d bytes", MaxTopic)
	}
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	_, err = s.chanRef(c.ID).Update(ctx, []firestore.Update{{Path: "topic", Value: topic}})
	s.forget(c.ID)
	return err
}

// Pin or unpin a message (anyone who may post there).
func (s *Service) Pin(ctx context.Context, a Actor, channel string, seq int64, pin bool) error {
	if err := s.checkActor(a); err != nil {
		return err
	}
	defer s.forget(channel)
	return s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		c, err := s.getChannel(ctx, tx, channel)
		if err != nil {
			return err
		}
		if !s.canPost(a, c) {
			return errf(ErrForbidden, "cannot pin in %s", channel)
		}
		if seq < 1 || seq > c.Seq {
			return errf(ErrNotFound, "no message %d", seq)
		}
		var v any = firestore.ArrayRemove(seq)
		if pin {
			if len(c.Pins) >= MaxPins {
				return errf(ErrInvalid, "at most %d pins", MaxPins)
			}
			v = firestore.ArrayUnion(seq)
		}
		return tx.Update(s.chanRef(channel), []firestore.Update{{Path: "pins", Value: v}})
	})
}

// Resolve maps a typed @word to a user id: exact id first, then the id or
// display name compared without case (so @Sam finds sam).
func (d Directory) Resolve(word string) (string, bool) {
	if word == "" {
		return "", false
	}
	for old, id := range d.Renamed {
		if strings.EqualFold(old, word) && d.Kind(id) != "" {
			return id, true // @old-id still reaches the renamed coordinator
		}
	}
	if d.Kind(word) != "" {
		return word, true
	}
	for id := range d.Members {
		if strings.EqualFold(id, word) || strings.EqualFold(d.Name(id), word) {
			return id, true
		}
	}
	for _, ag := range d.liveAgents() {
		if strings.EqualFold(ag.ID, word) {
			return ag.ID, true
		}
	}
	return "", false
}

// Channel wake settings (Channel.WakeOn).
const (
	WakeOnAll      = "all"
	WakeOnMentions = "mentions"
)

// SetOwners replaces a channel's explicit owner/admin list (members only).
// Owners may include multiple humans and/or coordinators; all are notified by @owners.
func (s *Service) SetOwners(ctx context.Context, a Actor, channel string, owners []string) error {
	if a.Kind != KindMember {
		return errf(ErrForbidden, "only members change channel owners")
	}
	if err := s.checkActor(a); err != nil {
		return err
	}
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	if c.Kind != ChanChannel {
		return errf(ErrInvalid, "only open channels have owners")
	}
	resolved := make([]string, 0, len(owners))
	for _, raw := range owners {
		u := strings.TrimPrefix(strings.TrimSpace(raw), "@")
		if u == "" {
			continue
		}
		if id, ok := s.Dir.Renamed[u]; ok {
			u = id
		}
		if s.Dir.Kind(u) == "" {
			return errf(ErrNotFound, "no user %s", u)
		}
		resolved = append(resolved, u)
	}
	resolved = uniqSorted(resolved)
	if resolved == nil {
		resolved = []string{}
	}
	_, err = s.chanRef(c.ID).Update(ctx, []firestore.Update{{Path: "owners", Value: resolved}})
	s.forget(c.ID)
	return err
}

// SetWakeOn is kept for API compatibility; plain channel wakeups are disabled
// (owner 2026-12-19), so only WakeOnMentions is accepted.
func (s *Service) SetWakeOn(ctx context.Context, a Actor, channel, mode string) error {
	if a.Kind != KindMember {
		return errf(ErrForbidden, "only members change wake settings")
	}
	if mode != WakeOnAll && mode != WakeOnMentions {
		return errf(ErrInvalid, "wake_on must be all or mentions")
	}
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	if c.Kind != ChanChannel {
		return errf(ErrInvalid, "wake_on is for channels")
	}
	if mode == WakeOnAll {
		return errf(ErrInvalid, "plain channel wakeups are disabled; use @owners, @name, or @all to notify")
	}
	_, err = s.chanRef(c.ID).Update(ctx, []firestore.Update{{Path: "wake_on", Value: mode}})
	s.forget(c.ID)
	return err
}

// EnsureProjectChannel makes sure project id has its main channel: id
// channels/{id}, named after the project id, with project set, so posts there
// reach the project's coordinators and followers. A channel of that name made
// before (by hand, or before projects were linked) is attached to the project.
func (s *Service) EnsureProjectChannel(ctx context.Context, id string) error {
	if !ValidChannelName(id) {
		return errf(ErrInvalid, "project %q has no valid channel name", id)
	}
	if err := s.EnsureChannel(ctx, id, id, ""); err != nil {
		return err
	}
	snap, err := s.chanRef(id).Get(ctx)
	if err != nil {
		return err
	}
	if p, _ := snap.DataAt("project"); p == id {
		return nil
	}
	if k, _ := snap.DataAt("kind"); k != ChanChannel {
		return errf(ErrInvalid, "channel %q is not a channel", id)
	}
	defer s.forget(id)
	_, err = s.chanRef(id).Update(ctx, []firestore.Update{{Path: "project", Value: id}})
	return err
}

// PCNotice is a notification card for one member's PCs (pairing.Notice).
type PCNotice struct {
	User                         string
	Kind, Title, Body, Ref, Link string
	Coordinator                  string // 🤖 on the card
	Detail                       string
}

func (s *Service) notify(ctx context.Context, n PCNotice) {
	if s.Notify != nil {
		s.Notify(ctx, n)
	}
}

// PausedNotice is the card for a coordinator that dittoSPACE paused. User
// is empty: it goes to the owner.
func PausedNotice(agent, reason string) PCNotice {
	return PCNotice{Kind: "paused", Title: agent + " is paused", Coordinator: agent, Ref: agent, Link: "/coordinators",
		Body: strings.ToUpper(reason[:1]) + reason[1:] + ". Its events wait until you resume it."}
}

// AgentProject returns a coordinator's own project and whether it is known.
func (d Directory) AgentProject(id string) (string, bool) {
	if d.ProjectOf != nil {
		return d.ProjectOf(id)
	}
	a, ok := d.agent(id)
	return a.Project, ok
}
