package chat

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/gob"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
)

// Search index (spec §2.11): an in-memory word index over chat messages,
// saved as one gzip+gob object (search/index.bin in Cloud Storage via a
// Blob) after each archive flush and loaded once at cold start, so search
// costs no Firestore reads. Missing or corrupt: rebuilt from the git
// archive plus any messages not yet archived.

// Blob is one stored object (store.GCSPersister fits).
type Blob interface {
	Load() ([]byte, error)
	Save([]byte) error
}

// Doc is one indexed message.
type Doc struct {
	Channel  string
	Seq      int64
	Author   string
	At       time.Time
	ThreadOf int64
	Text     string
	HasLink  bool
	Mentions []string // ids @mentioned (empty in docs indexed before 2026-12-15 18:00)
}

// Hit is one search result.
type Hit struct {
	Channel  string    `json:"channel"`
	Seq      int64     `json:"seq"`
	ThreadOf int64     `json:"thread_of,omitempty"`
	Author   string    `json:"author"`
	At       time.Time `json:"at"`
	Snippet  string    `json:"snippet"`
}

// Index is safe for concurrent use.
type Index struct {
	mu    sync.RWMutex
	docs  map[string]*Doc
	posts map[string]map[string]bool // word -> doc keys
	dirty bool
}

func NewIndex() *Index { return &Index{docs: map[string]*Doc{}, posts: map[string]map[string]bool{}} }

func docKey(c string, seq int64) string { return c + "/" + itoa(seq) }

func itoa(n int64) string {
	var b [20]byte
	i := len(b)
	if n == 0 {
		return "0"
	}
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	return string(b[i:])
}

// Words splits text into lower-case index words (letters and digits).
func Words(s string) []string {
	f := strings.FieldsFunc(strings.ToLower(s), func(r rune) bool { return !unicode.IsLetter(r) && !unicode.IsDigit(r) })
	seen := map[string]bool{}
	out := f[:0]
	for _, w := range f {
		if len(w) >= 2 && len(w) <= 40 && !seen[w] {
			seen[w] = true
			out = append(out, w)
		}
	}
	return out
}

// Put adds or replaces a message; a deleted message is removed.
func (x *Index) Put(channel string, m *Message) {
	x.mu.Lock()
	defer x.mu.Unlock()
	x.removeLocked(docKey(channel, m.Seq))
	if m.Deleted || m.Kind == KindSystem || m.Text == "" {
		return
	}
	x.addLocked(&Doc{Channel: channel, Seq: m.Seq, Author: m.Author, At: m.At, ThreadOf: m.ThreadOf, Text: m.Text,
		HasLink: strings.Contains(m.Text, "http://") || strings.Contains(m.Text, "https://"), Mentions: m.Mentions})
}

func (x *Index) addLocked(d *Doc) {
	k := docKey(d.Channel, d.Seq)
	x.docs[k] = d
	for _, w := range Words(d.Text + " " + d.Author) {
		if x.posts[w] == nil {
			x.posts[w] = map[string]bool{}
		}
		x.posts[w][k] = true
	}
	x.dirty = true
}

func (x *Index) removeLocked(k string) {
	d := x.docs[k]
	if d == nil {
		return
	}
	for _, w := range Words(d.Text + " " + d.Author) {
		delete(x.posts[w], k)
		if len(x.posts[w]) == 0 {
			delete(x.posts, w)
		}
	}
	delete(x.docs, k)
	x.dirty = true
}

// Len is the number of indexed messages.
func (x *Index) Len() int {
	x.mu.RLock()
	defer x.mu.RUnlock()
	return len(x.docs)
}

// Query is a parsed search with Slack filters.
type Query struct {
	Terms         []string
	In, From      string
	Before, After time.Time
	HasLink       bool
}

// ParseQuery reads `in:#c from:@u before:2026-12-01 after:2026-11-01 has:link words`.
func ParseQuery(q string) Query {
	var out Query
	for _, f := range strings.Fields(q) {
		k, v, ok := strings.Cut(f, ":")
		if ok && v != "" {
			switch strings.ToLower(k) {
			case "in":
				out.In = strings.TrimPrefix(v, "#")
				continue
			case "from":
				out.From = strings.TrimPrefix(v, "@")
				continue
			case "before":
				if t, err := time.Parse("2006-01-02", v); err == nil {
					out.Before = t
					continue
				}
			case "after":
				if t, err := time.Parse("2006-01-02", v); err == nil {
					out.After = t.Add(24 * time.Hour)
					continue
				}
			case "has":
				if strings.ToLower(v) == "link" {
					out.HasLink = true
					continue
				}
			}
		}
		out.Terms = append(out.Terms, Words(f)...)
	}
	return out
}

// Search returns the newest matches the reader may see. Each term matches
// words that start with it.
func (x *Index) Search(q Query, canRead func(channel string) bool, limit int) []Hit {
	x.mu.RLock()
	defer x.mu.RUnlock()
	var cand map[string]bool
	for _, t := range q.Terms {
		m := map[string]bool{}
		for w, ks := range x.posts {
			if strings.HasPrefix(w, t) {
				for k := range ks {
					if cand == nil || cand[k] {
						m[k] = true
					}
				}
			}
		}
		cand = m
		if len(cand) == 0 {
			return []Hit{}
		}
	}
	var docs []*Doc
	consider := func(d *Doc) {
		if q.In != "" && d.Channel != q.In {
			return
		}
		if q.From != "" && d.Author != q.From {
			return
		}
		if !q.Before.IsZero() && !d.At.Before(q.Before) {
			return
		}
		if !q.After.IsZero() && d.At.Before(q.After) {
			return
		}
		if q.HasLink && !d.HasLink {
			return
		}
		if !canRead(d.Channel) {
			return
		}
		docs = append(docs, d)
	}
	if cand == nil {
		for _, d := range x.docs {
			consider(d)
		}
	} else {
		for k := range cand {
			consider(x.docs[k])
		}
	}
	sort.Slice(docs, func(i, j int) bool { return docs[i].At.After(docs[j].At) })
	if len(docs) > limit {
		docs = docs[:limit]
	}
	hits := make([]Hit, 0, len(docs))
	for _, d := range docs {
		hits = append(hits, Hit{Channel: d.Channel, Seq: d.Seq, ThreadOf: d.ThreadOf, Author: d.Author, At: d.At, Snippet: snippet(d.Text, q.Terms)})
	}
	return hits
}

func snippet(text string, terms []string) string {
	const width = 160
	r := []rune(text)
	if len(r) <= width {
		return text
	}
	start := 0
	low := strings.ToLower(text)
	for _, t := range terms {
		if i := strings.Index(low, t); i >= 0 {
			start = len([]rune(low[:i])) - width/3
			break
		}
	}
	if start < 0 {
		start = 0
	}
	if start+width > len(r) {
		start = len(r) - width
	}
	s := string(r[start : start+width])
	if start > 0 {
		s = "…" + s
	}
	if start+width < len(r) {
		s += "…"
	}
	return s
}

// Marshal / Unmarshal the index as gzip+gob (binary; never JSON).
func (x *Index) Marshal() ([]byte, error) {
	x.mu.RLock()
	docs := make([]Doc, 0, len(x.docs))
	for _, d := range x.docs {
		docs = append(docs, *d)
	}
	x.mu.RUnlock()
	var buf bytes.Buffer
	zw := gzip.NewWriter(&buf)
	if err := gob.NewEncoder(zw).Encode(docs); err != nil {
		return nil, err
	}
	if err := zw.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func UnmarshalIndex(b []byte) (*Index, error) {
	zr, err := gzip.NewReader(bytes.NewReader(b))
	if err != nil {
		return nil, err
	}
	var docs []Doc
	if err := gob.NewDecoder(zr).Decode(&docs); err != nil {
		return nil, err
	}
	x := NewIndex()
	for i := range docs {
		x.addLocked(&docs[i])
	}
	x.dirty = false
	return x, nil
}

// --- Service side ---

// MaxHits caps search results (spec §4 chat_search: ≤ 20; the web asks up to 50).
const MaxHits = 50

// Search runs a Slack-style query over the chat the actor may read.
func (s *Service) Search(ctx context.Context, a Actor, q string, limit int) ([]Hit, error) {
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user")
	}
	if s.Index == nil {
		return nil, errf(ErrInvalid, "search is not available yet")
	}
	if strings.TrimSpace(q) == "" {
		return []Hit{}, nil
	}
	if limit <= 0 || limit > MaxHits {
		limit = 20
	}
	return s.Index.Search(ParseQuery(q), func(c string) bool { return canReadID(a, c) }, limit), nil
}

// canReadID decides access from the channel id alone: open channels are
// readable by every user, DMs only by the users named in their id.
func canReadID(a Actor, c string) bool {
	if !strings.HasPrefix(c, "dm~") && !strings.HasPrefix(c, "gdm~") {
		return true
	}
	parts := strings.Split(c, "~")
	return contains(parts[1:], a.ID)
}

// SaveIndex writes the index to its blob if it changed.
func (s *Service) SaveIndex() error {
	if s.Index == nil || s.IndexBlob == nil {
		return nil
	}
	s.Index.mu.RLock()
	dirty := s.Index.dirty
	s.Index.mu.RUnlock()
	if !dirty {
		return nil
	}
	b, err := s.Index.Marshal()
	if err != nil {
		return err
	}
	if err := s.IndexBlob.Save(b); err != nil {
		return err
	}
	s.Index.mu.Lock()
	s.Index.dirty = false
	s.Index.mu.Unlock()
	return nil
}

func (s *Service) indexPut(channel string, m *Message) {
	if s.Index != nil {
		s.Index.Put(channel, m)
	}
}
