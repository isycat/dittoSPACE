package chat

import (
	"context"
	"sort"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// DefaultReactions is the row always shown under a target, GitHub's set
// (spec §2.7). Stored by name; any other emoji is stored as itself.
var DefaultReactions = []string{"+1", "-1", "laugh", "hooray", "confused", "heart", "rocket", "eyes"}

var emojiNames = map[string]string{
	"👍": "+1", "👎": "-1", "😄": "laugh", "🎉": "hooray", "😕": "confused", "❤️": "heart", "❤": "heart", "🚀": "rocket", "👀": "eyes",
	"thumbsup": "+1", "thumbsdown": "-1", "tada": "hooray",
}

// NormalizeEmoji maps 👍 to "+1" and so on, and accepts one other emoji
// (a short run with no letters, digits, spaces or punctuation).
func NormalizeEmoji(e string) (string, bool) {
	e = strings.TrimSpace(e)
	e = strings.Trim(e, ":")
	if n, ok := emojiNames[e]; ok {
		return n, true
	}
	for _, d := range DefaultReactions {
		if e == d {
			return e, true
		}
	}
	if e == "" || len(e) > 32 || !utf8.ValidString(e) {
		return "", false
	}
	for _, r := range e {
		if r < 0x80 || unicode.IsLetter(r) || unicode.IsDigit(r) || unicode.IsSpace(r) || unicode.IsPunct(r) {
			return "", false
		}
	}
	if utf8.RuneCountInString(e) > 8 {
		return "", false
	}
	return e, true
}

// ReactResult is the reactions on the message after the change, and the
// approval event if there was one.
type ReactResult struct {
	Reactions map[string][]string `json:"reactions"`
	Added     bool                `json:"added"`
	EventID   string              `json:"event_id,omitempty"`
	Wakes     []wake.Outcome      `json:"wakes,omitempty"`
}

// React adds (add=true) or removes a reaction on a chat message. One per
// emoji per user. A member's 👍 or 👎 on an agent's message is an approval
// or decline for that agent (chat.approved / chat.declined, spec §2.7);
// an agent's reaction never is and creates no event.
func (s *Service) React(ctx context.Context, a Actor, channel string, seq int64, emoji string, add bool) (*ReactResult, error) {
	if err := s.checkActor(a); err != nil {
		return nil, err
	}
	e, ok := NormalizeEmoji(emoji)
	if !ok {
		return nil, errf(ErrInvalid, "not one emoji: %q", emoji)
	}
	var res ReactResult
	var msg Message
	var ch *Channel
	changed := false
	err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		changed = false
		c, err := s.getChannel(ctx, tx, channel)
		if err != nil {
			return err
		}
		if !s.canPost(a, c) {
			return errf(ErrForbidden, "%s may not react in %s", a.ID, channel)
		}
		ch = c
		snap, err := tx.Get(s.msgRef(channel, seq))
		if notFound(err) {
			return errf(ErrNotFound, "no message %d", seq)
		}
		if err != nil {
			return err
		}
		if err := snap.DataTo(&msg); err != nil {
			return err
		}
		if msg.Deleted {
			return errf(ErrNotFound, "message %d was deleted", seq)
		}
		r := msg.Reactions
		if r == nil {
			r = map[string][]string{}
		}
		has := contains(r[e], a.ID)
		switch {
		case add && !has:
			if len(r) >= 50 && r[e] == nil {
				return errf(ErrInvalid, "too many different reactions")
			}
			r[e] = append(r[e], a.ID)
			sort.Strings(r[e])
			changed = true
		case !add && has:
			var keep []string
			for _, u := range r[e] {
				if u != a.ID {
					keep = append(keep, u)
				}
			}
			if len(keep) == 0 {
				delete(r, e)
			} else {
				r[e] = keep
			}
			changed = true
		}
		res.Reactions, res.Added = r, add && changed
		if !changed {
			return nil
		}
		if err := s.markDirty(tx, c, &msg); err != nil {
			return err
		}
		return tx.Update(s.msgRef(channel, seq), []firestore.Update{{Path: "reactions", Value: r}})
	})
	if err != nil {
		return nil, err
	}
	// Approval (spec §2.7, §5.2): member, +1/-1, added, on an agent's message.
	if changed && add && a.Kind == KindMember && msg.Kind == KindAgent && (e == "+1" || e == "-1") && s.Waker != nil {
		typ, verb := "chat.approved", "approved"
		if e == "-1" {
			typ, verb = "chat.declined", "declined"
		}
		ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
		defer cancel()
		id, outs, err := s.Waker.Emit(ctx, wake.EventIn{
			Type: typ, Project: ch.Project, Origin: "human", Actor: a.ID,
			Title: a.ID + " " + verb + " your message in " + chanLabel(ch), Link: Link(channel, seq),
			Body: msg.Text, Targets: []string{msg.Author},
		})
		if err != nil {
			s.log().Error("approval event", "channel", channel, "seq", seq, "err", err)
		} else {
			res.EventID, res.Wakes = id, outs
		}
	}
	return &res, nil
}

func chanLabel(c *Channel) string {
	if c.Kind == ChanChannel {
		return "#" + c.Name
	}
	return "a DM"
}
