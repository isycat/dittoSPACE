package chat

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"sort"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"cloud.google.com/go/firestore"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
)

// --- pure functions ---

func TestParseMentions(t *testing.T) {
	known := func(id string) (string, bool) { return id, id == "ella" || id == "cad-coord" || id == "code.coord" }
	got := ParseMentions("hi @ella, ping @cad-coord. mail a@ella.com @nobody @ella @code.coord.", known)
	if got := ParseMentions("hey @Ella and @SAM", testDir().Resolve); strings.Join(got, ",") != "ella,sam" {
		t.Fatalf("case-insensitive: %v", got)
	}
	want := []string{"ella", "cad-coord", "code.coord"}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Fatalf("got %v want %v", got, want)
	}
}

func TestDirectoryLiveAgents(t *testing.T) {
	cfg := &config.Config{
		Members:  []config.Member{{ID: "ella", Name: "Ella", Role: "owner"}},
		Runtimes: []config.Runtime{{ID: "antigravity", Kind: "antigravity", Label: "Antigravity"}},
		Agents:   []config.Agent{{ID: "old-coord", Project: "dittocad", Runtime: "antigravity", Enabled: true}},
	}
	dir := DirectoryFrom(cfg)
	if err := cfg.AddAgent(config.Agent{ID: "new-coord", Project: "dittospace", Runtime: "antigravity", Enabled: true}); err != nil {
		t.Fatal(err)
	}
	if got := dir.Kind("new-coord"); got != KindAgent {
		t.Fatalf("Kind(new-coord) = %q, want %q", got, KindAgent)
	}
	if id, ok := dir.Resolve("NEW-COORD"); !ok || id != "new-coord" {
		t.Fatalf("Resolve(NEW-COORD) = %q %v", id, ok)
	}
	if p, ok := dir.AgentProject("new-coord"); !ok || p != "dittospace" {
		t.Fatalf("AgentProject(new-coord) = %q %v", p, ok)
	}
	if rc := dir.RuntimeChannelOf("new-coord"); rc != RuntimeAntigravity {
		t.Fatalf("RuntimeChannelOf(new-coord) = %q", rc)
	}
	s := &Service{Dir: dir}
	if err := s.checkActor(Agent("new-coord", "")); err != nil {
		t.Fatalf("checkActor(new-coord): %v", err)
	}
	if !s.agentInChannel("new-coord", &Channel{ID: "dittospace", Kind: ChanChannel, Project: "dittospace"}) {
		t.Fatal("agentInChannel(new-coord, #dittospace) = false")
	}
	if s.agentInChannel("new-coord", &Channel{ID: "general", Kind: ChanChannel}) {
		t.Fatal("agentInChannel(new-coord, #general) = true; nobody should be subscribed to #general")
	}
	got, err := s.Expand("ella", nil, []string{GroupAllAgents})
	if err != nil || strings.Join(got, ",") != "new-coord,old-coord" {
		t.Fatalf("Expand(all_agents) = %v %v", got, err)
	}
}

func TestNormalizeEmoji(t *testing.T) {
	for in, want := range map[string]string{"👍": "+1", "+1": "+1", ":tada:": "hooray", "❤️": "heart", "🦖": "🦖", "👍🏽": "👍🏽"} {
		if got, ok := NormalizeEmoji(in); !ok || got != want {
			t.Errorf("%q: got %q %v want %q", in, got, ok, want)
		}
	}
	for _, bad := range []string{"", "abc", "👍 👍", "<script>", "1"} {
		if _, ok := NormalizeEmoji(bad); ok {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestDMIDAndNames(t *testing.T) {
	if id, k := DMID([]string{"b", "a", "b"}); id != "dm~a~b" || k != ChanDM {
		t.Fatal(id, k)
	}
	if id, k := DMID([]string{"c", "a", "b"}); id != "gdm~a~b~c" || k != ChanGroupDM {
		t.Fatal(id, k)
	}
	for n, ok := range map[string]bool{"general": true, "ditto-cad_2": true, "": false, "Caps": false, "dm~x": false, "a b": false} {
		if ValidChannelName(n) != ok {
			t.Errorf("%q", n)
		}
	}
}

func testDir() Directory {
	ag := func(id, project, rt string) config.Agent {
		return config.Agent{ID: id, Project: project, Runtime: rt, Route: wake.RouteClaude, Enabled: true, Budget: config.Budget{WakesPerHour: 50}}
	}
	return Directory{
		Members: map[string]bool{"ella": true, "sam": true},
		Agents: map[string]config.Agent{
			"cad-coord": ag("cad-coord", "dittocad", "claude-1"), "code-coord": ag("code-coord", "dittocode", "claude-1"),
			"ag-coord": ag("ag-coord", "moonshine", "antigravity"),
		},
		Groups:       map[string][]string{"cad-team": {"ella", "cad-coord", "code-coord", "ghost"}},
		Participants: map[string][]string{"dittocad": {"code-coord"}},
	}
}

func TestExpand(t *testing.T) {
	s := &Service{Dir: testDir()}
	got, err := s.Expand("ella", []string{"sam"}, []string{"cad-team", GroupRuntime + "antigravity"})
	if err != nil || strings.Join(got, ",") != "ag-coord,cad-coord,code-coord,sam" {
		t.Fatal(got, err)
	}
	got, _ = s.Expand("ella", nil, []string{GroupEveryone})
	if len(got) != 4 { // everyone but the author
		t.Fatal(got)
	}
	got, _ = s.Expand("ella", nil, []string{GroupParticipants + "dittocad"})
	if strings.Join(got, ",") != "cad-coord,code-coord" {
		t.Fatal(got)
	}
	if _, err := s.Expand("ella", []string{"ghost"}, nil); !errors.Is(err, ErrNotFound) {
		t.Fatal(err)
	}
}

// --- Firestore emulator ---

type nopKeys struct{}

func (nopKeys) Encrypt(s string) (string, error) { return s, nil }
func (nopKeys) Decrypt(s string) (string, error) { return s, nil }

type countFirer struct{ n atomic.Int64 }

func (c *countFirer) Fire(context.Context, string, string, string) (wake.FireResult, error) {
	c.n.Add(1)
	return wake.FireResult{Status: 200}, nil
}

type rig struct {
	s     *Service
	d     *wake.Dispatcher
	st    *store.Store
	fire  *countFirer
	ctx   context.Context
	clock *time.Time
}

var projSeq atomic.Int64

func newRig(t *testing.T) *rig {
	t.Helper()
	if os.Getenv("FIRESTORE_EMULATOR_HOST") == "" {
		t.Skip("FIRESTORE_EMULATOR_HOST not set")
	}
	ctx := context.Background()
	// A fresh project per test keeps tests apart on one emulator.
	pid := fmt.Sprintf("demo-chat-%d-%d", time.Now().UnixNano(), projSeq.Add(1))
	fs, err := firestore.NewClientWithDatabase(ctx, pid, "dittospace")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { fs.Close() })
	dir := testDir()
	var agents []config.Agent
	for _, a := range dir.Agents {
		agents = append(agents, a)
	}
	clock := time.Date(2026, 12, 15, 13, 0, 0, 0, time.UTC)
	now := func() time.Time { return clock }
	st, _ := store.New("")
	f := &countFirer{}
	d := &wake.Dispatcher{Store: st, Keys: nopKeys{}, Secrets: &wake.MemSecrets{}, Firer: f, Now: now,
		Config: &config.Config{Agents: agents, Runtimes: []config.Runtime{{ID: "claude-1"}, {ID: "antigravity"}}, Limits: config.DefaultLimits()}}
	for _, a := range agents {
		if err := d.SetWakeTask(a.ID, "https://api.anthropic.com/v1/claude_code/routines/trig_x/fire", "tok"); err != nil {
			t.Fatal(err)
		}
	}
	s := &Service{FS: fs, Dir: dir, Waker: d, Agents: StoreAgents{st}, Now: now}
	for _, c := range [][2]string{{"general", ""}, {"dittocad", "dittocad"}, {"dittocode", "dittocode"}} {
		if err := s.EnsureChannel(ctx, c[0], c[1], ""); err != nil {
			t.Fatal(err)
		}
	}
	return &rig{s: s, d: d, st: st, fire: f, ctx: ctx, clock: &clock}
}

func (r *rig) post(t *testing.T, a Actor, ch, text string, thread int64) *PostResult {
	t.Helper()
	res, err := r.s.Post(r.ctx, a, PostIn{Channel: ch, Text: text, ThreadOf: thread, Notify: true})
	if err != nil {
		t.Fatalf("post %q: %v", text, err)
	}
	return res
}

func (r *rig) agentStatus(id string) (status, reason string) {
	r.st.View(func(st *store.State) {
		if a := st.Agents[id]; a != nil {
			status, reason = a.Status, a.PauseReason
		}
	})
	return
}

func TestHistoryThreadsAndPaging(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	for i := 1; i <= 60; i++ {
		r.post(t, ella, "general", fmt.Sprintf("msg %d", i), 0)
	}
	// Thread on message 5: two replies, one also sent to the channel.
	r.post(t, Member("sam"), "general", "reply a", 5)
	if _, err := r.s.Post(r.ctx, ella, PostIn{Channel: "general", Text: "reply b", ThreadOf: 5, AlsoChannel: true}); err != nil {
		t.Fatal(err)
	}
	if _, err := r.s.Post(r.ctx, ella, PostIn{Channel: "general", Text: "nested", ThreadOf: 61}); !errors.Is(err, ErrInvalid) {
		t.Fatalf("reply to a reply: %v", err)
	}
	p, err := r.s.Read(r.ctx, ella, ReadIn{Channel: "general"})
	if err != nil {
		t.Fatal(err)
	}
	if len(p.Messages) != 50 || !p.More || p.HeadSeq != 62 {
		t.Fatalf("page: %d more=%v head=%d", len(p.Messages), p.More, p.HeadSeq)
	}
	last := p.Messages[len(p.Messages)-1]
	if last.Text != "reply b" || !last.AlsoChannel { // reply a stays in the thread
		t.Fatalf("last = %+v", last)
	}
	if p.Messages[0].Seq >= p.Messages[1].Seq {
		t.Fatal("not oldest first")
	}
	older, _ := r.s.Read(r.ctx, ella, ReadIn{Channel: "general", BeforeSeq: p.Messages[0].Seq})
	if len(older.Messages) != 11 || older.More || older.Messages[0].Seq != 1 {
		t.Fatalf("older: %d more=%v", len(older.Messages), older.More)
	}
	th, _ := r.s.Read(r.ctx, ella, ReadIn{Channel: "general", ThreadOf: 5})
	if len(th.Messages) != 3 || th.Messages[0].ReplyCount != 2 || th.Messages[0].LastReplyAt == nil || th.Messages[2].Text != "reply b" {
		t.Fatalf("thread: %+v", th.Messages)
	}
	newer, _ := r.s.Read(r.ctx, ella, ReadIn{Channel: "general", SinceSeq: 59})
	if len(newer.Messages) != 2 { // 60 and 62 (61 is thread-only)
		t.Fatalf("since: %+v", newer.Messages)
	}
}

func TestPlainChatNeverWakesMentionDoes(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	if res := r.post(t, ella, "dittocad", "talking about cad-coord without a mention", 0); res.EventID != "" {
		t.Fatal("plain message made an event")
	}
	res := r.post(t, ella, "dittocad", "@cad-coord please look, cc @sam", 0)
	if len(res.Wakes) != 1 || res.Wakes[0].Agent != "cad-coord" || res.Wakes[0].Result != "new_wake" {
		t.Fatalf("wakes: %+v", res.Wakes)
	}
	if r.fire.n.Load() != 1 {
		t.Fatalf("fires %d", r.fire.n.Load())
	}
	// The agent reads its inbox and sees the message as untrusted data.
	r.wantInline(t, "cad-coord", res.Wakes[0].WakeID, "chat.mention")
	// sam has a mention badge until they read the channel.
	chans, _ := r.s.Channels(r.ctx, Member("sam"))
	var cad ChannelInfo
	for _, c := range chans {
		if c.ID == "dittocad" {
			cad = c
		}
	}
	if cad.Mentions != 1 || cad.Unread != 2 {
		t.Fatalf("sam's dittocad row: %+v", cad)
	}
	if err := r.s.MarkRead(r.ctx, Member("sam"), "dittocad", 0); err != nil {
		t.Fatal(err)
	}
	chans, _ = r.s.Channels(r.ctx, Member("sam"))
	for _, c := range chans {
		if c.ID == "dittocad" && (c.Mentions != 0 || c.Unread != 0) {
			t.Fatalf("after read: %+v", c)
		}
	}
}

func TestDMsWakeAndArePrivate(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	dm, err := r.s.OpenDM(r.ctx, ella, []string{"cad-coord"})
	if err != nil || dm.ID != "dm~cad-coord~ella" {
		t.Fatal(dm, err)
	}
	again, _ := r.s.OpenDM(r.ctx, Agent("cad-coord", ""), []string{"ella"})
	if again.ID != dm.ID {
		t.Fatal("same pair, different DM")
	}
	res := r.post(t, ella, dm.ID, "no mention needed in a DM", 0)
	if len(res.Wakes) != 1 || res.Wakes[0].Agent != "cad-coord" {
		t.Fatalf("DM did not wake: %+v", res.Wakes)
	}
	if _, err := r.s.Read(r.ctx, Member("sam"), ReadIn{Channel: dm.ID}); !errors.Is(err, ErrForbidden) {
		t.Fatalf("outsider read DM: %v", err)
	}
	if _, err := r.s.Read(r.ctx, Agent("code-coord", ""), ReadIn{Channel: dm.ID}); !errors.Is(err, ErrForbidden) {
		t.Fatalf("other agent read DM: %v", err)
	}
	// The agent's channel list: its project channel and the DM; not general (nobody is subscribed) or dittocode.
	chans, _ := r.s.Channels(r.ctx, Agent("cad-coord", ""))
	var ids []string
	for _, c := range chans {
		ids = append(ids, c.ID)
	}
	if strings.Join(ids, ",") != "dittocad,dm~cad-coord~ella" {
		t.Fatalf("agent channels: %v", ids)
	}
}

func TestAgentPostRules(t *testing.T) {
	r := newRig(t)
	cad := Agent("cad-coord", "")
	// Channels are public: a coordinator can raise something in another
	// project's channel.
	r.post(t, cad, "dittocode", "bug report for dittocode", 0)
	r.post(t, cad, "general", "hello all", 0)
	r.post(t, cad, "dittocad", "own channel", 0)
	// A participant may post in the collaborative project's channel.
	r.post(t, Agent("code-coord", ""), "dittocad", "participant here", 0)
	// A member can add an agent to a channel.
	if err := r.s.AddAgent(r.ctx, Member("ella"), "dittocode", "cad-coord"); err != nil {
		t.Fatal(err)
	}
	r.post(t, cad, "dittocode", "now allowed", 0)
	if _, err := r.s.Post(r.ctx, cad, PostIn{Channel: "general", Text: strings.Repeat("x", MaxText+1)}); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("over cap: %v", err)
	}
	if _, err := r.s.CreateChannel(r.ctx, cad, "botland", "", ""); !errors.Is(err, ErrForbidden) {
		t.Fatalf("agent created channel: %v", err)
	}
}

func TestAgentPingPongIsCapped(t *testing.T) {
	r := newRig(t)
	cad, code := Agent("cad-coord", ""), Agent("code-coord", "")
	var last *PostResult
	for i := 0; i < 4; i++ {
		last = r.post(t, cad, "general", "@code-coord again", 0)
	}
	if last.Wakes[0].Result != "skipped" || last.Wakes[0].Reason != "pair_cap" {
		t.Fatalf("4th agent-to-agent mention: %+v", last.Wakes)
	}
	// Self-mention never wakes.
	if res := r.post(t, code, "general", "note to @code-coord", 0); len(res.Wakes) != 0 {
		t.Fatalf("self wake: %+v", res.Wakes)
	}
}

func TestAgentChatBudgetPauses(t *testing.T) {
	r := newRig(t)
	cad := Agent("cad-coord", "")
	for i := 0; i < AgentPostsPerHour; i++ {
		r.post(t, cad, "dittocad", fmt.Sprintf("post %d", i), 0)
	}
	if _, err := r.s.Post(r.ctx, cad, PostIn{Channel: "dittocad", Text: "one too many"}); !errors.Is(err, ErrBudget) {
		t.Fatalf("61st post: %v", err)
	}
	if st, why := r.agentStatus("cad-coord"); st != "paused" || !strings.Contains(why, "chat budget") {
		t.Fatalf("status %s %s", st, why)
	}
	p, _ := r.s.Read(r.ctx, Member("ella"), ReadIn{Channel: "dittocad", Limit: 1})
	if m := p.Messages[0]; m.Kind != KindSystem || !strings.Contains(m.Text, "cad-coord paused") {
		t.Fatalf("no system notice: %+v", m)
	}
	if _, err := r.s.Post(r.ctx, cad, PostIn{Channel: "dittocad", Text: "still?"}); !errors.Is(err, ErrPaused) {
		t.Fatalf("paused agent posted: %v", err)
	}
	// A member resumes it; next hour the counter starts again.
	r.d.Resume("cad-coord")
	*r.clock = r.clock.Add(time.Hour)
	r.post(t, cad, "dittocad", "back", 0)
}

func TestReactionsAndApproval(t *testing.T) {
	r := newRig(t)
	cad := Agent("cad-coord", "")
	m := r.post(t, cad, "dittocad", "Shall I merge the fillet fix?", 0).Message
	// Agent reactions are social only.
	res, err := r.s.React(r.ctx, Agent("code-coord", ""), "dittocad", m.Seq, "👀", true)
	if err != nil || res.EventID != "" || len(res.Reactions["eyes"]) != 1 {
		t.Fatalf("agent react: %+v %v", res, err)
	}
	if res, err = r.s.React(r.ctx, Agent("code-coord", ""), "dittocad", m.Seq, "👍", true); err != nil || res.EventID != "" {
		t.Fatalf("agent 👍 made an event: %+v %v", res, err)
	}
	// A member's 👍 on an agent message is an approval for that agent.
	res, err = r.s.React(r.ctx, Member("ella"), "dittocad", m.Seq, "👍", true)
	if err != nil || res.EventID == "" || len(res.Wakes) != 1 || res.Wakes[0].Agent != "cad-coord" {
		t.Fatalf("approval: %+v %v", res, err)
	}
	if got := res.Reactions["+1"]; strings.Join(got, ",") != "code-coord,ella" {
		t.Fatalf("+1 = %v", got)
	}
	r.wantInline(t, "cad-coord", res.Wakes[0].WakeID, "chat.approved")
	// Reacting again with add=true is a no-op; removing works.
	res, _ = r.s.React(r.ctx, Member("ella"), "dittocad", m.Seq, "+1", true)
	if res.Added || res.EventID != "" {
		t.Fatal("double add")
	}
	res, _ = r.s.React(r.ctx, Member("ella"), "dittocad", m.Seq, "+1", false)
	if strings.Join(res.Reactions["+1"], ",") != "code-coord" {
		t.Fatalf("after remove: %v", res.Reactions)
	}
	// 👍 on a person's message is social only.
	pm := r.post(t, Member("sam"), "dittocad", "lunch?", 0).Message
	if res, _ = r.s.React(r.ctx, Member("ella"), "dittocad", pm.Seq, "👍", true); res.EventID != "" {
		t.Fatal("approval event on a person's message")
	}
}

func TestEditDeletePinsTopic(t *testing.T) {
	r := newRig(t)
	ella, sam := Member("ella"), Member("sam")
	m := r.post(t, ella, "general", "typo here", 0).Message
	if _, err := r.s.Edit(r.ctx, sam, "general", m.Seq, "hijack"); !errors.Is(err, ErrForbidden) {
		t.Fatalf("edit others: %v", err)
	}
	e, err := r.s.Edit(r.ctx, ella, "general", m.Seq, "fixed, @sam")
	if err != nil || e.EditedAt == nil || strings.Join(e.Mentions, ",") != "sam" {
		t.Fatal(e, err)
	}
	if err := r.s.Pin(r.ctx, sam, "general", m.Seq, true); err != nil {
		t.Fatal(err)
	}
	if err := r.s.SetTopic(r.ctx, ella, "general", "Everything ditto"); err != nil {
		t.Fatal(err)
	}
	c, _ := r.s.Channel(r.ctx, ella, "general")
	if len(c.Pins) != 1 || c.Topic != "Everything ditto" {
		t.Fatalf("%+v", c)
	}
	if err := r.s.Delete(r.ctx, ella, "general", m.Seq); err != nil {
		t.Fatal(err)
	}
	p, _ := r.s.Read(r.ctx, ella, ReadIn{Channel: "general"})
	if !p.Messages[0].Deleted || p.Messages[0].Text != "" {
		t.Fatalf("%+v", p.Messages[0])
	}
	if _, err := r.s.React(r.ctx, sam, "general", m.Seq, "+1", true); !errors.Is(err, ErrNotFound) {
		t.Fatalf("react on deleted: %v", err)
	}
	starred := true
	if err := r.s.SetPrefs(r.ctx, sam, "general", nil, &starred); err != nil {
		t.Fatal(err)
	}
	chans, _ := r.s.Channels(r.ctx, sam)
	if chans[0].ID != "general" || !chans[0].Starred {
		t.Fatalf("starred first: %+v", chans[0])
	}
}

func TestAnnouncementDeliveryLog(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	// ag-coord is paused: it is skipped and keeps the entry in its inbox.
	StoreAgents{r.st}.Pause("ag-coord", "wake budget exceeded")
	ann, rc, err := r.s.Announce(r.ctx, ella, AnnounceIn{Kind: AnnAlert, Text: "Release freeze until 18:00", AckRequired: true, Groups: []string{GroupEveryone}})
	if err != nil {
		t.Fatal(err)
	}
	if len(ann.Recipients) != 4 || ann.Counts["sent"] != 3 || ann.Counts["skipped"] != 1 {
		t.Fatalf("ann %+v", ann)
	}
	byUser := map[string]Receipt{}
	for _, x := range rc {
		byUser[x.User] = x
	}
	if byUser["sam"].State != RcptDelivered || byUser["cad-coord"].State != RcptDelivered || byUser["cad-coord"].WakeID == "" {
		t.Fatalf("receipts %+v", byUser)
	}
	if x := byUser["ag-coord"]; x.State != RcptSkipped || !strings.HasPrefix(x.SkipReason, "paused") {
		t.Fatalf("paused receipt %+v", x)
	}
	// The agent sees it in its inbox and acknowledges.
	r.wantInline(t, "cad-coord", byUser["cad-coord"].WakeID, "announcement.alert")
	if x, err := r.s.MarkAnnouncement(r.ctx, Agent("cad-coord", ""), ann.ID, RcptAcked); err != nil || x.State != RcptAcked || x.ReadAt == nil {
		t.Fatal(x, err)
	}
	if _, err := r.s.MarkAnnouncement(r.ctx, Member("sam"), ann.ID, RcptRead); err != nil {
		t.Fatal(err)
	}
	// Resume and resend to the skipped agent.
	r.d.Resume("ag-coord")
	if x, err := r.s.Resend(r.ctx, ella, ann.ID, "ag-coord"); err != nil || x.State == RcptSkipped {
		t.Fatal(x, err)
	}
	got, _ := r.s.GetAnnouncement(r.ctx, ella, ann.ID)
	if c := got.Counts; c["sent"] != 4 || c["skipped"] != 0 || c["read"] != 2 || c["acked"] != 1 {
		t.Fatalf("counts %+v", c)
	}
	log, _ := r.s.Receipts(r.ctx, ella, ann.ID)
	if len(log) != 4 {
		t.Fatalf("log %+v", log)
	}
	if _, err := r.s.Receipts(r.ctx, Agent("cad-coord", ""), ann.ID); !errors.Is(err, ErrForbidden) {
		t.Fatal("agent read the delivery log")
	}
	list, _ := r.s.Announcements(r.ctx, Agent("code-coord", ""), "", 10)
	if len(list) != 1 {
		t.Fatalf("agent list %+v", list)
	}
	// Agents cannot announce (Q26); members are capped per day.
	if _, _, err := r.s.Announce(r.ctx, Agent("cad-coord", ""), AnnounceIn{Text: "x", Recipients: []string{"ella"}}); !errors.Is(err, ErrForbidden) {
		t.Fatal(err)
	}
	for i := 1; i < AnnouncementsDaily; i++ {
		if _, _, err := r.s.Announce(r.ctx, ella, AnnounceIn{Text: "note", Recipients: []string{"sam"}}); err != nil {
			t.Fatal(i, err)
		}
	}
	if _, _, err := r.s.Announce(r.ctx, ella, AnnounceIn{Text: "21st", Recipients: []string{"sam"}}); !errors.Is(err, ErrRate) {
		t.Fatalf("21st: %v", err)
	}
}

func TestChannelPostWakesFollowers(t *testing.T) {
	r := newRig(t)
	r.s.Dir.Followers = func(p string) []string {
		var out []string
		for id, a := range r.s.Dir.Agents {
			if a.Project == p || (p == "dittocad" && id == "ag-coord") { // ag-coord subscribes to dittocad
				out = append(out, id)
			}
		}
		sort.Strings(out)
		return out
	}
	woke := func(res *PostResult) []string {
		var ids []string
		for _, o := range res.Wakes {
			if o.WakeID != "" {
				ids = append(ids, o.Agent)
			}
		}
		sort.Strings(ids)
		return ids
	}
	// A member's plain post wakes every follower of the project.
	if got := woke(r.post(t, Member("ella"), "dittocad", "the export is broken", 0)); strings.Join(got, ",") != "ag-coord,cad-coord" {
		t.Fatalf("member post woke %v", got)
	}
	// Another project's coordinator can just post there; it wakes the
	// followers, never itself.
	res := r.post(t, Agent("code-coord", ""), "dittocad", "bug: sketch import fails", 0)
	if len(res.Wakes) == 0 {
		t.Fatal("coordinator post woke nobody")
	}
	for _, o := range res.Wakes {
		if o.Agent == "code-coord" {
			t.Fatal("a sender must not wake itself")
		}
	}
	// notify=false (owner 2026-12-16): a quiet post wakes no follower, but a
	// direct @mention in it still reaches who it names.
	quiet, err := r.s.Post(r.ctx, Agent("code-coord", ""), PostIn{Channel: "dittocad", Text: "progress: 3 of 5 done"})
	if err != nil {
		t.Fatal(err)
	}
	if got := woke(quiet); len(got) != 0 {
		t.Fatalf("quiet post woke %v", got)
	}
	quiet, err = r.s.Post(r.ctx, Agent("code-coord", ""), PostIn{Channel: "dittocad", Text: "@cad-coord quick note"})
	if err != nil {
		t.Fatal(err)
	}
	if got := woke(quiet); strings.Join(got, ",") != "cad-coord" {
		t.Fatalf("quiet post with a mention woke %v", got)
	}
	// wake_on: mentions turns plain-post wakes off; mentions still wake.
	if err := r.s.SetWakeOn(r.ctx, Member("ella"), "dittocad", WakeOnMentions); err != nil {
		t.Fatal(err)
	}
	if res := r.post(t, Member("ella"), "dittocad", "just chatting", 0); len(res.Wakes) != 0 {
		t.Fatalf("mentions-only channel woke %v", res.Wakes)
	}
	// @all (owner 2026-12-16) reaches every follower even in a quiet post in a
	// mentions-only channel, from a coordinator too, and flags it for people.
	all, err := r.s.Post(r.ctx, Agent("code-coord", ""), PostIn{Channel: "dittocad", Text: "@all heads up: main is frozen"})
	if err != nil {
		t.Fatal(err)
	}
	if got := woke(all); strings.Join(got, ",") != "ag-coord,cad-coord" {
		t.Fatalf("@all woke %v", got)
	}
	if !mentionsUser(&Doc{Mentions: all.Message.Mentions}, "ella") {
		t.Fatalf("@all not a mention for ella: %v", all.Message.Mentions)
	}
	if err := r.s.SetWakeOn(r.ctx, Agent("cad-coord", ""), "dittocad", WakeOnAll); !errors.Is(err, ErrForbidden) {
		t.Fatalf("coordinator changed wake_on: %v", err)
	}
}

// Joining a project channel is the "actively working" flag (owner 17:00):
// own coordinators can't leave, others join and leave themselves only.
func TestJoinLeave(t *testing.T) {
	r := newRig(t)
	var calls []string
	r.s.OnJoin = func(agent, project string, on bool) error {
		calls = append(calls, fmt.Sprintf("%s|%s|%v", agent, project, on))
		return nil
	}
	if err := r.s.Join(r.ctx, Agent("cad-coord", ""), "dittocad", "", false); !errors.Is(err, ErrForbidden) {
		t.Fatalf("own coordinator left: %v", err)
	}
	if err := r.s.Join(r.ctx, Agent("ag-coord", ""), "dittocad", "", true); err != nil {
		t.Fatal(err)
	}
	// A coordinator acts only for itself, whatever id it passes.
	if err := r.s.Join(r.ctx, Agent("ag-coord", ""), "dittocad", "code-coord", false); err != nil {
		t.Fatal(err)
	}
	if err := r.s.Join(r.ctx, Member("ella"), "dittocad", "code-coord", true); err != nil {
		t.Fatal(err)
	}
	if err := r.s.Join(r.ctx, Member("ella"), "dittocad", "nobody", true); !errors.Is(err, ErrNotFound) {
		t.Fatalf("unknown coordinator joined: %v", err)
	}
	want := "ag-coord|dittocad|true,ag-coord|dittocad|false,code-coord|dittocad|true"
	if got := strings.Join(calls, ","); got != want {
		t.Fatalf("joins %s, want %s", got, want)
	}
}

// A coordinator's former id still resolves to it, so old @mentions and DMs route (owner 16:28).
func TestResolveRenamed(t *testing.T) {
	d := testDir()
	var cur string
	for id := range d.Agents {
		cur = id
		break
	}
	d.Renamed = map[string]string{"old-coord": cur}
	if id, ok := d.Resolve("Old-Coord"); !ok || id != cur {
		t.Fatalf("old id -> %q %v, want %q", id, ok, cur)
	}
	if got := ParseMentions("hi @old-coord", d.Resolve); len(got) != 1 || got[0] != cur {
		t.Fatalf("mention: %v", got)
	}
}

func TestMarkUnread(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	r.post(t, ella, "dittocad", "one", 0)
	res := r.post(t, ella, "dittocad", "two", 0)
	if err := r.s.MarkRead(r.ctx, Member("sam"), "dittocad", 0); err != nil {
		t.Fatal(err)
	}
	// Mark unread from the newest message: one unread again; a seq past the end is refused.
	if err := r.s.MarkUnread(r.ctx, Member("sam"), "dittocad", res.Message.Seq); err != nil {
		t.Fatal(err)
	}
	chans, _ := r.s.Channels(r.ctx, Member("sam"))
	for _, c := range chans {
		if c.ID == "dittocad" && c.Unread != 1 {
			t.Fatalf("after mark unread: %+v", c)
		}
	}
	if err := r.s.MarkUnread(r.ctx, Member("sam"), "dittocad", res.Message.Seq+5); !errors.Is(err, ErrInvalid) {
		t.Fatalf("mark unread past the end: %v", err)
	}
	if err := r.s.MarkUnread(r.ctx, Member("sam"), "dittocad", res.Message.Seq-1); err != nil {
		t.Fatal(err)
	}
	chans, _ = r.s.Channels(r.ctx, Member("sam"))
	for _, c := range chans {
		if c.ID == "dittocad" && c.Unread != 2 {
			t.Fatalf("after mark unread from the first: %+v", c)
		}
	}
}

// wantInline checks that the wake carried exactly one event of this type
// inline (in its text), so inbox_read with the wake id acks and repeats nothing.
func (r *rig) wantInline(t *testing.T, agent, wakeID, typ string) {
	t.Helper()
	var got []string
	r.d.Store.View(func(st *store.State) {
		if dl := st.Deliveries[wakeID]; dl != nil {
			for _, id := range dl.Inline {
				got = append(got, st.Events[id].Type)
			}
		}
	})
	if len(got) != 1 || got[0] != typ {
		t.Fatalf("inline events of %s: %v, want [%s]", wakeID, got, typ)
	}
	ib, err := r.d.InboxRead(agent, wakeID, 10)
	if err != nil || ib.Wake != wakeID || len(ib.Events) != 0 {
		t.Fatalf("inbox_read after an inline wake: %+v %v", ib, err)
	}
}

func TestImages(t *testing.T) {
	r := newRig(t)
	ella, sam := Member("ella"), Member("sam")
	png := append([]byte("\x89PNG\r\n\x1a\n"), make([]byte, 64)...)
	id, err := r.s.PutImage(r.ctx, ella, "dittocad", png)
	if err != nil || len(id) != 32 {
		t.Fatal(id, err)
	}
	again, _ := r.s.PutImage(r.ctx, ella, "dittocad", png)
	if again != id {
		t.Fatal("same image in the same channel got a new id")
	}
	ct, data, err := r.s.GetImage(r.ctx, sam, id)
	if err != nil || ct != "image/png" || len(data) != len(png) {
		t.Fatal(ct, len(data), err)
	}
	// A DM image is only for the DM's members.
	dm, _ := r.s.OpenDM(r.ctx, ella, []string{"cad-coord"})
	did, err := r.s.PutImage(r.ctx, ella, dm.ID, png)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := r.s.GetImage(r.ctx, sam, did); !errors.Is(err, ErrNotFound) {
		t.Fatalf("outsider read a DM image: %v", err)
	}
	if _, _, err := r.s.GetImage(r.ctx, Agent("cad-coord", ""), did); err != nil {
		t.Fatalf("DM member: %v", err)
	}
	if _, err := r.s.PutImage(r.ctx, ella, "dittocad", []byte("<svg onload=alert(1)>")); !errors.Is(err, ErrInvalid) {
		t.Fatalf("svg/html accepted: %v", err)
	}
	if _, err := r.s.PutImage(r.ctx, ella, "dittocad", append(png, make([]byte, MaxImage)...)); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("too large: %v", err)
	}
	if _, _, err := r.s.GetImage(r.ctx, ella, "../x"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("bad id: %v", err)
	}
}

func TestImageHTTP(t *testing.T) {
	r := newRig(t)
	mux := http.NewServeMux()
	(&HTTP{Chat: r.s, Auth: func(*http.Request) (string, error) { return "ella", nil }}).Register(mux)
	do := func(method, path, ctype string, body []byte) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, bytes.NewReader(body))
		if ctype != "" {
			req.Header.Set("Content-Type", ctype)
		}
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, req)
		return rec
	}
	png := append([]byte("\x89PNG\r\n\x1a\n"), make([]byte, 32)...)
	if rec := do("POST", "/api/chat/channels/dittocad/images", "text/plain", png); rec.Code != 415 {
		t.Fatalf("text/plain upload: %d", rec.Code)
	}
	rec := do("POST", "/api/chat/channels/dittocad/images", "image/png", png)
	var out struct{ ID, URL string }
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if rec.Code != 201 || out.URL != "/api/chat/images/"+out.ID {
		t.Fatalf("upload: %d %s", rec.Code, rec.Body)
	}
	got := do("GET", out.URL, "", nil)
	if got.Code != 200 || got.Header().Get("Content-Type") != "image/png" || !strings.Contains(got.Header().Get("Cache-Control"), "immutable") || !bytes.Equal(got.Body.Bytes(), png) {
		t.Fatalf("get: %d %v", got.Code, got.Header())
	}
	if rec := do("POST", "/api/chat/channels/dittocad/images", "image/png", make([]byte, MaxImage+10)); rec.Code != 413 {
		t.Fatalf("too large: %d", rec.Code)
	}
}

// #general has no subscribers (owner 2026-12-18): coordinators are not listed
// as members of #general, plain posts alert no one, and only explicit @name,
// @all, or @all-coordinators mentions notify/wake people.
func TestGeneralUnsubscribedMentionsOnly(t *testing.T) {
	r := newRig(t)
	ella := Member("ella")
	cad := Agent("cad-coord", "")

	if err := r.s.EnsureGeneralChannel(r.ctx); err != nil {
		t.Fatal(err)
	}
	ch, err := r.s.Channel(r.ctx, ella, "general")
	if err != nil {
		t.Fatal(err)
	}
	if ch.WakeOn != WakeOnMentions {
		t.Fatalf("#general wake_on = %q, want %q", ch.WakeOn, WakeOnMentions)
	}
	if err := r.s.SetWakeOn(r.ctx, ella, "general", WakeOnAll); !errors.Is(err, ErrInvalid) {
		t.Fatalf("SetWakeOn(general, all) = %v, want ErrInvalid", err)
	}
	if err := r.s.Join(r.ctx, cad, "general", "", true); !errors.Is(err, ErrInvalid) {
		t.Fatalf("Join(general) = %v, want ErrInvalid", err)
	}
	chans, err := r.s.Channels(r.ctx, cad)
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range chans {
		if c.ID == "general" {
			t.Fatalf("coordinator should not be subscribed to #general: %+v", chans)
		}
	}

	var notices []PCNotice
	r.s.Notify = func(_ context.Context, n PCNotice) { notices = append(notices, n) }

	// Plain post in #general (even with notify=true) wakes and alerts nobody.
	if res := r.post(t, ella, "general", "just chatting in general", 0); len(res.Wakes) != 0 || len(notices) != 0 {
		t.Fatalf("plain #general post alerted someone: wakes=%+v notices=%+v", res.Wakes, notices)
	}
	if res := r.post(t, cad, "general", "bot update in general", 0); len(res.Wakes) != 0 || len(notices) != 0 {
		t.Fatalf("plain coordinator #general post alerted someone: wakes=%+v notices=%+v", res.Wakes, notices)
	}

	// Explicit @all notifies members and wakes all coordinators.
	res := r.post(t, ella, "general", "@all heads up", 0)
	if got := woken(res); strings.Join(got, ",") != "ag-coord,cad-coord,code-coord" {
		t.Fatalf("@all in #general woke %v", got)
	}
	if len(notices) == 0 {
		t.Fatalf("@all in #general sent no member notice")
	}

	// Explicit @all-coordinators wakes all coordinators (and no member PC notice).
	notices = nil
	res = r.post(t, ella, "general", "@all-coordinators sync up", 0)
	if got := woken(res); strings.Join(got, ",") != "ag-coord,cad-coord,code-coord" {
		t.Fatalf("@all-coordinators in #general woke %v", got)
	}
	if len(notices) != 0 {
		t.Fatalf("@all-coordinators sent member notice: %+v", notices)
	}
}
