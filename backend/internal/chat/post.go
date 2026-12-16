package chat

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// ParseMentions returns the known user ids mentioned as @id in text, in
// order of first use. Unknown @words are ignored (emails, handles).
// resolve maps a typed @word to a user id (nil: exact match only).
func ParseMentions(text string, resolve func(string) (string, bool)) []string {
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
		word := strings.TrimRight(text[i+1:j], ".-_")
		id, ok := resolve(word)
		if word != "" && ok && !seen[id] {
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
	// Notify (required at the web API and the chat_post tool, owner 2026-12-16):
	// false wakes nobody by channel membership or subscription and skips
	// @all-* group mentions; direct @mentions and DMs still reach who they name.
	Notify bool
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
	mentions := append(ParseMentions(text, s.Dir.Resolve), MentionGroups(text)...)
	now := s.now()
	hour := now.Format("2006010215")
	var msg Message
	var ch *Channel
	overBudget := false
	var written []*Chunk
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
		plan, parent, err := s.readForAppend(tx, c, in.ThreadOf)
		if err != nil {
			return err
		}
		if parent != nil && parent.ThreadOf != 0 {
			return errf(ErrInvalid, "reply to the thread's first message (%d)", parent.ThreadOf)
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
		if written, err = s.writeAppend(tx, plan, msg, now); err != nil {
			return err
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
		for _, u := range s.reach(c, a.ID, mentions) {
			if s.Dir.Kind(u) != KindMember {
				continue
			}
			// last_mention lets the web raise a browser notification from
			// the one chat_state listener it already has (no extra read).
			if err := tx.Set(s.stateRef(u), map[string]any{
				"channels": map[string]any{c.ID: map[string]any{"mentions": firestore.Increment(1)}},
				"last_mention": map[string]any{"channel": c.ID, "channel_name": c.Name, "kind": c.Kind, "seq": seq,
					"thread_of": in.ThreadOf, "author": a.ID, "author_kind": a.Kind, "snippet": snippetOf(text, 140), "at": now},
			}, firestore.MergeAll); err != nil {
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
	s.remember(ch, written...)
	s.indexPut(ch.ID, &msg)
	for _, u := range s.reach(ch, a.ID, msg.Mentions) {
		if s.Dir.Kind(u) != KindMember {
			continue
		}
		n := PCNotice{User: u, Kind: "mention", Title: s.Dir.Name(a.ID) + " mentioned you", Body: msg.Text,
			Ref: fmt.Sprintf("%s/%d", ch.ID, msg.Seq), Link: fmt.Sprintf("/chat/%s/%d", ch.ID, msg.Seq)}
		if a.Kind == KindAgent {
			n.Title, n.Coordinator = a.ID+" mentioned you", a.ID
		}
		s.notify(ctx, n)
	}
	if s.Archive != nil && msg.Seq-ch.ArchivedThroughSeq >= FlushEvery {
		if err := s.FlushChannel(ctx, ch.ID); err != nil {
			s.log().Warn("chat archive flush", "channel", ch.ID, "err", err)
		}
	}
	res := &PostResult{Message: msg}
	res.EventID, res.Wakes = s.wakeFor(ctx, a, ch, &msg, in.Notify)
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

// wakeFor wakes the coordinators a message reaches. @mentions and DMs wake
// the coordinators named (chat.mention). In a project channel any plain
// message, a member's or a coordinator's, also wakes every coordinator that
// follows the project except the sender (chat.message), unless the channel is
// set to wake_on: mentions: anyone can just post a bug or request in #project
// (owner, 2026-12-15). Loops are held by the wake pipeline: wakes coalesce
// into a pending wake, depth grows along a chain of wakes (limits max_depth),
// the per-pair cap and the hourly wake budget.
func (s *Service) wakeFor(ctx context.Context, a Actor, c *Channel, m *Message, notify bool) (string, []wake.Outcome) {
	if s.Waker == nil {
		return "", nil
	}
	var mentioned []string
	for _, u := range s.reach(c, a.ID, m.Mentions) {
		if s.Dir.Kind(u) == KindAgent {
			mentioned = append(mentioned, u)
		}
	}
	// Group mentions, members only (groups.go).
	group := ""
	var spawnRTs []config.Runtime
	var notes []string
	// @all-coordinators: anyone (owner-approved guidance 14:03); @all-runtimes
	// starts threads, so members only.
	if notify && c.Kind == ChanChannel {
		add := func(ids ...string) {
			for _, id := range ids {
				if id != a.ID && !contains(mentioned, id) {
					mentioned = append(mentioned, id)
				}
			}
		}
		if a.Kind == KindMember && contains(m.Mentions, GroupAllRuntimes) {
			group = GroupAllRuntimes
			var ids []string
			ids, spawnRTs, notes = s.runtimeFanOut(c, a.ID)
			add(ids...)
		}
		if contains(m.Mentions, GroupAllCoordinators) {
			group = GroupAllCoordinators
			var ids []string
			for _, ag := range s.Dir.liveAgents() {
				ids = append(ids, ag.ID)
			}
			sort.Strings(ids)
			add(ids...)
		}
	}
	var followers []string
	if notify && c.Kind == ChanChannel && c.Project != "" && c.WakeOn != WakeOnMentions && s.Dir.Followers != nil {
		for _, id := range s.Dir.Followers(c.Project) {
			if id != a.ID && !contains(mentioned, id) {
				followers = append(followers, id)
			}
		}
	}
	// Runtime channels: every coordinator of that runtime kind (runtimes.go).
	if notify && c.Kind == ChanChannel && c.Runtime != "" && c.WakeOn != WakeOnMentions {
		for _, id := range s.Dir.RuntimeMembers(c.Runtime) {
			if id != a.ID && !contains(mentioned, id) {
				followers = append(followers, id)
			}
		}
	}
	origin := "human"
	if a.Kind == KindAgent {
		origin = "coordinator"
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	var (
		firstID string
		outs    []wake.Outcome
	)
	emit := func(typ, title string, targets []string) {
		if len(targets) == 0 {
			return
		}
		id, o, err := s.Waker.Emit(ctx, wake.EventIn{
			Type: typ, Project: c.Project, Origin: origin, Actor: a.ID,
			Title: title, Link: Link(c.ID, m.Seq), Body: m.Text, Targets: targets, CauseWake: a.CauseWake,
		})
		if err != nil {
			s.log().Error("chat wake", "channel", c.ID, "seq", m.Seq, "type", typ, "err", err)
			return
		}
		if firstID == "" {
			firstID = id
		}
		outs = append(outs, o...)
	}
	// Titles leave out the sender (the event carries it as Actor) and never say
	// "you": they show in shared feeds such as Activity, where "you" read as the
	// member looking at it (owner 16:37).
	at := make([]string, len(mentioned))
	for i, id := range mentioned {
		at[i] = "@" + id
	}
	title := fmt.Sprintf("mentioned %s in #%s", strings.Join(at, ", "), c.Name)
	if group == "" && contains(m.Mentions, GroupAll) {
		group = GroupAll
	}
	if group != "" {
		title = fmt.Sprintf("mentioned @%s in #%s", group, c.Name)
	}
	if c.Kind != ChanChannel {
		title = "sent a DM to " + strings.Join(at, ", ")
	}
	emit("chat.mention", title, mentioned)
	emit("chat.message", fmt.Sprintf("wrote in #%s", c.Name), followers)
	if group == GroupAllRuntimes || len(spawnRTs) > 0 {
		notes = append(notes, s.spawn(ctx, a, c, m, spawnRTs)...)
		if len(notes) > 0 {
			if err := s.PostSystem(context.WithoutCancel(ctx), c.ID, "@all-runtimes:\n- "+strings.Join(notes, "\n- ")); err != nil {
				s.log().Warn("all-runtimes notice", "channel", c.ID, "err", err)
			}
		}
	}
	return firstID, outs
}

// Link is the web path of a message.
func Link(channel string, seq int64) string { return fmt.Sprintf("/chat/%s/%d", channel, seq) }

// pauseForBudget pauses an agent and says why in its project's channel
// (spec §5.6: system message, red row on Agents; only a member resumes).
func (s *Service) pauseForBudget(ctx context.Context, agent, reason string) {
	if s.Agents != nil {
		s.Agents.Pause(agent, reason)
	}
	s.notify(ctx, PausedNotice(agent, reason))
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
	var c *Channel
	var written []*Chunk
	err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		var err error
		if c, err = s.getChannel(ctx, tx, channel); err != nil {
			return err
		}
		plan, _, err := s.readForAppend(tx, c, 0)
		if err != nil {
			return err
		}
		written, err = s.writeAppend(tx, plan, Message{Seq: c.Seq + 1, Author: KindSystem, Kind: KindSystem, Text: text,
			InChannel: true, Reactions: map[string][]string{}, At: now}, now)
		return err
	})
	if err == nil {
		s.remember(c, written...)
	}
	return err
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
		mentions := ParseMentions(text, s.Dir.Resolve)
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
		return s.markDirty(tx, c, m)
	})
	if err == nil {
		s.indexPut(channel, &out)
	}
	return &out, err
}

// Delete blanks the actor's own message. It stays in its chunk (seq order,
// thread counts) with deleted=true; the archive rewrites that day at the
// next flush.
func (s *Service) Delete(ctx context.Context, a Actor, channel string, seq int64) error {
	if err := s.checkActor(a); err != nil {
		return err
	}
	err := s.ownMessage(ctx, a, channel, seq, func(tx *firestore.Transaction, c *Channel, m *Message) error {
		now := s.now()
		m.Text, m.Mentions, m.Reactions, m.Deleted, m.EditedAt = "", nil, map[string][]string{}, true, &now
		return s.markDirty(tx, c, m)
	})
	if err == nil {
		s.indexPut(channel, &Message{Seq: seq, Deleted: true})
	}
	return err
}

// ownMessage changes the actor's own, not deleted message in place.
func (s *Service) ownMessage(ctx context.Context, a Actor, channel string, seq int64, f func(*firestore.Transaction, *Channel, *Message) error) error {
	_, _, err := s.changeMessage(ctx, channel, seq, func(tx *firestore.Transaction, c *Channel, m *Message) error {
		if !s.canRead(a, c) {
			return errf(ErrForbidden, "not in %s", channel)
		}
		if m.Author != a.ID {
			return errf(ErrForbidden, "only the author may change a message")
		}
		if m.Deleted {
			return errf(ErrNotFound, "message %d was deleted", seq)
		}
		return f(tx, c, m)
	})
	return err
}

// markDirty notes that an archived day changed, so the next flush rewrites
// that day's file (spec §2.11). Call before the chunk write in the same
// transaction (it only writes).
func (s *Service) markDirty(tx *firestore.Transaction, c *Channel, m *Message) error {
	if m.Seq > c.ArchivedThroughSeq {
		return nil // not archived yet; the next flush picks it up anyway
	}
	d := Day(m.At)
	if !contains(c.DirtyDays, d) {
		c.DirtyDays = append(c.DirtyDays, d)
	}
	return tx.Update(s.chanRef(c.ID), []firestore.Update{{Path: "dirty_days", Value: firestore.ArrayUnion(d)}})
}

// Day is a message's archive day (UTC).
func Day(t time.Time) string { return t.UTC().Format("2006-01-02") }

// snippetOf cuts text to n runes on one line.
func snippetOf(text string, n int) string {
	t := strings.Join(strings.Fields(text), " ")
	if r := []rune(t); len(r) > n {
		return string(r[:n-1]) + "…"
	}
	return t
}
