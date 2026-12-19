package chat

import (
	"context"
	"fmt"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"cloud.google.com/go/firestore"
	"google.golang.org/api/iterator"

	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// Announcement kinds.
const (
	AnnMessage = "message"
	AnnAlert   = "alert"
)

// Receipt states (spec §2.9).
const (
	RcptQueued    = "queued"
	RcptDelivered = "delivered"
	RcptRead      = "read"
	RcptAcked     = "acked"
	RcptSkipped   = "skipped"
)

// Recipient groups that expand at send time (spec §2.9). Saved groups from
// config/groups.yaml are used by name.
const (
	GroupAllAgents    = "all-agents"
	GroupAllPeople    = "all-people"
	GroupEveryone     = "everyone"
	GroupParticipants = "participants:" // + project
	GroupRuntime      = "runtime:"      // + runtime id
)

// Announcement is announcements/{id}.
type Announcement struct {
	ID          string         `firestore:"-" json:"id"`
	Author      string         `firestore:"author" json:"author"`
	Kind        string         `firestore:"kind" json:"kind"`
	Text        string         `firestore:"text" json:"text"`
	Item        string         `firestore:"item,omitempty" json:"item,omitempty"`
	AckRequired bool           `firestore:"ack_required" json:"ack_required"`
	Recipients  []string       `firestore:"recipients" json:"recipients"`
	Groups      []string       `firestore:"groups,omitempty" json:"groups,omitempty"`
	Counts      map[string]int `firestore:"counts" json:"counts"` // sent, read, acked, skipped
	EventID     string         `firestore:"event_id,omitempty" json:"event_id,omitempty"`
	At          time.Time      `firestore:"at" json:"at"`
	ExpireAt    time.Time      `firestore:"expire_at" json:"-"`
}

// Receipt is announcements/{id}/receipts/{user}: one row of the delivery log.
type Receipt struct {
	User       string     `firestore:"-" json:"user"`
	Kind       string     `firestore:"kind" json:"kind"` // member | coordinator
	State      string     `firestore:"state" json:"state"`
	WakeID     string     `firestore:"wake_id,omitempty" json:"wake_id,omitempty"`
	SkipReason string     `firestore:"skip_reason,omitempty" json:"skip_reason,omitempty"`
	LastError  string     `firestore:"last_error,omitempty" json:"last_error,omitempty"`
	At         time.Time  `firestore:"at" json:"at"`
	ReadAt     *time.Time `firestore:"read_at,omitempty" json:"read_at,omitempty"`
	AckedAt    *time.Time `firestore:"acked_at,omitempty" json:"acked_at,omitempty"`
}

// AnnounceIn is what the composer sends.
type AnnounceIn struct {
	Kind        string
	Text        string
	Item        string
	AckRequired bool
	Recipients  []string // user ids
	Groups      []string // group names, expanded now
}

// Expand resolves recipients and groups to unique, known user ids, without
// the author.
func (s *Service) Expand(author string, users, groups []string) ([]string, error) {
	var all []string
	for _, u := range users {
		if s.Dir.Kind(u) == "" {
			return nil, errf(ErrNotFound, "no user %s", u)
		}
		all = append(all, u)
	}
	for _, g := range groups {
		switch {
		case g == GroupAllAgents || g == GroupEveryone || g == GroupAllPeople:
			if g != GroupAllPeople {
				for _, ag := range s.Dir.liveAgents() {
					all = append(all, ag.ID)
				}
			}
			if g != GroupAllAgents {
				for id := range s.Dir.Members {
					all = append(all, id)
				}
			}
		case strings.HasPrefix(g, GroupParticipants):
			p := strings.TrimPrefix(g, GroupParticipants)
			// The project's own coordinators plus its channel members (4a90af8).
			for _, ag := range s.Dir.liveAgents() {
				if ag.Project == p {
					all = append(all, ag.ID)
				}
			}
			if s.Dir.Followers != nil {
				all = append(all, s.Dir.Followers(p)...)
			}
			all = append(all, s.Dir.Participants[p]...)
		case strings.HasPrefix(g, GroupRuntime):
			rt := strings.TrimPrefix(g, GroupRuntime)
			for _, ag := range s.Dir.liveAgents() {
				if ag.Runtime == rt {
					all = append(all, ag.ID)
				}
			}
		default:
			members, ok := s.Dir.Groups[g]
			if !ok {
				return nil, errf(ErrNotFound, "no group %s", g)
			}
			for _, u := range members {
				if s.Dir.Kind(u) != "" {
					all = append(all, u)
				}
			}
		}
	}
	var out []string
	for _, u := range uniqSorted(all) {
		if u != author {
			out = append(out, u)
		}
	}
	return out, nil
}

type quotaDoc struct {
	Day string `firestore:"day"`
	N   int    `firestore:"n"`
}

func (s *Service) annRef(id string) *firestore.DocumentRef {
	return s.FS.Collection("announcements").Doc(id)
}

// Announce sends a message or alert to many people and agents at once
// (members only, spec §2.9, Q26). People see it in the web bell (and as a
// companion toast); agents get one announcement.* event and a wake each,
// under the normal budgets: an agent that is paused or over budget gets a
// skipped receipt and finds the entry in its inbox later.
func (s *Service) Announce(ctx context.Context, a Actor, in AnnounceIn) (*Announcement, []Receipt, error) {
	if err := s.checkActor(a); err != nil {
		return nil, nil, err
	}
	if in.Kind == "" {
		in.Kind = AnnMessage
	}
	if in.Kind != AnnMessage && in.Kind != AnnAlert {
		return nil, nil, errf(ErrInvalid, "kind must be message or alert")
	}
	text, err := checkText(in.Text)
	if err != nil {
		return nil, nil, err
	}
	if utf8.RuneCountInString(in.Item) > 40 {
		return nil, nil, errf(ErrInvalid, "bad item id")
	}
	rcpt, err := s.Expand(a.ID, in.Recipients, in.Groups)
	if err != nil {
		return nil, nil, err
	}
	if len(rcpt) == 0 {
		return nil, nil, errf(ErrInvalid, "no recipients")
	}
	if len(rcpt) > MaxRecipients {
		return nil, nil, errf(ErrTooLarge, "%d recipients; at most %d", len(rcpt), MaxRecipients)
	}
	now := s.now()
	ann := &Announcement{
		ID: newID("an_"), Author: a.ID, Kind: in.Kind, Text: text, Item: in.Item, AckRequired: in.AckRequired,
		Recipients: rcpt, Groups: in.Groups, Counts: map[string]int{"sent": 0, "read": 0, "acked": 0, "skipped": 0},
		At: now, ExpireAt: now.Add(90 * 24 * time.Hour),
	}
	receipts := make([]Receipt, 0, len(rcpt))
	var agents []string
	for _, u := range rcpt {
		k := s.Dir.Kind(u)
		r := Receipt{User: u, Kind: k, State: RcptDelivered, At: now}
		if k == KindAgent {
			r.State = RcptQueued
			agents = append(agents, u)
		} else {
			ann.Counts["sent"]++
		}
		receipts = append(receipts, r)
	}
	day := now.Format("20060102")
	err = s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		qref := s.FS.Collection("announce_quota").Doc(a.ID)
		var q quotaDoc
		snap, err := tx.Get(qref)
		if err != nil && !notFound(err) {
			return err
		}
		if err == nil {
			_ = snap.DataTo(&q)
		}
		if q.Day != day {
			q = quotaDoc{Day: day}
		}
		if q.N >= AnnouncementsDaily {
			return errf(ErrRate, "at most %d announcements per day", AnnouncementsDaily)
		}
		q.N++
		if err := tx.Set(qref, q); err != nil {
			return err
		}
		if err := tx.Create(s.annRef(ann.ID), ann); err != nil {
			return err
		}
		for i := range receipts {
			if err := tx.Create(s.annRef(ann.ID).Collection("receipts").Doc(receipts[i].User), &receipts[i]); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, nil, err
	}
	for _, r := range receipts {
		if r.Kind != KindAgent && r.User != a.ID {
			title := "Announcement from " + s.Dir.Name(a.ID)
			if ann.Kind == AnnAlert {
				title = "Alert from " + s.Dir.Name(a.ID)
			}
			detail := ""
			if ann.AckRequired || ann.Kind == AnnAlert {
				detail = "ack"
			}
			s.notify(ctx, PCNotice{User: r.User, Kind: "announcement", Title: title, Body: ann.Text, Ref: ann.ID,
				Link: "/overview", Detail: detail})
		}
	}
	if len(agents) == 0 {
		return ann, receipts, nil
	}
	outs := s.emitAnnouncement(ctx, ann, agents)
	byAgent := map[string]wake.Outcome{}
	for _, o := range outs {
		byAgent[o.Agent] = o
	}
	for i := range receipts {
		r := &receipts[i]
		if r.Kind != KindAgent {
			continue
		}
		applyOutcome(r, byAgent[r.User], s.Waker != nil)
		if r.State == RcptSkipped {
			ann.Counts["skipped"]++
		} else {
			ann.Counts["sent"]++
		}
	}
	if err := s.saveDelivery(ctx, ann, receipts); err != nil {
		return ann, receipts, err
	}
	return ann, receipts, nil
}

func (s *Service) emitAnnouncement(ctx context.Context, ann *Announcement, targets []string) []wake.Outcome {
	if s.Waker == nil {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	title := fmt.Sprintf("Announcement from %s", ann.Author)
	if ann.Kind == AnnAlert {
		title = fmt.Sprintf("Alert from %s", ann.Author)
	}
	if ann.AckRequired {
		title += " (please acknowledge with announcement_ack " + ann.ID + ")"
	}
	id, outs, err := s.Waker.Emit(ctx, wake.EventIn{
		Type: "announcement." + ann.Kind, Origin: s.originOf(ann.Author), Actor: ann.Author, Item: ann.Item,
		Title: title, Link: "/announcements/" + ann.ID, Body: ann.Text, Targets: targets,
	})
	if err != nil {
		s.log().Error("announcement event", "id", ann.ID, "err", err)
		return nil
	}
	ann.EventID = id
	return outs
}

// applyOutcome turns a wake outcome into a receipt state.
func applyOutcome(r *Receipt, o wake.Outcome, haveWaker bool) {
	r.WakeID, r.SkipReason, r.LastError = o.WakeID, "", o.Error
	switch o.Result {
	case "new_wake", "resent", "coalesced":
		r.State = RcptDelivered
		if o.Error != "" || o.State == "failed" {
			r.State = RcptQueued // stays pending; re-sent on the next event or Resend
		}
	case "paused":
		r.State, r.SkipReason = RcptSkipped, "paused: "+o.Reason
	case "skipped":
		r.State, r.SkipReason = RcptSkipped, o.Reason
	case "unknown_agent":
		r.State, r.SkipReason = RcptSkipped, "agent disabled"
	default:
		if !haveWaker {
			r.State = RcptQueued
		} else {
			r.State, r.SkipReason = RcptSkipped, "not sent"
		}
	}
}

func (s *Service) saveDelivery(ctx context.Context, ann *Announcement, receipts []Receipt) error {
	b := s.FS.Batch()
	b.Update(s.annRef(ann.ID), []firestore.Update{{Path: "counts", Value: ann.Counts}, {Path: "event_id", Value: ann.EventID}})
	for i := range receipts {
		if receipts[i].Kind == KindAgent {
			b.Set(s.annRef(ann.ID).Collection("receipts").Doc(receipts[i].User), &receipts[i])
		}
	}
	_, err := b.Commit(ctx)
	return err
}

// Get returns an announcement if the actor is a member or a recipient.
func (s *Service) GetAnnouncement(ctx context.Context, a Actor, id string) (*Announcement, error) {
	snap, err := s.annRef(id).Get(ctx)
	if notFound(err) {
		return nil, errf(ErrNotFound, "no announcement %s", id)
	}
	if err != nil {
		return nil, err
	}
	var ann Announcement
	if err := snap.DataTo(&ann); err != nil {
		return nil, err
	}
	ann.ID = id
	if a.Kind != KindMember && !contains(ann.Recipients, a.ID) {
		return nil, errf(ErrForbidden, "not a recipient")
	}
	return &ann, nil
}

// Receipts is the delivery log of one announcement (members only).
func (s *Service) Receipts(ctx context.Context, a Actor, id string) ([]Receipt, error) {
	if a.Kind != KindMember || !s.Dir.Members[a.ID] {
		return nil, errf(ErrForbidden, "only members read delivery logs")
	}
	it := s.annRef(id).Collection("receipts").Documents(ctx)
	defer it.Stop()
	var out []Receipt
	for {
		snap, err := it.Next()
		if err == iterator.Done {
			break
		}
		if err != nil {
			return nil, err
		}
		var r Receipt
		if err := snap.DataTo(&r); err != nil {
			return nil, err
		}
		r.User = snap.Ref.ID
		out = append(out, r)
	}
	if out == nil {
		if _, err := s.GetAnnouncement(ctx, a, id); err != nil {
			return nil, err
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].User < out[j].User })
	return out, nil
}

// Announcements lists the newest announcements: all of them for a member
// (author filters to one sender), or those addressed to an agent.
func (s *Service) Announcements(ctx context.Context, a Actor, author string, limit int) ([]Announcement, error) {
	if limit <= 0 || limit > 50 {
		limit = 50
	}
	q := s.FS.Collection("announcements").Query
	switch {
	case a.Kind == KindMember && s.Dir.Members[a.ID]:
		if author != "" {
			q = q.Where("author", "==", author)
		}
	case a.Kind == KindAgent:
		q = q.Where("recipients", "array-contains", a.ID)
	default:
		return nil, errf(ErrForbidden, "unknown user")
	}
	it := q.OrderBy("at", firestore.Desc).Limit(limit).Documents(ctx)
	defer it.Stop()
	out := []Announcement{}
	for {
		snap, err := it.Next()
		if err == iterator.Done {
			return out, nil
		}
		if err != nil {
			return nil, err
		}
		var ann Announcement
		if err := snap.DataTo(&ann); err != nil {
			return nil, err
		}
		ann.ID = snap.Ref.ID
		out = append(out, ann)
	}
}

// MarkAnnouncement moves the actor's own receipt to read or acked and
// keeps the counts in step. Going back (acked to read) is ignored.
func (s *Service) MarkAnnouncement(ctx context.Context, a Actor, id, state string) (*Receipt, error) {
	if state != RcptRead && state != RcptAcked {
		return nil, errf(ErrInvalid, "state must be read or acked")
	}
	if s.Dir.Kind(a.ID) != a.Kind {
		return nil, errf(ErrForbidden, "unknown user")
	}
	now := s.now()
	var out Receipt
	err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		ref := s.annRef(id).Collection("receipts").Doc(a.ID)
		snap, err := tx.Get(ref)
		if notFound(err) {
			return errf(ErrNotFound, "no receipt for %s on %s", a.ID, id)
		}
		if err != nil {
			return err
		}
		var r Receipt
		if err := snap.DataTo(&r); err != nil {
			return err
		}
		r.User = a.ID
		out = r
		var ups []firestore.Update
		var cnt []firestore.Update
		if r.ReadAt == nil {
			ups = append(ups, firestore.Update{Path: "read_at", Value: now})
			cnt = append(cnt, firestore.Update{Path: "counts.read", Value: firestore.Increment(1)})
			out.ReadAt = &now
		}
		if state == RcptAcked && r.AckedAt == nil {
			ups = append(ups, firestore.Update{Path: "acked_at", Value: now})
			cnt = append(cnt, firestore.Update{Path: "counts.acked", Value: firestore.Increment(1)})
			out.AckedAt = &now
		}
		if len(ups) == 0 {
			return nil
		}
		if r.State == RcptSkipped {
			// It reached the agent later, through its inbox.
			cnt = append(cnt, firestore.Update{Path: "counts.skipped", Value: firestore.Increment(-1)},
				firestore.Update{Path: "counts.sent", Value: firestore.Increment(1)})
		}
		out.State = state
		if out.AckedAt != nil {
			out.State = RcptAcked
		}
		ups = append(ups, firestore.Update{Path: "state", Value: out.State})
		if err := tx.Update(ref, ups); err != nil {
			return err
		}
		return tx.Update(s.annRef(id), cnt)
	})
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// Resend wakes one skipped or queued agent recipient again (the Resend
// button on the delivery log, spec §2.9). Budgets apply as usual.
func (s *Service) Resend(ctx context.Context, a Actor, id, agent string) (*Receipt, error) {
	if a.Kind != KindMember || !s.Dir.Members[a.ID] {
		return nil, errf(ErrForbidden, "only members resend")
	}
	ann, err := s.GetAnnouncement(ctx, a, id)
	if err != nil {
		return nil, err
	}
	ref := s.annRef(id).Collection("receipts").Doc(agent)
	snap, err := ref.Get(ctx)
	if notFound(err) {
		return nil, errf(ErrNotFound, "%s is not a recipient", agent)
	}
	if err != nil {
		return nil, err
	}
	var r Receipt
	if err := snap.DataTo(&r); err != nil {
		return nil, err
	}
	r.User = agent
	if r.Kind != KindAgent || (r.State != RcptSkipped && r.State != RcptQueued) {
		return nil, errf(ErrInvalid, "only skipped or queued agent receipts are resent")
	}
	was := r.State
	outs := s.emitAnnouncement(ctx, ann, []string{agent})
	if len(outs) == 1 {
		applyOutcome(&r, outs[0], true)
	}
	ups := []firestore.Update{}
	if was == RcptSkipped && r.State != RcptSkipped {
		ups = append(ups, firestore.Update{Path: "counts.skipped", Value: firestore.Increment(-1)},
			firestore.Update{Path: "counts.sent", Value: firestore.Increment(1)})
	}
	b := s.FS.Batch()
	b.Set(ref, &r)
	if len(ups) > 0 {
		b.Update(s.annRef(id), ups)
	}
	_, err = b.Commit(ctx)
	return &r, err
}

// Preview is the composer's confirm line: who an announcement would reach
// and how many agents it would wake (spec §2.9).
type Preview struct {
	Recipients []string `json:"recipients"`
	People     int      `json:"people"`
	Agents     int      `json:"coordinators"`
	Paused     []string `json:"paused_agents"`
	TooMany    bool     `json:"too_many"`
}

func (s *Service) Preview(users []string) Preview {
	p := Preview{Recipients: users, Paused: []string{}, TooMany: len(users) > MaxRecipients}
	for _, u := range users {
		if s.Dir.Kind(u) == KindAgent {
			p.Agents++
			if s.Agents != nil && s.Agents.Paused(u) {
				p.Paused = append(p.Paused, u)
			}
		} else {
			p.People++
		}
	}
	return p
}

// originOf is "human" only for a member and "coordinator" for a coordinator:
// the sender shown is always the real author.
func (s *Service) originOf(author string) string {
	if s.Dir.Kind(author) == KindAgent {
		return "coordinator"
	}
	return "human"
}
