package chat

import (
	"context"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// ParseMentions returns the known user ids mentioned as @id in text, in
// order of first use. Unknown @words are ignored (emails, handles).
func ParseMentions(text string, known func(string) bool) []string {
	var out []string
	seen := map[string]bool{}
	for i := 0; i < len(text); i++ {
		if text[i] != '@' {
			continue
		}
		if i > 0 && isIDByte(text[i-1]) {
			continue // a@b.com
		}
		j := i + 1
		for j < len(text) && isIDByte(text[j]) {
			j++
		}
		id := strings.TrimRight(text[i+1:j], ".-_")
		if id != "" && !seen[id] && known(id) {
			seen[id] = true
			out = append(out, id)
		}
		i = j - 1
	}
	return out
}

func isIDByte(b byte) bool {
	return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9' || b == '-' || b == '_' || b == '.'
}

func checkText(text string) (string, error) {
	text = strings.TrimSpace(text)
	if text == "" {
		return "", errf(ErrInvalid, "text is empty")
	}
	if !utf8.ValidString(text) {
		return "", errf(ErrInvalid, "text is not UTF-8")
	}
	if utf8.RuneCountInString(text) > MaxText {
		return "", errf(ErrTooLarge, "text over %d characters", MaxText)
	}
	return text, nil
}

// PostIn is one new message.
type PostIn struct {
	Channel     string
	Text        string
	ThreadOf    int64 // reply to this top-level message
	AlsoChannel bool  // a thread reply also shown in the channel (Slack)
}

// PostResult is the stored message and what the wake pipeline did.
type PostResult struct {
	Message Message        `json:"message"`
	EventID string         `json:"event_id,omitempty"`
	Wakes   []wake.Outcome `json:"wakes,omitempty"`
}

type chatCounter struct {
	Hour string `firestore:"hour"`
	N    int    `firestore:"n"`
}

type agentDoc struct {
	Counters struct {
		Chat chatCounter `firestore:"chat"`
	} `firestore:"counters"`
}

// Post stores a message, updates thread and unread state, and wakes
// mentioned agents (and the agents in a DM) through the event pipeline.
func (s *Service) Post(ctx context.Context, a Actor, in PostIn) (*PostResult, error) {
	if err := s.checkActor(a); err != nil {
		return nil, err
	}
	text, err := checkText(in.Text)
	if err != nil {
		return nil, err
	}
	if in.ThreadOf < 0 {
		return nil, errf(ErrInvalid, "bad thread_of")
	}
	mentions := ParseMentions(text, func(id string) bool { return s.Dir.Kind(id) != "" })
	now := s.now()
	hour := now.Format("2006010215")
	var msg Message
	var ch *Channel
	overBudget := false
	err = s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		overBudget = false
		c, err := s.getChannel(ctx, tx, in.Channel)
		if err != nil {
			return err
		}
		if !s.canPost(a, c) {
			return errf(ErrForbidden, "%s may not post in %s", a.ID, c.ID)
		}
		ch = c
		var agentCount chatCounter
		if a.Kind == KindAgent {
			snap, err := tx.Get(s.FS.Collection("coordinators").Doc(a.ID))
			if err != nil && !notFound(err) {
				return err
			}
			if err == nil {
				var d agentDoc
				_ = snap.DataTo(&d)
				agentCount = d.Counters.Chat
			}
			if agentCount.Hour != hour {
				agentCount = chatCounter{Hour: hour}
			}
			if agentCount.N >= AgentPostsPerHour {
				overBudget = true
				return errf(ErrBudget, "chat budget of %d posts per hour used", AgentPostsPerHour)
			}
		}
		var parent *Message
		if in.ThreadOf > 0 {
			snap, err := tx.Get(s.msgRef(c.ID, in.ThreadOf))
			if notFound(err) {
				return errf(ErrNotFound, "no message %d in %s", in.ThreadOf, c.ID)
			}
			if err != nil {
				return err
			}
			parent = &Message{}
			if err := snap.DataTo(parent); err != nil {
				return err
			}
			if parent.ThreadOf != 0 {
				return errf(ErrInvalid, "reply to the thread's first message (%d)", parent.ThreadOf)
			}
		}
		// In a DM only its members can see a mention.
		if c.Kind != ChanChannel {
			var keep []string
			for _, m := range mentions {
				if contains(c.Members, m) {
					keep = append(keep, m)
				}
			}
			mentions = keep
		}
		seq := c.Seq + 1
		msg = Message{
			Seq: seq, Author: a.ID, Kind: a.Kind, Text: text, Mentions: mentions,
			ThreadOf: in.ThreadOf, AlsoChannel: in.ThreadOf > 0 && in.AlsoChannel,
			InChannel: in.ThreadOf == 0 || in.AlsoChannel, Reactions: map[string][]string{}, At: now,
		}
		// Reads are done; writes follow.
		if err := tx.Create(s.msgRef(c.ID, seq), &msg); err != nil {
			return err
		}
		if err := tx.Update(s.chanRef(c.ID), []firestore.Update{{Path: "seq", Value: seq}, {Path: "last_at", Value: now}}); err != nil {
			return err
		}
		if parent != nil {
			if err := tx.Update(s.msgRef(c.ID, parent.Seq), []firestore.Update{
				{Path: "reply_count", Value: firestore.Increment(1)}, {Path: "last_reply_at", Value: now},
			}); err != nil {
				return err
			}
		}
		if a.Kind == KindAgent {
			agentCount.N++
			if err := tx.Set(s.FS.Collection("coordinators").Doc(a.ID), map[string]any{
				"counters": map[string]any{"chat": agentCount},
			}, firestore.MergeAll); err != nil {
				return err
			}
		}
		// Unread mention badges for people (agents get wakes instead).
		for _, u := range notifyUsers(c, a.ID, mentions) {
			if s.Dir.Kind(u) != KindMember {
				continue
			}
			if err := tx.Set(s.stateRef(u), map[string]any{"channels": map[string]any{c.ID: map[string]any{
				"mentions": firestore.Increment(1)}}}, firestore.MergeAll); err != nil {
				return err
			}
		}
		// The author has read their own message.
		return tx.Set(s.stateRef(a.ID), map[string]any{"channels": map[string]any{c.ID: map[string]any{
			"last_read_seq": seq}}}, firestore.MergeAll)
	})
	if overBudget {
		s.pauseForBudget(ctx, a.ID, "chat budget exceeded (60 posts per hour)")
	}
	if err != nil {
		return nil, err
	}
	s.indexPut(ch.ID, &msg)
	if s.Archive != nil && msg.Seq-ch.ArchivedThroughSeq >= FlushEvery {
		if err := s.FlushChannel(ctx, ch.ID); err != nil {
			s.log().Warn("chat archive flush", "channel", ch.ID, "err", err)
		}
	}
	res := &PostResult{Message: msg}
	res.EventID, res.Wakes = s.wakeFor(ctx, a, ch, &msg)
	return res, nil
}

// notifyUsers: everyone mentioned, plus in a DM every other member of it
// (a DM counts as a mention, spec §2.11). Excludes the author.
func notifyUsers(c *Channel, author string, mentions []string) []string {
	set := append([]string{}, mentions...)
	if c.Kind != ChanChannel {
		set = append(set, c.Members...)
	}
	var out []string
	for _, u := range uniqSorted(set) {
		if u != author {
			out = append(out, u)
		}
	}
	return out
}

// wakeFor emits chat.mention for the agents a message reaches. Plain
// channel chat never wakes.
func (s *Service) wakeFor(ctx context.Context, a Actor, c *Channel, m *Message) (string, []wake.Outcome) {
	if s.Waker == nil {
		return "", nil
	}
	var targets []string
	for _, u := range notifyUsers(c, a.ID, m.Mentions) {
		if s.Dir.Kind(u) == KindAgent {
			targets = append(targets, u)
		}
	}
	if len(targets) == 0 {
		return "", nil
	}
	origin := "human"
	if a.Kind == KindAgent {
		origin = "coordinator"
	}
	title := fmt.Sprintf("%s mentioned you in #%s", a.ID, c.Name)
	if c.Kind != ChanChannel {
		title = fmt.Sprintf("DM from %s", a.ID)
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	id, outs, err := s.Waker.Emit(ctx, wake.EventIn{
		Type: "chat.mention", Project: c.Project, Origin: origin, Actor: a.ID,
		Title: title, Link: Link(c.ID, m.Seq), Body: m.Text, Targets: targets, CauseWake: a.CauseWake,
	})
	if err != nil {
		s.log().Error("chat wake", "channel", c.ID, "seq", m.Seq, "err", err)
		return "", nil
	}
	return id, outs
}

// Link is the web path of a message.
func Link(channel string, seq int64) string { return fmt.Sprintf("/chat/%s/%d", channel, seq) }

// pauseForBudget pauses an agent and says why in its project's channel
// (spec §5.6: system message, red row on Agents; only a member resumes).
func (s *Service) pauseForBudget(ctx context.Context, agent, reason string) {
	if s.Agents != nil {
		s.Agents.Pause(agent, reason)
	}
	if ag, ok := s.Dir.Agents[agent]; ok && ag.Project != "" {
		if err := s.PostSystem(ctx, ag.Project, fmt.Sprintf("🤖 %s paused: %s. A member can resume it on Agents.", agent, reason)); err != nil {
			s.log().Warn("pause notice", "coordinator", agent, "err", err)
		}
	}
}

// PostSystem writes a system message (no wake, no budget). Used for pause
// notices and similar. Missing channel: nothing is posted.
func (s *Service) PostSystem(ctx context.Context, channel, text string) error {
	now := s.now()
	return s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		c, err := s.getChannel(ctx, tx, channel)
		if err != nil {
			return err
		}
		seq := c.Seq + 1
		if err := tx.Create(s.msgRef(c.ID, seq), &Message{Seq: seq, Author: KindSystem, Kind: KindSystem, Text: text,
			InChannel: true, Reactions: map[string][]string{}, At: now}); err != nil {
			return err
		}
		return tx.Update(s.chanRef(c.ID), []firestore.Update{{Path: "seq", Value: seq}, {Path: "last_at", Value: now}})
	})
}

// Edit replaces the text of the actor's own message (spec Q30). Mentions
// are re-parsed; an edit does not wake anyone (as in Slack).
func (s *Service) Edit(ctx context.Context, a Actor, channel string, seq int64, text string) (*Message, error) {
	if err := s.checkActor(a); err != nil {
		return nil, err
	}
	text, err := checkText(text)
	if err != nil {
		return nil, err
	}
	var out Message
	err = s.ownMessage(ctx, a, channel, seq, func(tx *firestore.Transaction, c *Channel, m *Message) error {
		mentions := ParseMentions(text, func(id string) bool { return s.Dir.Kind(id) != "" })
		if c.Kind != ChanChannel {
			var keep []string
			for _, u := range mentions {
				if contains(c.Members, u) {
					keep = append(keep, u)
				}
			}
			mentions = keep
		}
		now := s.now()
		m.Text, m.Mentions, m.EditedAt = text, mentions, &now
		out = *m
		if err := s.markDirty(tx, c, m); err != nil {
			return err
		}
		return tx.Update(s.msgRef(channel, seq), []firestore.Update{
			{Path: "text", Value: text}, {Path: "mentions", Value: mentions}, {Path: "edited_at", Value: now}})
	})
	if err == nil {
		s.indexPut(channel, &out)
	}
	return &out, err
}

// Delete blanks the actor's own message. The doc stays (seq order, thread
// counts) with deleted=true; the archive rewrites that day at the next flush.
func (s *Service) Delete(ctx context.Context, a Actor, channel string, seq int64) error {
	if err := s.checkActor(a); err != nil {
		return err
	}
	err := s.ownMessage(ctx, a, channel, seq, func(tx *firestore.Transaction, c *Channel, m *Message) error {
		now := s.now()
		if err := s.markDirty(tx, c, m); err != nil {
			return err
		}
		return tx.Update(s.msgRef(channel, seq), []firestore.Update{
			{Path: "text", Value: ""}, {Path: "mentions", Value: firestore.Delete},
			{Path: "reactions", Value: map[string][]string{}}, {Path: "deleted", Value: true}, {Path: "edited_at", Value: now}})
	})
	if err == nil {
		s.indexPut(channel, &Message{Seq: seq, Deleted: true})
	}
	return err
}

func (s *Service) ownMessage(ctx context.Context, a Actor, channel string, seq int64, f func(*firestore.Transaction, *Channel, *Message) error) error {
	return s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		c, err := s.getChannel(ctx, tx, channel)
		if err != nil {
			return err
		}
		if !s.canRead(a, c) {
			return errf(ErrForbidden, "not in %s", channel)
		}
		snap, err := tx.Get(s.msgRef(channel, seq))
		if notFound(err) {
			return errf(ErrNotFound, "no message %d", seq)
		}
		if err != nil {
			return err
		}
		var m Message
		if err := snap.DataTo(&m); err != nil {
			return err
		}
		if m.Author != a.ID {
			return errf(ErrForbidden, "only the author may change a message")
		}
		if m.Deleted {
			return errf(ErrNotFound, "message %d was deleted", seq)
		}
		return f(tx, c, &m)
	})
}

// markDirty notes that an archived day changed, so the next flush rewrites
// that day's file (spec §2.11).
func (s *Service) markDirty(tx *firestore.Transaction, c *Channel, m *Message) error {
	if m.Seq > c.ArchivedThroughSeq {
		return nil // not archived yet; the next flush picks it up anyway
	}
	return tx.Update(s.chanRef(c.ID), []firestore.Update{{Path: "dirty_days", Value: firestore.ArrayUnion(Day(m.At))}})
}

// Day is a message's archive day (UTC).
func Day(t time.Time) string { return t.UTC().Format("2006-01-02") }
