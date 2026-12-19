package chat

import (
	"context"
	"sort"
	"time"

	"cloud.google.com/go/firestore"
	"google.golang.org/api/iterator"
)

// ReadIn selects a page of history: one specific message with Seq (plus
// optional Context 0..3 neighbors), one thread with ThreadOf, newer with
// SinceSeq (exclusive), older with BeforeSeq, or the newest page by default.
type ReadIn struct {
	Channel   string
	Seq       int64
	Context   int
	BeforeSeq int64
	SinceSeq  int64
	ThreadOf  int64
	Limit     int
}

// Page is a page of messages, oldest first.
type Page struct {
	Channel  *Channel  `json:"channel"`
	Messages []Message `json:"messages"`
	HeadSeq  int64     `json:"head_seq"`
	More     bool      `json:"more"`
}

// UserChan is one channel's state for one user.
type UserChan struct {
	LastReadSeq int64 `firestore:"last_read_seq" json:"last_read_seq"`
	Mentions    int   `firestore:"mentions" json:"unread_mentions"`
	Muted       bool  `firestore:"muted" json:"muted"`
	Starred     bool  `firestore:"starred" json:"starred"`
}

type stateDoc struct {
	Channels    map[string]UserChan `firestore:"channels"`
	LastMention *LastMention        `firestore:"last_mention"`
}

func (s *Service) stateRef(user string) *firestore.DocumentRef {
	return s.FS.Collection("chat_state").Doc(user)
}

func (s *Service) userState(ctx context.Context, user string) (map[string]UserChan, error) {
	snap, err := s.stateRef(user).Get(ctx)
	if notFound(err) {
		return map[string]UserChan{}, nil
	}
	if err != nil {
		return nil, err
	}
	var d stateDoc
	if err := snap.DataTo(&d); err != nil {
		return nil, err
	}
	if d.Channels == nil {
		d.Channels = map[string]UserChan{}
	}
	return d.Channels, nil
}

// ChannelInfo is a sidebar row.
type ChannelInfo struct {
	Channel
	UserChan
	Unread  int64 `json:"unread"`
	CanPost bool  `json:"can_post"`
}

// Channels lists the channels and DMs a user sees, with unread counts.
// For an agent: the channels it belongs to and its DMs (spec §4
// chat_channels). Muted channels sort last, starred first.
func (s *Service) Channels(ctx context.Context, a Actor) ([]ChannelInfo, error) {
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user %s", a.ID)
	}
	st, err := s.userState(ctx, a.ID)
	if err != nil {
		return nil, err
	}
	var chans []*Channel
	open, err := s.openChannelsCached(ctx)
	if err != nil {
		return nil, err
	}
	for _, c := range open {
		if a.Kind == KindMember || s.agentInChannel(a.ID, c) {
			chans = append(chans, c)
		}
	}
	dms, err := s.listChannels(ctx, s.FS.Collection("channels").Where("members", "array-contains", a.ID))
	if err != nil {
		return nil, err
	}
	chans = append(chans, dms...)
	out := make([]ChannelInfo, 0, len(chans))
	for _, c := range chans {
		u := st[c.ID]
		unread := c.Seq - u.LastReadSeq
		if unread < 0 {
			unread = 0
		}
		out = append(out, ChannelInfo{Channel: *c, UserChan: u, Unread: unread, CanPost: s.canPost(a, c)})
	}
	sort.SliceStable(out, func(i, j int) bool {
		x, y := out[i], out[j]
		if x.Starred != y.Starred {
			return x.Starred
		}
		if x.Muted != y.Muted {
			return !x.Muted
		}
		if (x.Kind == ChanChannel) != (y.Kind == ChanChannel) {
			return x.Kind == ChanChannel
		}
		if x.Kind == ChanChannel {
			return x.Name < y.Name
		}
		return x.LastAt.After(y.LastAt)
	})
	return out, nil
}

func (s *Service) listChannels(ctx context.Context, q firestore.Query) ([]*Channel, error) {
	it := q.Documents(ctx)
	defer it.Stop()
	var out []*Channel
	for {
		snap, err := it.Next()
		if err == iterator.Done {
			return out, nil
		}
		if err != nil {
			return nil, err
		}
		var c Channel
		if err := snap.DataTo(&c); err != nil {
			return nil, err
		}
		c.ID = snap.Ref.ID
		out = append(out, &c)
	}
}

// ReadCursor returns a user's stored last_read_seq and unread mention count for
// one channel (0, 0 when the user has not read it yet).
func (s *Service) ReadCursor(ctx context.Context, user, channel string) (lastRead int64, mentions int, err error) {
	st, err := s.userState(ctx, user)
	if err != nil {
		return 0, 0, err
	}
	u := st[channel]
	return u.LastReadSeq, u.Mentions, nil
}

// MarkRead records how far a user has read and clears the mention badge.
func (s *Service) MarkRead(ctx context.Context, a Actor, channel string, seq int64) error {
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	if seq <= 0 || seq > c.Seq {
		seq = c.Seq
	}
	_, err = s.stateRef(a.ID).Set(ctx, map[string]any{"channels": map[string]any{c.ID: map[string]any{
		"last_read_seq": seq, "mentions": 0}}}, firestore.MergeAll)
	return err
}

// MarkUnread makes message seq and everything after it unread again (Slack's
// "Mark unread"): the read mark moves back to seq-1.
func (s *Service) MarkUnread(ctx context.Context, a Actor, channel string, seq int64) error {
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	if seq <= 0 || seq > c.Seq {
		return errf(ErrInvalid, "no message %d in %s", seq, channel)
	}
	_, err = s.stateRef(a.ID).Set(ctx, map[string]any{"channels": map[string]any{c.ID: map[string]any{
		"last_read_seq": seq - 1}}}, firestore.MergeAll)
	return err
}

// SetPrefs sets mute and star for one channel (nil leaves a value as is).
func (s *Service) SetPrefs(ctx context.Context, a Actor, channel string, muted, starred *bool) error {
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return err
	}
	v := map[string]any{}
	if muted != nil {
		v["muted"] = *muted
	}
	if starred != nil {
		v["starred"] = *starred
	}
	if len(v) == 0 {
		return nil
	}
	_, err = s.stateRef(a.ID).Set(ctx, map[string]any{"channels": map[string]any{c.ID: v}}, firestore.MergeAll)
	return err
}

// Read returns one page of a channel or thread, oldest first. It reads
// whole chunks through the backend cache: a page usually costs 0 or 1
// Firestore reads.
func (s *Service) Read(ctx context.Context, a Actor, in ReadIn) (*Page, error) {
	if a.Kind != KindMember && a.Kind != KindAgent {
		return nil, errf(ErrForbidden, "bad actor")
	}
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user %s", a.ID)
	}
	c, err := s.Channel(ctx, a, in.Channel)
	if err != nil {
		return nil, err
	}
	n := in.Limit
	if n <= 0 || n > MaxPage {
		n = MaxPage
	}
	page := &Page{Channel: c, Messages: []Message{}, HeadSeq: c.Seq}
	if len(c.Chunks) == 0 {
		return page, nil
	}
	var out []Message
	switch {
	case in.Seq > 0:
		cn := c.locate(in.Seq)
		if cn < 0 {
			return nil, errf(ErrNotFound, "no message %d", in.Seq)
		}
		k, err := s.chunk(ctx, c.ID, cn)
		if err != nil {
			return nil, err
		}
		idx := k.find(in.Seq)
		if idx < 0 {
			return nil, errf(ErrNotFound, "no message %d", in.Seq)
		}
		target := k.Msgs[idx]
		ctxN := in.Context
		if ctxN < 0 {
			ctxN = 0
		}
		if ctxN > 3 {
			ctxN = 3
		}
		if ctxN == 0 {
			out = append(out, target)
		} else if target.ThreadOf > 0 {
			// Gather surrounding messages in the same thread (plus parent).
			th, err := s.Read(ctx, a, ReadIn{Channel: in.Channel, ThreadOf: target.ThreadOf, Limit: MaxPage})
			if err != nil {
				return nil, err
			}
			pos := -1
			for i, m := range th.Messages {
				if m.Seq == target.Seq {
					pos = i
					break
				}
			}
			if pos < 0 {
				out = append(out, target)
			} else {
				lo := max(0, pos-ctxN)
				hi := min(len(th.Messages), pos+ctxN+1)
				if lo > 0 {
					out = append(out, th.Messages[0]) // keep thread parent for context
				}
				out = append(out, th.Messages[lo:hi]...)
			}
		} else {
			// Gather up to ctxN in-channel messages before and after target.
			var before []Message
			for cnum := cn; cnum >= c.Chunks[0].N && len(before) < ctxN; cnum-- {
				ck := k
				if cnum != cn {
					if ck, err = s.chunk(ctx, c.ID, cnum); err != nil {
						return nil, err
					}
				}
				startI := len(ck.Msgs) - 1
				if cnum == cn {
					startI = idx - 1
				}
				for i := startI; i >= 0 && len(before) < ctxN; i-- {
					if ck.Msgs[i].InChannel {
						before = append(before, ck.Msgs[i])
					}
				}
			}
			for i := len(before) - 1; i >= 0; i-- {
				out = append(out, before[i])
			}
			out = append(out, target)
			after := 0
			for cnum := cn; cnum <= c.newest() && after < ctxN; cnum++ {
				ck := k
				if cnum != cn {
					if ck, err = s.chunk(ctx, c.ID, cnum); err != nil {
						return nil, err
					}
				}
				startI := 0
				if cnum == cn {
					startI = idx + 1
				}
				for i := startI; i < len(ck.Msgs) && after < ctxN; i++ {
					if ck.Msgs[i].InChannel {
						out = append(out, ck.Msgs[i])
						after++
					}
				}
			}
		}
	case in.ThreadOf > 0:
		pn := c.locate(in.ThreadOf)
		if pn < 0 {
			return nil, errf(ErrNotFound, "no message %d", in.ThreadOf)
		}
		k, err := s.chunk(ctx, c.ID, pn)
		if err != nil {
			return nil, err
		}
		i := k.find(in.ThreadOf)
		if i < 0 {
			return nil, errf(ErrNotFound, "no message %d", in.ThreadOf)
		}
		parent := k.Msgs[i]
		if in.SinceSeq == 0 {
			out = append(out, parent)
		}
		last := parent.LastReplySeq
		for cn := pn; last > 0 && cn <= c.locate(last); cn++ {
			if cn != pn {
				if k, err = s.chunk(ctx, c.ID, cn); err != nil {
					return nil, err
				}
			}
			for _, m := range k.Msgs {
				if m.ThreadOf == in.ThreadOf && m.Seq > in.SinceSeq {
					out = append(out, m)
				}
			}
		}
		if len(out) > n+1 { // parent + newest n replies
			page.More = true
			out = append(out[:1:1], out[len(out)-n:]...)
		}
	case in.SinceSeq > 0:
		for cn := max(c.locate(in.SinceSeq+1), c.Chunks[0].N); cn <= c.newest() && len(out) <= n; cn++ {
			k, err := s.chunk(ctx, c.ID, cn)
			if err != nil {
				return nil, err
			}
			for _, m := range k.Msgs {
				if m.Seq > in.SinceSeq && m.InChannel && len(out) <= n {
					out = append(out, m)
				}
			}
		}
		if len(out) > n {
			out, page.More = out[:n], true
		}
	default:
		start := c.newest()
		if in.BeforeSeq > 0 {
			start = c.locate(in.BeforeSeq - 1)
		}
		var rev []Message
		for cn := start; cn >= c.Chunks[0].N && cn >= 0 && len(rev) <= n; cn-- {
			k, err := s.chunk(ctx, c.ID, cn)
			if err != nil {
				return nil, err
			}
			for i := len(k.Msgs) - 1; i >= 0 && len(rev) <= n; i-- {
				m := k.Msgs[i]
				if m.InChannel && (in.BeforeSeq == 0 || m.Seq < in.BeforeSeq) {
					rev = append(rev, m)
				}
			}
		}
		if len(rev) > n {
			rev, page.More = rev[:n], true
		}
		for i := len(rev) - 1; i >= 0; i-- {
			out = append(out, rev[i])
		}
	}
	for i := range out {
		if out[i].Reactions == nil {
			out[i].Reactions = map[string][]string{}
		}
	}
	if out != nil {
		page.Messages = out
	}
	return page, nil
}

// Chunk returns one raw chunk (the web's scroll-back read through the API,
// when it does not read Firestore itself).
func (s *Service) Chunk(ctx context.Context, a Actor, channel string, n int) (*Chunk, error) {
	if _, err := s.Channel(ctx, a, channel); err != nil {
		return nil, err
	}
	return s.chunk(ctx, channel, n)
}

// LastMention is chat_state/{user}.last_mention: the newest mention or DM
// to that person (browser notification source).
type LastMention struct {
	Channel     string    `firestore:"channel" json:"channel"`
	ChannelName string    `firestore:"channel_name" json:"channel_name"`
	Kind        string    `firestore:"kind" json:"kind"`
	Seq         int64     `firestore:"seq" json:"seq"`
	ThreadOf    int64     `firestore:"thread_of" json:"thread_of,omitempty"`
	Author      string    `firestore:"author" json:"author"`
	AuthorKind  string    `firestore:"author_kind" json:"author_kind"`
	Snippet     string    `firestore:"snippet" json:"snippet"`
	At          time.Time `firestore:"at" json:"at"`
}

// LastMentionOf returns a person's newest mention (nil if none).
func (s *Service) LastMentionOf(ctx context.Context, user string) (*LastMention, error) {
	snap, err := s.stateRef(user).Get(ctx)
	if notFound(err) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var d stateDoc
	if err := snap.DataTo(&d); err != nil {
		return nil, err
	}
	return d.LastMention, nil
}
