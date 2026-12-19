package chat

import (
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"sort"
	"strconv"
	"strings"
)

// HTTP is the web app's chat and announcement API (members only). Live
// updates come from Firestore listeners in the browser; these endpoints do
// every write and the paged reads. Routes (all JSON):
//
//	GET    /api/chat/channels                          sidebar rows
//	POST   /api/chat/channels                          {name, project?, topic?}
//	POST   /api/chat/dms                               {users: [ids]} -> channel
//	PATCH  /api/chat/channels/{c}                      {topic?, muted?, starred?}
//	POST   /api/chat/channels/{c}/read                 {seq?, unread?} (unread: seq and later count as new)
//	POST   /api/chat/channels/{c}/agents               {agent}
//	POST   /api/chat/channels/{c}/pins                 {seq, pin}
//	GET    /api/chat/channels/{c}/messages             ?before=&since=&thread=&limit=
//	POST   /api/chat/channels/{c}/messages             {text, notify, thread_of?, also_channel?}
//	PATCH  /api/chat/channels/{c}/messages/{seq}       {text}
//	DELETE /api/chat/channels/{c}/messages/{seq}
//	POST   /api/chat/channels/{c}/messages/{seq}/reactions {emoji, add}
//	POST   /api/chat/channels/{c}/images               raw image bytes (Content-Type image/*) -> {id, url}
//	GET    /api/chat/images/{id}                        the image, for people who can read its channel
//	GET    /api/chat/search                            ?q= (Slack filters, see Search)
//	GET    /api/chat/mentions                          messages that @mention me, newest first
//	GET    /api/chat/threads                           threads I started or replied in
//	GET    /api/announcements                          ?author=&limit=
//	POST   /api/announcements                          {kind, text, item?, ack_required?, recipients[], groups[]}
//	GET    /api/announcements/{id}                     announcement + delivery log
//	POST   /api/announcements/{id}/read | /ack
//	POST   /api/announcements/{id}/resend              {agent}
type HTTP struct {
	Chat *Service
	// Auth returns the member id behind a request (memberauth.Verifier).
	Auth func(*http.Request) (string, error)
	Log  *slog.Logger
}

const maxJSON = 64 << 10

// Register mounts the routes on mux.
func (h *HTTP) Register(mux *http.ServeMux) {
	r := func(pattern string, f func(w http.ResponseWriter, r *http.Request, a Actor)) {
		mux.HandleFunc(pattern, h.wrap(f))
	}
	r("GET /api/chat/channels", h.channels)
	r("POST /api/chat/channels", h.createChannel)
	r("POST /api/chat/dms", h.openDM)
	r("PATCH /api/chat/channels/{c}", h.patchChannel)
	r("POST /api/chat/channels/{c}/read", h.markRead)
	r("POST /api/chat/channels/{c}/agents", h.addAgent)
	r("DELETE /api/chat/channels/{c}/agents/{agent}", h.removeAgent)
	r("POST /api/chat/channels/{c}/pins", h.pin)
	r("GET /api/chat/channels/{c}/messages", h.read)
	r("POST /api/chat/channels/{c}/messages", h.post)
	r("PATCH /api/chat/channels/{c}/messages/{seq}", h.edit)
	r("DELETE /api/chat/channels/{c}/messages/{seq}", h.del)
	r("POST /api/chat/channels/{c}/messages/{seq}/reactions", h.react)
	r("POST /api/chat/channels/{c}/images", h.putImage)
	r("GET /api/chat/images/{id}", h.getImage)
	r("GET /api/chat/search", h.search)
	r("GET /api/chat/mentions", h.mentions)
	r("GET /api/chat/threads", h.threads)
	r("GET /api/announcements", h.announcements)
	r("POST /api/announcements", h.announce)
	r("GET /api/announcements/{id}", h.announcement)
	r("POST /api/announcements/{id}/read", h.annMark(RcptRead))
	r("POST /api/announcements/{id}/ack", h.annMark(RcptAcked))
	r("POST /api/announcements/{id}/resend", h.resend)
}

func (h *HTTP) wrap(f func(http.ResponseWriter, *http.Request, Actor)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, err := h.Auth(r)
		if err != nil || id == "" {
			writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "not_signed_in"})
			return
		}
		// Image uploads are raw image/* bodies: a cross-site form can't send those without a preflight either.
		upload := r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/images") && strings.HasPrefix(r.Header.Get("Content-Type"), "image/")
		if r.Method != http.MethodGet && r.Method != http.MethodDelete && !upload &&
			!strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
			// JSON only: a cross-site form cannot send it without a preflight.
			writeJSON(w, http.StatusUnsupportedMediaType, map[string]string{"error": "json_only"})
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		f(w, r, Member(id))
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (h *HTTP) fail(w http.ResponseWriter, err error) {
	code := Code(err)
	st := map[string]int{"not_found": 404, "forbidden": 403, "invalid": 400, "too_large": 413,
		"paused": 409, "budget_exceeded": 429, "rate_limited": 429}[code]
	msg := err.Error()
	if st == 0 {
		st = http.StatusInternalServerError
		msg = "internal error"
		l := h.Log
		if l == nil {
			l = slog.Default()
		}
		l.Error("chat api", "err", err)
	}
	writeJSON(w, st, map[string]string{"error": code, "message": msg})
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxJSON)).Decode(v); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "bad_json"})
		return false
	}
	return true
}

func seqParam(r *http.Request, name string) (int64, bool) {
	s := r.PathValue(name)
	if s == "" {
		s = r.URL.Query().Get(name)
		if s == "" {
			return 0, true
		}
	}
	n, err := strconv.ParseInt(s, 10, 64)
	return n, err == nil && n >= 0
}

func badParam(w http.ResponseWriter, name string) {
	writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid", "message": "bad " + name})
}

// --- channels ---

func (h *HTTP) channels(w http.ResponseWriter, r *http.Request, a Actor) {
	cs, err := h.Chat.Channels(r.Context(), a)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"channels": cs})
}

func (h *HTTP) createChannel(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct{ Name, Project, Topic string }
	if !decode(w, r, &in) {
		return
	}
	c, err := h.Chat.CreateChannel(r.Context(), a, in.Name, in.Project, in.Topic)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, c)
}

func (h *HTTP) openDM(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct{ Users []string }
	if !decode(w, r, &in) {
		return
	}
	c, err := h.Chat.OpenDM(r.Context(), a, in.Users)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, c)
}

func (h *HTTP) patchChannel(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct {
		Topic   *string   `json:"topic"`
		Muted   *bool     `json:"muted"`
		Starred *bool     `json:"starred"`
		WakeOn  *string   `json:"wake_on"`
		Owners  *[]string `json:"owners"`
	}
	if !decode(w, r, &in) {
		return
	}
	c := r.PathValue("c")
	if in.Topic != nil {
		if err := h.Chat.SetTopic(r.Context(), a, c, *in.Topic); err != nil {
			h.fail(w, err)
			return
		}
	}
	if in.WakeOn != nil {
		if err := h.Chat.SetWakeOn(r.Context(), a, c, *in.WakeOn); err != nil {
			h.fail(w, err)
			return
		}
	}
	if in.Owners != nil {
		if err := h.Chat.SetOwners(r.Context(), a, c, *in.Owners); err != nil {
			h.fail(w, err)
			return
		}
	}
	if err := h.Chat.SetPrefs(r.Context(), a, c, in.Muted, in.Starred); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (h *HTTP) markRead(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct {
		Seq    int64 `json:"seq"`
		Unread bool  `json:"unread"`
	}
	if !decode(w, r, &in) {
		return
	}
	mark := h.Chat.MarkRead
	if in.Unread {
		mark = h.Chat.MarkUnread
	}
	if err := mark(r.Context(), a, r.PathValue("c"), in.Seq); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (h *HTTP) addAgent(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct{ Agent string }
	if !decode(w, r, &in) {
		return
	}
	if err := h.Chat.AddAgent(r.Context(), a, r.PathValue("c"), in.Agent); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (h *HTTP) pin(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct {
		Seq int64 `json:"seq"`
		Pin bool  `json:"pin"`
	}
	if !decode(w, r, &in) {
		return
	}
	if err := h.Chat.Pin(r.Context(), a, r.PathValue("c"), in.Seq, in.Pin); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

// --- messages ---

func (h *HTTP) read(w http.ResponseWriter, r *http.Request, a Actor) {
	var in ReadIn
	var ok bool
	in.Channel = r.PathValue("c")
	for name, dst := range map[string]*int64{"before": &in.BeforeSeq, "since": &in.SinceSeq, "thread": &in.ThreadOf} {
		if *dst, ok = seqParam(r, name); !ok {
			badParam(w, name)
			return
		}
	}
	if l := r.URL.Query().Get("limit"); l != "" {
		in.Limit, _ = strconv.Atoi(l)
	}
	p, err := h.Chat.Read(r.Context(), a, in)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, p)
}

func (h *HTTP) post(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct {
		Text        string `json:"text"`
		ThreadOf    int64  `json:"thread_of"`
		AlsoChannel bool   `json:"also_channel"`
		Notify      *bool  `json:"notify"`
	}
	if !decode(w, r, &in) {
		return
	}
	notify := in.Notify != nil && *in.Notify
	res, err := h.Chat.Post(r.Context(), a, PostIn{Channel: r.PathValue("c"), Text: in.Text, ThreadOf: in.ThreadOf, AlsoChannel: in.AlsoChannel, Notify: notify})
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, res)
}

func (h *HTTP) edit(w http.ResponseWriter, r *http.Request, a Actor) {
	seq, ok := seqParam(r, "seq")
	if !ok || seq == 0 {
		badParam(w, "seq")
		return
	}
	var in struct{ Text string }
	if !decode(w, r, &in) {
		return
	}
	m, err := h.Chat.Edit(r.Context(), a, r.PathValue("c"), seq, in.Text)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, m)
}

func (h *HTTP) del(w http.ResponseWriter, r *http.Request, a Actor) {
	seq, ok := seqParam(r, "seq")
	if !ok || seq == 0 {
		badParam(w, "seq")
		return
	}
	if err := h.Chat.Delete(r.Context(), a, r.PathValue("c"), seq); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

func (h *HTTP) react(w http.ResponseWriter, r *http.Request, a Actor) {
	seq, ok := seqParam(r, "seq")
	if !ok || seq == 0 {
		badParam(w, "seq")
		return
	}
	var in struct {
		Emoji string `json:"emoji"`
		Add   *bool  `json:"add"`
	}
	if !decode(w, r, &in) {
		return
	}
	add := in.Add == nil || *in.Add
	res, err := h.Chat.React(r.Context(), a, r.PathValue("c"), seq, in.Emoji, add)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, res)
}

func (h *HTTP) search(w http.ResponseWriter, r *http.Request, a Actor) {
	q := r.URL.Query()
	limit, _ := strconv.Atoi(q.Get("limit"))
	hits, err := h.Chat.Search(r.Context(), a, q.Get("q"), limit)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"hits": hits})
}

// mentions: GET /api/chat/mentions (Slack's Mentions view).
func (h *HTTP) mentions(w http.ResponseWriter, r *http.Request, a Actor) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	hits, err := h.Chat.Mentions(r.Context(), a, limit)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"hits": hits})
}

// threads: GET /api/chat/threads (Slack's Threads view).
func (h *HTTP) threads(w http.ResponseWriter, r *http.Request, a Actor) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	ts, err := h.Chat.Threads(r.Context(), a, limit)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"threads": ts})
}

// --- announcements ---

func (h *HTTP) announcements(w http.ResponseWriter, r *http.Request, a Actor) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	list, err := h.Chat.Announcements(r.Context(), a, r.URL.Query().Get("author"), limit)
	if err != nil {
		h.fail(w, err)
		return
	}
	groups := []string{}
	for g := range h.Chat.Dir.Groups {
		groups = append(groups, g)
	}
	sort.Strings(groups)
	writeJSON(w, 200, map[string]any{"announcements": list, "groups": groups})
}

func (h *HTTP) announce(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct {
		Kind        string   `json:"kind"`
		Text        string   `json:"text"`
		Item        string   `json:"item"`
		AckRequired bool     `json:"ack_required"`
		Recipients  []string `json:"recipients"`
		Groups      []string `json:"groups"`
		DryRun      bool     `json:"dry_run"` // only expand: the composer's confirm line
	}
	if !decode(w, r, &in) {
		return
	}
	if in.DryRun {
		users, err := h.Chat.Expand(a.ID, in.Recipients, in.Groups)
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, 200, h.Chat.Preview(users))
		return
	}
	ann, rc, err := h.Chat.Announce(r.Context(), a, AnnounceIn{Kind: in.Kind, Text: in.Text, Item: in.Item,
		AckRequired: in.AckRequired, Recipients: in.Recipients, Groups: in.Groups})
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"announcement": ann, "receipts": rc})
}

func (h *HTTP) announcement(w http.ResponseWriter, r *http.Request, a Actor) {
	id := r.PathValue("id")
	ann, err := h.Chat.GetAnnouncement(r.Context(), a, id)
	if err != nil {
		h.fail(w, err)
		return
	}
	rc, err := h.Chat.Receipts(r.Context(), a, id)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"announcement": ann, "receipts": rc})
}

func (h *HTTP) annMark(state string) func(http.ResponseWriter, *http.Request, Actor) {
	return func(w http.ResponseWriter, r *http.Request, a Actor) {
		rc, err := h.Chat.MarkAnnouncement(r.Context(), a, r.PathValue("id"), state)
		if err != nil {
			h.fail(w, err)
			return
		}
		writeJSON(w, 200, rc)
	}
}

func (h *HTTP) resend(w http.ResponseWriter, r *http.Request, a Actor) {
	var in struct{ Agent string }
	if !decode(w, r, &in) {
		return
	}
	rc, err := h.Chat.Resend(r.Context(), a, r.PathValue("id"), in.Agent)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, rc)
}

// removeAgent takes a coordinator out of a project channel (a member's action).
func (h *HTTP) removeAgent(w http.ResponseWriter, r *http.Request, a Actor) {
	if a.Kind != KindMember {
		h.fail(w, errf(ErrForbidden, "only members remove coordinators"))
		return
	}
	if err := h.Chat.Join(r.Context(), a, r.PathValue("c"), r.PathValue("agent"), false); err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, 200, map[string]bool{"ok": true})
}

// --- images ---

func (h *HTTP) putImage(w http.ResponseWriter, r *http.Request, a Actor) {
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, MaxImage+1))
	if err != nil || len(data) > MaxImage {
		writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": "too_large", "message": fmt.Sprintf("image over %d KB", MaxImage>>10)})
		return
	}
	id, err := h.Chat.PutImage(r.Context(), a, r.PathValue("c"), data)
	if err != nil {
		h.fail(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{"id": id, "url": "/api/chat/images/" + id})
}

func (h *HTTP) getImage(w http.ResponseWriter, r *http.Request, a Actor) {
	ct, data, err := h.Chat.GetImage(r.Context(), a, r.PathValue("id"))
	if err != nil {
		h.fail(w, err)
		return
	}
	// Ids are content hashes: the bytes never change, so the browser keeps them (private: behind sign-in).
	w.Header().Set("Cache-Control", "private, max-age=31536000, immutable")
	w.Header().Set("Content-Type", ct)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; sandbox")
	_, _ = w.Write(data)
}
