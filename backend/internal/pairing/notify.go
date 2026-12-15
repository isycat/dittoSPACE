package pairing

import (
	"context"
	"fmt"
	"net/http"
	"strings"
	"unicode/utf8"
)

// RouteNotify is a delivery that shows a notification card on the PC
// instead of waking a coordinator (spec §6.4 toasts): an announcement to
// the owner, a mention of the owner, or a coordinator that was paused.
const RouteNotify = "notify"

// Notice kinds and the actions their buttons send back.
const (
	NoticeAnnouncement = "announcement" // action "ack"
	NoticeMention      = "mention"      // action "approve" (👍 on the message)
	NoticePaused       = "paused"       // action "resume"
)

// Notice is one notification card. Title and Body are plain text written
// by dittoSPACE or quoted from a member or coordinator; the companion only
// draws them. Ref names what the action acts on (announcement id,
// "channel/seq", coordinator id); Link is a web app path.
type Notice struct {
	Kind, Title, Body, Ref, Link string
	Coordinator                  string // set when a coordinator is the subject or author (🤖 on the card)
	Detail                       string // announcement: "ack" when it asks to be acknowledged
}

// noticePrefix marks notification deliveries, so their acks need no
// in-memory bookkeeping (Cloud Run instances come and go).
const noticePrefix = "w_ntf_"

func clipRunes(s string, n int) string {
	if utf8.RuneCountInString(s) <= n {
		return s
	}
	r := []rune(s)
	return string(r[:n-1]) + "…"
}

// Notify sends the notice to every paired PC. The PCs belong to the
// owner, so callers only send notices meant for the owner.
func (s *Service) Notify(ctx context.Context, n Notice) {
	if s == nil {
		return
	}
	for _, d := range s.pairedDevices() {
		id := noticePrefix + hashCode(fmt.Sprint(d["id"], n.Kind, n.Ref, s.now().UnixNano()))[:12]
		err := s.Store.MirrorDelivery(ctx, MirroredDelivery{WakeID: id, Route: RouteNotify, Device: d["id"], State: "pending",
			Coordinator: n.Coordinator, Kind: n.Kind, Title: clipRunes(n.Title, 120), Body: clipRunes(n.Body, 400),
			Ref: n.Ref, Link: n.Link, Detail: n.Detail, Created: s.now().UTC()})
		if err != nil {
			s.log().Error("notice", "kind", n.Kind, "device", d["id"], "err", err)
			continue
		}
		s.log().Info("notice sent", "kind", n.Kind, "ref", n.Ref, "device", d["id"], "wake_id", id)
	}
}

// ownNotice reports whether wakeID is a notice sent to device.
func (s *Service) ownNotice(ctx context.Context, wakeID, device string) bool {
	if !strings.HasPrefix(wakeID, noticePrefix) {
		return false
	}
	d, ok, err := s.Store.GetDelivery(ctx, wakeID)
	return err == nil && ok && d.Route == RouteNotify && d.Device == device
}

// NoticeActions carries out a card's button for the owner. Each is nil
// when that part of dittoSPACE is off.
type NoticeActions struct {
	AckAnnouncement func(ctx context.Context, id string) error
	Approve         func(ctx context.Context, channel string, seq int64) error
	Resume          func(ctx context.Context, coordinator string) error
}

var noticeAction = map[string]string{NoticeAnnouncement: "ack", NoticeMention: "approve", NoticePaused: "resume"}

// action handles POST /companion/action {wake_id, action}: a button on a
// notification card. What it acts on comes from the stored delivery, not
// from the request, and only the PC the notice went to may act on it.
func (s *Service) action(w http.ResponseWriter, r *http.Request, device string) {
	var in struct {
		WakeID string `json:"wake_id"`
		Action string `json:"action"`
	}
	if !decode(w, r, &in) {
		return
	}
	if !strings.HasPrefix(in.WakeID, noticePrefix) {
		fail(w, 404, "not_found")
		return
	}
	d, ok, err := s.Store.GetDelivery(r.Context(), in.WakeID)
	if err != nil {
		fail(w, 503, "unavailable")
		return
	}
	if !ok || d.Route != RouteNotify || d.Device != device {
		fail(w, 404, "not_found")
		return
	}
	if noticeAction[d.Kind] != in.Action {
		fail(w, 400, "invalid_action")
		return
	}
	a := s.Actions
	switch d.Kind {
	case NoticeAnnouncement:
		if a.AckAnnouncement == nil {
			fail(w, 409, "unavailable")
			return
		}
		err = a.AckAnnouncement(r.Context(), d.Ref)
	case NoticeMention:
		ch, seqS, _ := strings.Cut(d.Ref, "/")
		var seq int64
		if _, perr := fmt.Sscan(seqS, &seq); perr != nil || ch == "" || a.Approve == nil {
			fail(w, 409, "unavailable")
			return
		}
		err = a.Approve(r.Context(), ch, seq)
	case NoticePaused:
		if a.Resume == nil {
			fail(w, 409, "unavailable")
			return
		}
		err = a.Resume(r.Context(), d.Ref)
	}
	if err != nil {
		s.log().Warn("notice action", "wake_id", in.WakeID, "action", in.Action, "err", err)
		fail(w, 409, "action_failed")
		return
	}
	_ = s.Store.SetDeliveryState(r.Context(), in.WakeID, "acked")
	s.log().Info("notice action", "wake_id", in.WakeID, "action", in.Action, "ref", d.Ref)
	w.WriteHeader(204)
}
