package chat

import (
	"context"
	"sort"
	"strings"
	"time"
)

// Personal chat views (Slack's Threads and Mentions), served from the search
// index in memory: no Firestore reads.

// ThreadHit is one thread a user is in.
type ThreadHit struct {
	Channel     string    `json:"channel"`
	Seq         int64     `json:"seq"` // the root message
	Author      string    `json:"author"`
	Snippet     string    `json:"snippet"`
	Replies     int       `json:"replies"`
	LastReplyAt time.Time `json:"last_reply_at"`
	LastAuthor  string    `json:"last_author"`
}

func mentionsUser(d *Doc, user string) bool {
	if len(d.Mentions) > 0 {
		return contains(d.Mentions, user) || contains(d.Mentions, GroupAll)
	}
	// Docs indexed before mentions were stored: an @id in the text.
	t := strings.ToLower(d.Text)
	u := "@" + strings.ToLower(user)
	for i := strings.Index(t, u); i >= 0; {
		end := i + len(u)
		if (i == 0 || !isIDByte(t[i-1])) && (end == len(t) || !isIDByte(t[end])) {
			return true
		}
		j := strings.Index(t[end:], u)
		if j < 0 {
			break
		}
		i = end + j
	}
	return false
}

// Mentions lists the newest messages that @mention a (real @mentions only,
// like Slack's Mentions view), newest first.
func (s *Service) Mentions(ctx context.Context, a Actor, limit int) ([]Hit, error) {
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user")
	}
	if s.Index == nil {
		return nil, errf(ErrInvalid, "mentions need the search index, which is off on this server")
	}
	if limit <= 0 || limit > MaxHits {
		limit = 50
	}
	owned := map[string]bool{}
	if s.FS != nil {
		if open, err := s.openChannelsCached(ctx); err == nil {
			for _, c := range open {
				if contains(s.ownersOf(c), a.ID) {
					owned[c.ID] = true
				}
			}
		}
	}
	x := s.Index
	x.mu.RLock()
	defer x.mu.RUnlock()
	var docs []*Doc
	for _, d := range x.docs {
		if d.Author != a.ID && canReadID(a, d.Channel) && (mentionsUser(d, a.ID) || (contains(d.Mentions, GroupOwners) && owned[d.Channel])) {
			docs = append(docs, d)
		}
	}
	sort.Slice(docs, func(i, j int) bool { return docs[i].At.After(docs[j].At) })
	if len(docs) > limit {
		docs = docs[:limit]
	}
	out := make([]Hit, 0, len(docs))
	for _, d := range docs {
		out = append(out, Hit{Channel: d.Channel, Seq: d.Seq, ThreadOf: d.ThreadOf, Author: d.Author, At: d.At, Snippet: snippet(d.Text, nil)})
	}
	return out, nil
}

// Threads lists the threads a started or replied in, most recent reply first.
func (s *Service) Threads(ctx context.Context, a Actor, limit int) ([]ThreadHit, error) {
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user")
	}
	if s.Index == nil {
		return nil, errf(ErrInvalid, "threads need the search index, which is off on this server")
	}
	if limit <= 0 || limit > MaxHits {
		limit = 50
	}
	x := s.Index
	x.mu.RLock()
	defer x.mu.RUnlock()
	type agg struct {
		replies int
		last    *Doc
		mine    bool
	}
	threads := map[string]*agg{}
	for _, d := range x.docs {
		if d.ThreadOf <= 0 || !canReadID(a, d.Channel) {
			continue
		}
		k := docKey(d.Channel, d.ThreadOf)
		t := threads[k]
		if t == nil {
			t = &agg{}
			threads[k] = t
		}
		t.replies++
		if t.last == nil || d.At.After(t.last.At) {
			t.last = d
		}
		if d.Author == a.ID {
			t.mine = true
		}
	}
	var out []ThreadHit
	for k, t := range threads {
		root := x.docs[k]
		if !t.mine && (root == nil || root.Author != a.ID) {
			continue
		}
		h := ThreadHit{Channel: t.last.Channel, Seq: t.last.ThreadOf, Replies: t.replies, LastReplyAt: t.last.At, LastAuthor: t.last.Author}
		if root != nil {
			h.Author, h.Snippet = root.Author, snippet(root.Text, nil)
		}
		out = append(out, h)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].LastReplyAt.After(out[j].LastReplyAt) })
	if len(out) > limit {
		out = out[:limit]
	}
	return out, nil
}
