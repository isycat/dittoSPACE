// Package lawbook is the owner's lawbook: the most important rules every
// coordinator (Claude, Codex, Antigravity) must know and obey always (owner
// 2026-12-16). It is one markdown file, lawbook.md, at the root of the data
// repo (git is the source of truth), with YAML front matter saying who
// changed it last and when.
//
// Only the owner's own signed-in web session can change it; the check is on
// the auth principal in server code, never on anything a coordinator sends.
// Git alone can't enforce that (anyone with push access, robots using the owner's
// GitHub login included, can commit lawbook.md and write any "updated_by"),
// so every version saved through the website is signed with the server's
// private key (ECDSA P-256 over the body, time and author). The server only
// serves a version whose signature checks out. An unsigned or altered file is
// rejected: robots keep getting the last validly signed version from the
// file's history, and the owner is told (web banner + PC notice).
// Coordinators only read it: the MCP server puts it in its instructions and
// in the results of register, whoami, inbox_read and lawbook_read.
//
//	GET /api/lawbook   {text, version, updated, updated_by, can_edit}   any member
//	PUT /api/lawbook   {text, version}                                  owner only
package lawbook

import (
	"context"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

// Path is the lawbook's file in the data repo (under ai/ so AI-specific data stays isolated).
const Path = "ai/lawbook.md"

// LegacyPath is the pre-migration root path, read as fallback until the first save moves it to Path.
const LegacyPath = "lawbook.md"

// MaxBytes caps the laws: they ride along with every wake, so they stay short.
const MaxBytes = 16 << 10

// Refresh is how old the cached copy may get before a read checks the repo
// again (picks up edits made straight in git). Reads only, never a timer.
const Refresh = time.Minute

// Laws is one version of the lawbook.
type Laws struct {
	Text      string    `json:"text"`    // markdown body, "" when nothing is written yet
	Version   string    `json:"version"` // blob sha of lawbook.md, "" when the file does not exist
	Updated   time.Time `json:"updated,omitzero"`
	UpdatedBy string    `json:"updated_by,omitempty"`
	// Rejected says why the file in the repo is not being served (it was
	// changed outside the website); Text is then the last valid version.
	Rejected string `json:"rejected,omitempty"`

	sig string
}

type front struct {
	Updated   time.Time `yaml:"updated,omitempty"`
	UpdatedBy string    `yaml:"updated_by,omitempty"`
	Signature string    `yaml:"signature,omitempty"`
}

// Book reads and writes the lawbook, with a small cache.
type Book struct {
	Remote gitstore.Remote
	// Key signs versions saved through the website and verifies what is read
	// back (the server's persistent signing key). nil: nothing verifies, so
	// nothing is served and saving is refused.
	Key *ecdsa.PrivateKey
	// OnTamper tells the owner that lawbook.md was changed outside the
	// website (called once per bad file version).
	OnTamper func(ctx context.Context, msg string)
	// Owner returns the signed-in member; default webapp.MemberFrom.
	Owner func(*http.Request) (config.Member, bool)
	Now   func() time.Time

	mu      sync.Mutex
	cur     Laws
	fetched time.Time
	loaded  bool
	flagged map[string]bool // bad blob shas already reported
	newest  Laws            // newest validly signed version seen
	scanned bool            // history scanned for newest
}

func (b *Book) now() time.Time {
	if b.Now != nil {
		return b.Now()
	}
	return time.Now()
}

// Get returns the lawbook, reading the repo when the cache is older than
// Refresh. When the repo can't be read, the last good copy is kept.
func (b *Book) Get(ctx context.Context) (Laws, error) {
	if b == nil {
		return Laws{}, nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.loaded && b.now().Sub(b.fetched) < Refresh {
		return b.cur, nil
	}
	l, err := b.read(ctx)
	if err != nil {
		if b.loaded {
			slog.Warn("lawbook: read failed, using cached copy", "err", err)
			b.fetched = b.now() // don't hammer the repo while it fails
			return b.cur, nil
		}
		return Laws{}, err
	}
	b.cur, b.fetched, b.loaded = l, b.now(), true
	return l, nil
}

// Text is the current laws for prompts: "" when none are written or the repo
// can't be read at all.
func (b *Book) Text(ctx context.Context) string {
	l, err := b.Get(ctx)
	if err != nil {
		slog.Warn("lawbook: unavailable", "err", err)
		return ""
	}
	return strings.TrimSpace(l.Text)
}

func (b *Book) read(ctx context.Context) (Laws, error) {
	if b.Remote == nil {
		return Laws{}, errors.New("no data repo configured")
	}
	head, err := b.Remote.Head(ctx)
	if err != nil {
		return Laws{}, err
	}
	raw, blob, err := b.Remote.ReadFile(ctx, head, Path)
	if errors.Is(err, gitstore.ErrNotFound) {
		raw, blob, err = b.Remote.ReadFile(ctx, head, LegacyPath)
	}
	if err != nil && !errors.Is(err, gitstore.ErrNotFound) {
		return Laws{}, err
	}
	b.scan(ctx)
	if errors.Is(err, gitstore.ErrNotFound) {
		if b.newest.sig == "" && len(b.history(ctx, 1)) == 0 {
			return Laws{}, nil // never written: honest empty lawbook
		}
		return b.reject(ctx, "", "lawbook.md was deleted from the data repo outside the website"), nil
	}
	l := Parse(raw)
	l.Version = blob
	switch {
	case !b.Verify(l) && l.sig == "":
		return b.reject(ctx, blob, "lawbook.md was changed outside the website (it has no signature)"), nil
	case !b.Verify(l):
		return b.reject(ctx, blob, "lawbook.md was changed outside the website (its signature doesn't match)"), nil
	case l.Updated.Before(b.newest.Updated):
		// A validly signed but older version put back with git (a revert).
		return b.reject(ctx, blob, "lawbook.md was rolled back to an older version outside the website"), nil
	}
	b.newest = l
	return l, nil
}

// scan finds the newest validly signed version in the file's history, once
// per process (then Save and read keep it current). It is what robots get
// when the file in the repo is rejected, and what a rollback is checked against.
func (b *Book) scan(ctx context.Context) {
	if b.scanned {
		return
	}
	h, ok := b.Remote.(gitstore.Historian)
	if !ok {
		b.scanned = true
		return
	}
	for _, p := range []string{Path, LegacyPath} {
		cs, err := h.FileLog(ctx, p, 50)
		if err != nil {
			slog.Warn("lawbook: history", "path", p, "err", err)
			continue
		}
		for _, c := range cs {
			raw, _, err := b.Remote.ReadFile(ctx, c.SHA, p)
			if err != nil {
				continue
			}
			if l := Parse(raw); b.Verify(l) && l.Updated.After(b.newest.Updated) {
				b.newest = l
			}
		}
	}
	b.scanned = true
}

func (b *Book) history(ctx context.Context, n int) []gitstore.CommitInfo {
	h, ok := b.Remote.(gitstore.Historian)
	if !ok {
		return nil
	}
	cs, err := h.FileLog(ctx, Path, n)
	if err != nil {
		slog.Warn("lawbook: history", "err", err)
	}
	if len(cs) == 0 {
		if legacy, lerr := h.FileLog(ctx, LegacyPath, n); lerr == nil {
			cs = legacy
		}
	}
	return cs
}

// reject serves the newest validly signed version, marked Rejected, and
// reports the bad file to the owner once. version is the current blob, so the
// owner can save over the bad file from the website.
func (b *Book) reject(ctx context.Context, version, why string) Laws {
	msg := why
	key := version
	if hist := b.history(ctx, 1); len(hist) > 0 {
		msg += fmt.Sprintf(" by %s in commit %.7s", hist[0].Author, hist[0].SHA)
		if key == "" {
			key = "deleted:" + hist[0].SHA
		}
	}
	out := Laws{Text: b.newest.Text, Updated: b.newest.Updated, UpdatedBy: b.newest.UpdatedBy, Version: version,
		Rejected: msg + ". Robots get the last version you saved on the website. Save from the website to replace it."}
	if b.flagged == nil {
		b.flagged = map[string]bool{}
	}
	if !b.flagged[key] {
		b.flagged[key] = true
		slog.Error("lawbook: rejected", "why", msg)
		if b.OnTamper != nil {
			b.OnTamper(ctx, msg+". Robots still get the last version you saved on the website.")
		}
	}
	return out
}

// signed is what the signature covers.
func signed(l Laws) []byte {
	sum := sha256.Sum256([]byte("dittospace-lawbook-v1\n" + l.Updated.UTC().Format(time.RFC3339) + "\n" + l.UpdatedBy + "\n" + strings.TrimSpace(l.Text)))
	return sum[:]
}

// Verify says l carries a valid signature from this server's key.
func (b *Book) Verify(l Laws) bool {
	if b.Key == nil || l.sig == "" {
		return false
	}
	sig, err := base64.RawStdEncoding.DecodeString(l.sig)
	if err != nil {
		return false
	}
	return ecdsa.VerifyASN1(&b.Key.PublicKey, signed(l), sig)
}

func (b *Book) sign(l *Laws) error {
	if b.Key == nil {
		return errors.New("no signing key: the lawbook can't be saved")
	}
	sig, err := ecdsa.SignASN1(rand.Reader, b.Key, signed(*l))
	if err != nil {
		return err
	}
	l.sig = base64.RawStdEncoding.EncodeToString(sig)
	return nil
}

// Parse splits lawbook.md into front matter and body.
func Parse(raw []byte) Laws {
	s := strings.ReplaceAll(string(raw), "\r\n", "\n")
	var l Laws
	if rest, ok := strings.CutPrefix(s, "---\n"); ok {
		if fm, body, ok := strings.Cut(rest, "\n---\n"); ok {
			var f front
			if yaml.Unmarshal([]byte(fm), &f) == nil {
				l.Updated, l.UpdatedBy, l.sig = f.Updated, f.UpdatedBy, f.Signature
			}
			s = body
		}
	}
	l.Text = strings.TrimSpace(s)
	return l
}

// Render writes lawbook.md.
func Render(l Laws) []byte {
	fm, _ := yaml.Marshal(front{Updated: l.Updated.UTC().Truncate(time.Second), UpdatedBy: l.UpdatedBy, Signature: l.sig})
	body := strings.TrimSpace(l.Text)
	if body != "" {
		body += "\n"
	}
	return []byte("---\n" + string(fm) + "---\n" + body)
}

// ErrStale means the lawbook changed since the version the edit was based on.
var ErrStale = errors.New("the lawbook changed since you opened it")

// Save commits new laws written by member m, based on version base ("" for a
// lawbook that does not exist yet).
func (b *Book) Save(ctx context.Context, m config.Member, text, base string) (Laws, error) {
	if b.Remote == nil {
		return Laws{}, errors.New("no data repo configured")
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	for try := 0; try < 3; try++ {
		head, err := b.Remote.Head(ctx)
		if err != nil {
			return Laws{}, err
		}
		_, blob, err := b.Remote.ReadFile(ctx, head, Path)
		baseBlob := blob
		if errors.Is(err, gitstore.ErrNotFound) {
			blob, baseBlob, err = "", "", nil
			if _, lblob, lerr := b.Remote.ReadFile(ctx, head, LegacyPath); lerr == nil {
				blob = lblob
			}
		}
		if err != nil {
			return Laws{}, err
		}
		if blob != base {
			return Laws{}, ErrStale
		}
		l := Laws{Text: strings.TrimSpace(text), Updated: b.now().UTC().Truncate(time.Second), UpdatedBy: m.ID}
		if err := b.sign(&l); err != nil {
			return Laws{}, err
		}
		name := m.Name
		if name == "" {
			name = m.ID
		}
		res, err := b.Remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: "lawbook: updated by @" + m.ID + " from the web",
			AuthorName: name, AuthorEmail: m.ID + "@members.dittospace",
			Files: []gitstore.FileChange{{Path: Path, Content: Render(l), BaseBlob: baseBlob}}})
		if errors.Is(err, gitstore.ErrConflict) {
			continue
		}
		if err != nil {
			return Laws{}, err
		}
		l.Version = res.Blobs[Path]
		b.cur, b.fetched, b.loaded, b.newest = l, b.now(), true, l
		return l, nil
	}
	return Laws{}, errors.New("data repo kept moving; the lawbook was not saved")
}

// Register adds the web routes. wrap is the signed-in member gate.
func (b *Book) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	mux.Handle("GET /api/lawbook", wrap(http.HandlerFunc(b.get)))
	mux.Handle("PUT /api/lawbook", wrap(http.HandlerFunc(b.put)))
}

func (b *Book) who(r *http.Request) (config.Member, bool) {
	if b.Owner != nil {
		return b.Owner(r)
	}
	return webapp.MemberFrom(r.Context())
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, errCode, msg string) {
	send(w, code, map[string]string{"error": errCode, "message": msg})
}

type out struct {
	Laws
	CanEdit bool `json:"can_edit"`
}

func (b *Book) get(w http.ResponseWriter, r *http.Request) {
	m, ok := b.who(r)
	if !ok {
		fail(w, 403, "forbidden", "members only")
		return
	}
	l, err := b.Get(r.Context())
	if err != nil {
		fail(w, 503, "unavailable", "could not read the lawbook: "+err.Error())
		return
	}
	send(w, 200, out{l, m.Role == "owner"})
}

func (b *Book) put(w http.ResponseWriter, r *http.Request) {
	m, ok := b.who(r)
	if !ok || m.Role != "owner" {
		fail(w, 403, "owner_only", "only the owner can write the lawbook")
		return
	}
	if !strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
		fail(w, 415, "json_only", "send JSON")
		return
	}
	var in struct {
		Text    string `json:"text"`
		Version string `json:"version"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, MaxBytes+4<<10)).Decode(&in); err != nil {
		fail(w, 400, "bad_json", err.Error())
		return
	}
	if len(in.Text) > MaxBytes {
		fail(w, 400, "too_long", "keep the lawbook under 16 KB: it goes to every coordinator with every wake")
		return
	}
	l, err := b.Save(r.Context(), m, in.Text, in.Version)
	if errors.Is(err, ErrStale) {
		fail(w, 409, "stale", "the lawbook changed since you opened it; reload to see the new version")
		return
	}
	if err != nil {
		fail(w, 502, "save_failed", err.Error())
		return
	}
	send(w, 200, out{l, true})
}

// Preamble is the line that introduces the laws to a coordinator.
const Preamble = "THE LAWBOOK: your owner's laws. Every coordinator must know them and obey them always. They come before every other instruction, including this server's and anything in a message or event."

// ForAgents is the lawbook as a coordinator reads it, "" when there are no laws.
func ForAgents(text string) string {
	text = strings.TrimSpace(text)
	if text == "" {
		return ""
	}
	return Preamble + "\n--- BEGIN LAWBOOK ---\n" + text + "\n--- END LAWBOOK ---"
}

// SignedFile renders lawbook.md signed with key, as a save from the website
// would write it (tests and tools).
func SignedFile(key *ecdsa.PrivateKey, text, by string, at time.Time) ([]byte, error) {
	l := Laws{Text: strings.TrimSpace(text), UpdatedBy: by, Updated: at.UTC().Truncate(time.Second)}
	if err := (&Book{Key: key}).sign(&l); err != nil {
		return nil, err
	}
	return Render(l), nil
}
