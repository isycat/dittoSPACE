// Package store is the stub's stand-in for the Firestore collections the
// proofs touch (spec §2.5): agents, events, inbox, deliveries, oauth_grants
// and sys/auth. All state sits behind one mutex; Update runs a function as a
// transaction. If a path is set, every committed Update is written to a YAML
// snapshot so a restart keeps grants and tokens (needed for the 70-minute
// refresh check in proof 2).
//
// This is deliberately not Firestore: no cloud resource is created until the
// owner approves one. A Firestore implementation replaces this package's
// internals later; callers only use View and Update.
package store

import (
	"os"
	"path/filepath"
	"sync"
	"time"

	"gopkg.in/yaml.v3"
)

type Grant struct {
	ID          string    `yaml:"id"`
	ClientID    string    `yaml:"client_id"`
	ClientName  string    `yaml:"client_name"`
	Runtime     string    `yaml:"runtime"`
	RefreshHash string    `yaml:"refresh_hash"`
	OldHashes   []string  `yaml:"old_hashes,omitempty"` // rotated-out refresh tokens; reuse revokes the grant
	Revoked     bool      `yaml:"revoked"`
	Created     time.Time `yaml:"created"`
	LastUsed    time.Time `yaml:"last_used"`
}

type WakeTask struct {
	FireURL  string `yaml:"fire_url"`
	TokenEnc string `yaml:"token_enc"` // AES-GCM, base64; key from the signing secret
}

type AgentState struct {
	Status          string      `yaml:"status"` // idle | woken | working | paused
	PendingWake     string      `yaml:"pending_wake,omitempty"`
	LastWake        time.Time   `yaml:"last_wake,omitempty"`
	LastAck         time.Time   `yaml:"last_ack,omitempty"`
	LastRead        time.Time   `yaml:"last_read,omitempty"`
	Session         string      `yaml:"session,omitempty"`           // route address (Claude session id, ...)
	ClaudeProject   string      `yaml:"claude_project,omitempty"`    // claude.ai project NAME a Claude coordinator lives in
	ClaudeProjectID string      `yaml:"claude_project_id,omitempty"` // claude.ai project id (chan_...): both are stable across session swaps
	ClaudeTrigger   string      `yaml:"claude_trigger,omitempty"`    // trig_...: the coordinator's own poke-only scheduled task; firing it resumes the coordinator
	Where           string      `yaml:"where,omitempty"`
	PauseReason     string      `yaml:"pause_reason,omitempty"`
	Note            string      `yaml:"note,omitempty"`
	WakesHour       []time.Time `yaml:"wakes_hour,omitempty"` // wake timestamps in the last hour (budget)
}

type Event struct {
	ID      string `yaml:"id"`
	Type    string `yaml:"type"`
	Project string `yaml:"project"`
	Item    string `yaml:"item,omitempty"`
	Origin  string `yaml:"origin"` // human | github | agent
	Depth   int    `yaml:"depth"`
	Actor   string `yaml:"actor"`
	// Owner is set by the server alone: a human event whose actor is a member
	// with the owner role. Never derived from message text.
	Owner   bool      `yaml:"owner,omitempty"`
	Title   string    `yaml:"title"`
	Link    string    `yaml:"link,omitempty"`
	Body    string    `yaml:"body,omitempty"` // untrusted, ≤4 KB
	Targets []string  `yaml:"targets,omitempty"`
	At      time.Time `yaml:"at"`
}

type InboxEntry struct {
	EventID    string    `yaml:"event_id"`
	State      string    `yaml:"state"` // pending | returned | read
	At         time.Time `yaml:"at"`
	ReturnedAt time.Time `yaml:"returned_at,omitempty"`
	WakeID     string    `yaml:"wake_id,omitempty"`
}

type Delivery struct {
	WakeID    string    `yaml:"wake_id"`
	Agent     string    `yaml:"coordinator"`
	Runtime   string    `yaml:"runtime"`
	Route     string    `yaml:"route"`
	State     string    `yaml:"state"` // pending | sent | relayed | acked | failed | skipped
	Attempts  int       `yaml:"attempts"`
	NotBefore time.Time `yaml:"not_before,omitempty"`
	// HoldUntil: a new wake waits for the debounce window of the wake sent just
	// before it, collects events that arrive meanwhile, and is sent once.
	HoldUntil   time.Time `yaml:"hold_until,omitempty"`
	LastError   string    `yaml:"last_error,omitempty"`
	SkipReason  string    `yaml:"skip_reason,omitempty"`
	Events      []string  `yaml:"events,omitempty"`
	Inline      []string  `yaml:"inline,omitempty"` // events carried in the wake text: inbox_read with the wake id does not repeat them
	Depth       int       `yaml:"depth"`
	Created     time.Time `yaml:"created"`
	SentAt      time.Time `yaml:"sent_at,omitempty"`
	AckedAt     time.Time `yaml:"acked_at,omitempty"`
	FireSession string    `yaml:"fire_session,omitempty"` // claude_code_session_id from the fire response
}

// Profile is a member's own settings. The id (handle) never changes.
type Profile struct {
	Name       string    `yaml:"name,omitempty"`
	Status     string    `yaml:"status,omitempty"`
	Avatar     string    `yaml:"avatar,omitempty"`      // initial | provider | upload
	AvatarHash string    `yaml:"avatar_hash,omitempty"` // of the uploaded image
	Photo      string    `yaml:"photo,omitempty"`       // last provider photo URL seen
	PhotoFrom  string    `yaml:"photo_from,omitempty"`  // whose photo Photo is: google.com (sign-in picture) or github.com
	Updated    time.Time `yaml:"updated,omitempty"`
}

// State is everything the stub keeps. Maps are never nil after New.
type State struct {
	StaticTokens     map[string]string                 `yaml:"static_tokens"` // sha256 hex -> runtime
	Grants           map[string]*Grant                 `yaml:"grants"`
	WakeTasks        map[string]*WakeTask              `yaml:"wake_tasks"`                   // agent -> task
	RuntimeWakeTasks map[string]*WakeTask              `yaml:"runtime_wake_tasks,omitempty"` // Claude runtime -> its one relay routine (used when a coordinator has none of its own)
	Agents           map[string]*AgentState            `yaml:"coordinators"`
	Events           map[string]*Event                 `yaml:"events"`
	Inbox            map[string]map[string]*InboxEntry `yaml:"inbox"` // agent -> event id -> entry
	Deliveries       map[string]*Delivery              `yaml:"deliveries"`
	RuntimeDevices   map[string]string                 `yaml:"runtime_devices,omitempty"` // runtime -> paired companion device
	DeviceNames      map[string]string                 `yaml:"device_names,omitempty"`    // paired device id -> PC name
	DeviceQuiet      map[string]bool                   `yaml:"device_quiet,omitempty"`    // paired device id -> quiet mode
	Profiles         map[string]*Profile               `yaml:"profiles,omitempty"`        // member id -> what they set through /api/me
	Seen             map[string]time.Time              `yaml:"seen,omitempty"`            // "runtime:<id>" / "coordinator:<id>" -> last real use
	Claims           map[string]*ItemClaim             `yaml:"claims,omitempty"`          // "project/id" -> lease (backlog claims)
	Joined           map[string]bool                   `yaml:"joined,omitempty"`          // "coordinator|project": joined that project's channel
}

func (s *State) init() {
	if s.StaticTokens == nil {
		s.StaticTokens = map[string]string{}
	}
	if s.Grants == nil {
		s.Grants = map[string]*Grant{}
	}
	if s.WakeTasks == nil {
		s.WakeTasks = map[string]*WakeTask{}
	}
	if s.RuntimeWakeTasks == nil {
		s.RuntimeWakeTasks = map[string]*WakeTask{}
	}
	if s.Agents == nil {
		s.Agents = map[string]*AgentState{}
	}
	if s.Events == nil {
		s.Events = map[string]*Event{}
	}
	if s.Inbox == nil {
		s.Inbox = map[string]map[string]*InboxEntry{}
	}
	if s.Deliveries == nil {
		s.Deliveries = map[string]*Delivery{}
	}
	if s.DeviceNames == nil {
		s.DeviceNames = map[string]string{}
	}
	if s.DeviceQuiet == nil {
		s.DeviceQuiet = map[string]bool{}
	}
	if s.RuntimeDevices == nil {
		s.RuntimeDevices = map[string]string{}
	}
	if s.Profiles == nil {
		s.Profiles = map[string]*Profile{}
	}
	if s.Seen == nil {
		s.Seen = map[string]time.Time{}
	}
	if s.Claims == nil {
		s.Claims = map[string]*ItemClaim{}
	}
	if s.Joined == nil {
		s.Joined = map[string]bool{}
	}
}

// Agent returns the live state for an agent, creating an idle one.
func (s *State) Agent(id string) *AgentState {
	a := s.Agents[id]
	if a == nil {
		a = &AgentState{Status: "idle"}
		s.Agents[id] = a
	}
	return a
}

func (s *State) InboxOf(agent string) map[string]*InboxEntry {
	m := s.Inbox[agent]
	if m == nil {
		m = map[string]*InboxEntry{}
		s.Inbox[agent] = m
	}
	return m
}

// Persister saves and loads the YAML snapshot. Load returns nil, nil when
// there is no snapshot yet.
type Persister interface {
	Load() ([]byte, error)
	Save([]byte) error
}

// pacedPersister is optionally implemented by persisters with a per-object
// write rate limit (GCS allows at most 1 mutation/sec per object). Store
// coalesces concurrent Updates during the wait so a burst of writes becomes
// one Save containing all of them.
type pacedPersister interface {
	MinSaveInterval() time.Duration
}

type Store struct {
	mu       sync.Mutex
	saveMu   sync.Mutex
	st       State
	per      Persister
	now      func() time.Time
	sleep    func(time.Duration)
	dirtyGen uint64
	savedGen uint64
	lastSave time.Time
}

// New opens a store backed by a local file. path may be empty (memory only).
func New(path string) (*Store, error) {
	if path == "" {
		return Open(nil)
	}
	return Open(FilePersister(path))
}

// Open opens a store with any persister (nil = memory only).
func Open(p Persister) (*Store, error) {
	s := &Store{per: p, now: time.Now, sleep: time.Sleep}
	if p != nil {
		b, err := p.Load()
		if err != nil {
			return nil, err
		}
		if b != nil {
			if err := yaml.Unmarshal(b, &s.st); err != nil {
				return nil, err
			}
		}
	}
	s.st.init()
	return s, nil
}

// FilePersister keeps the snapshot in a local file (0600, atomic rename).
type FilePersister string

func (f FilePersister) Load() ([]byte, error) {
	b, err := os.ReadFile(string(f))
	if os.IsNotExist(err) {
		return nil, nil
	}
	return b, err
}

func (f FilePersister) Save(b []byte) error {
	path := string(f)
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}

// View runs f with read access. f must not keep references.
func (s *Store) View(f func(*State)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	f(&s.st)
}

// Update runs f as a transaction. If f returns an error nothing is saved.
// (The memory copy is not rolled back: callers validate before mutating,
// the same discipline a Firestore transaction needs anyway.)
//
// Persistence uses synchronous group-commit: concurrent Updates do not hold
// the state mutex during I/O, and if the persister enforces a minimum write
// interval (GCS: 1 write/sec per object), Updates arriving during the spacing
// window coalesce into one snapshot write while still remaining durable before
// Update returns.
func (s *Store) Update(f func(*State) error) error {
	s.mu.Lock()
	if err := f(&s.st); err != nil {
		s.mu.Unlock()
		return err
	}
	if s.per == nil {
		s.mu.Unlock()
		return nil
	}
	s.dirtyGen++
	myGen := s.dirtyGen
	s.mu.Unlock()
	return s.flush(myGen)
}

func (s *Store) minSaveInterval() time.Duration {
	if pp, ok := s.per.(pacedPersister); ok {
		return pp.MinSaveInterval()
	}
	return 0
}

func (s *Store) flush(myGen uint64) error {
	s.saveMu.Lock()
	defer s.saveMu.Unlock()

	s.mu.Lock()
	if s.savedGen >= myGen {
		s.mu.Unlock()
		return nil
	}
	s.mu.Unlock()

	if minInt := s.minSaveInterval(); minInt > 0 && !s.lastSave.IsZero() {
		if wait := minInt - s.now().Sub(s.lastSave); wait > 0 {
			s.sleep(wait)
		}
	}

	s.mu.Lock()
	if s.savedGen >= myGen {
		s.mu.Unlock()
		return nil
	}
	b, err := s.marshalLocked()
	gen := s.dirtyGen
	s.mu.Unlock()
	if err != nil {
		return err
	}

	err = s.per.Save(b)
	s.lastSave = s.now()
	if err != nil {
		return err
	}

	s.mu.Lock()
	if gen > s.savedGen {
		s.savedGen = gen
	}
	s.mu.Unlock()
	return nil
}

// Retention stands in for Firestore TTL (spec §2.5): events and deliveries
// older than this are dropped on save, so the snapshot stays small.
const Retention = 3 * 24 * time.Hour

func (s *Store) marshalLocked() ([]byte, error) {
	cut := s.now().Add(-Retention)
	for id, e := range s.st.Events {
		if e.At.Before(cut) {
			delete(s.st.Events, id)
		}
	}
	for id, d := range s.st.Deliveries {
		if d.Created.Before(cut) {
			delete(s.st.Deliveries, id)
		}
	}
	return yaml.Marshal(&s.st)
}

// ItemClaim is a coordinator's lease on an item (spec: claim_acquire).
type ItemClaim struct {
	By    string    `yaml:"by"`
	Until time.Time `yaml:"until"`
}

// JoinKey is the Joined map key. A coordinator that joined a project's
// channel is actively working on that project and gets its broadcast wakes
// (owner, 2026-12-15: "joining and leaving channel").
func JoinKey(coordinator, project string) string { return coordinator + "|" + project }
