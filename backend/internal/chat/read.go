package chat

import (
	"context"
	"sort"

	"cloud.google.com/go/firestore"
	"google.golang.org/api/iterator"
)

// ReadIn selects a page of history: the newest page by default, older
// with BeforeSeq, newer with SinceSeq (exclusive), or one thread.
type ReadIn struct {
	Channel   string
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

// Read returns one page of a channel or thread (at most 50 reads, spec §2.6).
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
	msgs := s.chanRef(c.ID).Collection("msgs")
	var q firestore.Query
	newestFirst := true
	switch {
	case in.ThreadOf > 0:
		// The parent, then its replies in order.
		q = msgs.Where("thread_of", "==", in.ThreadOf).OrderBy("seq", firestore.Asc)
		if in.SinceSeq > 0 {
			q = q.Where("seq", ">", in.SinceSeq)
		}
		newestFirst = false
	case in.SinceSeq > 0:
		q = msgs.Where("in_channel", "==", true).Where("seq", ">", in.SinceSeq).OrderBy("seq", firestore.Asc)
		newestFirst = false
	default:
		q = msgs.Where("in_channel", "==", true).OrderBy("seq", firestore.Desc)
		if in.BeforeSeq > 0 {
			q = q.Where("seq", "<", in.BeforeSeq)
		}
	}
	out, err := readAll(ctx, q.Limit(n+1))
	if err != nil {
		return nil, err
	}
	more := len(out) > n
	if more {
		out = out[:n]
	}
	if newestFirst {
		for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
			out[i], out[j] = out[j], out[i]
		}
	}
	if in.ThreadOf > 0 && in.SinceSeq == 0 {
		snap, err := s.msgRef(c.ID, in.ThreadOf).Get(ctx)
		if notFound(err) {
			return nil, errf(ErrNotFound, "no message %d", in.ThreadOf)
		}
		if err != nil {
			return nil, err
		}
		var p Message
		if err := snap.DataTo(&p); err != nil {
			return nil, err
		}
		out = append([]Message{p}, out...)
	}
	for i := range out {
		if out[i].Reactions == nil {
			out[i].Reactions = map[string][]string{}
		}
	}
	return &Page{Channel: c, Messages: out, HeadSeq: c.Seq, More: more}, nil
}

func readAll(ctx context.Context, q firestore.Query) ([]Message, error) {
	it := q.Documents(ctx)
	defer it.Stop()
	out := []Message{}
	for {
		snap, err := it.Next()
		if err == iterator.Done {
			return out, nil
		}
		if err != nil {
			return nil, err
		}
		var m Message
		if err := snap.DataTo(&m); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
}

// --- per-user state (chat_state/{user}) ---

// UserChan is one channel's state for one user.
type UserChan struct {
	LastReadSeq int64 `firestore:"last_read_seq" json:"last_read_seq"`
	Mentions    int   `firestore:"mentions" json:"unread_mentions"`
	Muted       bool  `firestore:"muted" json:"muted"`
	Starred     bool  `firestore:"starred" json:"starred"`
}

type stateDoc struct {
	Channels map[string]UserChan `firestore:"channels"`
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
	open, err := s.listChannels(ctx, s.FS.Collection("channels").Where("kind", "==", ChanChannel))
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
