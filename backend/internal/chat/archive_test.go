package chat

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func TestRenderParseRoundTrip(t *testing.T) {
	at := time.Date(2026, 12, 15, 13, 0, 0, 0, time.UTC)
	ed := at.Add(time.Minute)
	c := &Channel{ID: "dm~cad-coord~erin", Kind: ChanDM, Name: "cad-coord, erin", Members: []string{"cad-coord", "erin"}}
	in := []Message{
		{Seq: 1, Author: "erin", Kind: KindMember, Text: "line one\n\n## 99 not a heading\n```yaml\nauthor: evil\n```\n> quoted", At: at,
			Mentions: []string{"cad-coord"}, Reactions: map[string][]string{"+1": {"cad-coord"}, "🦖": {"erin"}}, ReplyCount: 1, InChannel: true},
		{Seq: 2, Author: "cad-coord", Kind: KindAgent, Text: "reply", ThreadOf: 1, At: at, EditedAt: &ed, Reactions: map[string][]string{}},
		{Seq: 3, Author: "erin", Kind: KindMember, Deleted: true, At: at, InChannel: true, Reactions: map[string][]string{}},
	}
	b, err := RenderDay(c, "2026-12-15", in)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(b, []byte("{\"")) {
		t.Fatalf("JSON in archive:\n%s", b)
	}
	c2, out, err := ParseDay(b)
	if err != nil {
		t.Fatal(err)
	}
	if c2.ID != c.ID || len(c2.Members) != 2 || len(out) != 3 {
		t.Fatalf("%+v %d\n%s", c2, len(out), b)
	}
	if out[0].Text != in[0].Text || out[0].Author != "erin" || out[0].Reactions["🦖"][0] != "erin" || !out[0].InChannel {
		t.Fatalf("msg 1: %+v\n%s", out[0], b)
	}
	if out[1].ThreadOf != 1 || out[1].EditedAt == nil || out[1].InChannel || !out[2].Deleted {
		t.Fatalf("msgs: %+v", out[1:])
	}
	if ArchivePath("general", "2026-12-15") != "chat/general/2026/2026-12-15.md" || ArchivePath(c.ID, "2026-12-15") != "chat/dm/dm~cad-coord~erin/2026/2026-12-15.md" {
		t.Fatal("paths")
	}
}

func TestSearchFiltersAndPrivacy(t *testing.T) {
	x := NewIndex()
	at := time.Date(2026, 12, 10, 9, 0, 0, 0, time.UTC)
	x.Put("general", &Message{Seq: 1, Author: "erin", Kind: KindMember, Text: "The fillet crash is back", At: at})
	x.Put("examplecad", &Message{Seq: 1, Author: "cad-coord", Kind: KindAgent, Text: "Fillet fix: https://example.org/pull/9", At: at.Add(48 * time.Hour)})
	x.Put("dm~erin~sam", &Message{Seq: 1, Author: "sam", Kind: KindMember, Text: "secret fillet plans", At: at})
	x.Put("general", &Message{Seq: 2, Author: "system", Kind: KindSystem, Text: "fillet paused", At: at})
	erin, cad := Member("erin"), Agent("cad-coord", "")
	run := func(a Actor, q string) []Hit {
		return x.Search(ParseQuery(q), func(c string) bool { return canReadID(a, c) }, 20)
	}
	if h := run(erin, "fill"); len(h) != 3 || h[0].Channel != "examplecad" {
		t.Fatalf("prefix: %+v", h)
	}
	if h := run(cad, "fillet"); len(h) != 2 {
		t.Fatalf("agent sees a DM it is not in: %+v", h)
	}
	if h := run(erin, "fillet in:#general from:@erin"); len(h) != 1 || h[0].Seq != 1 {
		t.Fatalf("in/from: %+v", h)
	}
	if h := run(erin, "has:link"); len(h) != 1 || h[0].Channel != "examplecad" {
		t.Fatalf("has:link: %+v", h)
	}
	if h := run(erin, "fillet after:2026-12-11"); len(h) != 1 {
		t.Fatalf("after: %+v", h)
	}
	if h := run(erin, "fillet before:2026-12-11"); len(h) != 2 {
		t.Fatalf("before: %+v", h)
	}
	x.Put("general", &Message{Seq: 1, Deleted: true})
	if h := run(erin, "crash"); len(h) != 0 {
		t.Fatal("deleted message still found")
	}
	b, _ := x.Marshal()
	y, err := UnmarshalIndex(b)
	if err != nil || y.Len() != 2 {
		t.Fatal(err, y.Len())
	}
}

type memBlob struct{ b []byte }

func (m *memBlob) Load() ([]byte, error) { return m.b, nil }
func (m *memBlob) Save(b []byte) error   { m.b = append([]byte(nil), b...); return nil }

func TestArchiveFlushRestoreAndIndex(t *testing.T) {
	r := newRig(t)
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	com := RemoteCommitter{Remote: repo, AuthorName: "dittoSPACE", AuthorEmail: "chat@dittospace.invalid"}
	blob := &memBlob{}
	r.s.Archive, r.s.IndexBlob, r.s.Index = com, blob, NewIndex()
	erin := Member("erin")
	// 49 messages: nothing archived yet; the 50th triggers a flush.
	for i := 1; i < FlushEvery; i++ {
		r.post(t, erin, "general", "hello world "+itoa(int64(i)), 0)
	}
	if files, _ := com.ArchiveFiles(r.ctx); len(files) != 0 {
		t.Fatalf("flushed early: %v", len(files))
	}
	r.post(t, erin, "general", "fiftieth", 0)
	files, err := com.ArchiveFiles(r.ctx)
	if err != nil || len(files) != 1 {
		t.Fatal(len(files), err)
	}
	day := files["chat/general/2026/2026-12-15.md"]
	if !bytes.Contains(day, []byte("> fiftieth")) {
		t.Fatalf("archive:\n%s", day)
	}
	if len(blob.b) == 0 {
		t.Fatal("index not saved after flush")
	}
	// A DM, an edit of an archived message (dirty day) and a reaction.
	dm, _ := r.s.OpenDM(r.ctx, erin, []string{"sam"})
	r.post(t, erin, dm.ID, "dm text", 0)
	if _, err := r.s.Edit(r.ctx, erin, "general", 1, "hello edited"); err != nil {
		t.Fatal(err)
	}
	c, _ := r.s.Channel(r.ctx, erin, "general")
	if len(c.DirtyDays) != 1 {
		t.Fatalf("dirty: %v", c.DirtyDays)
	}
	if err := r.s.FlushAll(r.ctx); err != nil {
		t.Fatal(err)
	}
	files, _ = com.ArchiveFiles(r.ctx)
	if len(files) != 2 || !bytes.Contains(files["chat/general/2026/2026-12-15.md"], []byte("> hello edited")) {
		t.Fatalf("after FlushAll: %d", len(files))
	}
	if c, _ = r.s.Channel(r.ctx, erin, "general"); len(c.DirtyDays) != 0 || c.ArchivedThroughSeq != 50 {
		t.Fatalf("channel after flush: %+v", c)
	}
	// Index rebuilt from git when the blob is gone.
	blob.b = nil
	r.s.Index = nil
	if err := r.s.LoadIndex(r.ctx); err != nil {
		t.Fatal(err)
	}
	if h, _ := r.s.Search(r.ctx, erin, "edited", 10); len(h) != 1 {
		t.Fatalf("rebuilt search: %+v", h)
	}
	if h, _ := r.s.Search(r.ctx, Member("sam"), "dm", 10); len(h) != 1 {
		t.Fatalf("sam's DM: %+v", h)
	}
	if h, _ := r.s.Search(r.ctx, Agent("cad-coord", ""), "dm text", 10); len(h) != 0 {
		t.Fatal("agent found someone else's DM")
	}
	// Restore into an empty database from the archive alone.
	r2 := newRig(t)
	if err := r2.s.Restore(r2.ctx, files); err != nil {
		t.Fatal(err)
	}
	p, err := r2.s.Read(r2.ctx, erin, ReadIn{Channel: "general"})
	if err != nil || p.HeadSeq != 50 || p.Messages[len(p.Messages)-1].Text != "fiftieth" {
		t.Fatalf("restored: %v %+v", err, p)
	}
	if _, err := r2.s.Read(r2.ctx, Member("sam"), ReadIn{Channel: dm.ID}); err != nil {
		t.Fatal(err)
	}
	// Posting continues after the restored seq.
	if res := r2.post(t, erin, "general", "after restore", 0); res.Message.Seq != 51 {
		t.Fatal(res.Message.Seq)
	}
}

func TestHTTPAPI(t *testing.T) {
	r := newRig(t)
	r.s.Index = NewIndex()
	who := "erin"
	mux := http.NewServeMux()
	(&HTTP{Chat: r.s, Auth: func(*http.Request) (string, error) {
		if who == "" {
			return "", errors.New("no")
		}
		return who, nil
	}}).Register(mux)
	srv := httptest.NewServer(mux)
	defer srv.Close()
	call := func(method, path string, body any) (int, map[string]any) {
		var rd *bytes.Reader
		if body != nil {
			b, _ := json.Marshal(body)
			rd = bytes.NewReader(b)
		} else {
			rd = bytes.NewReader(nil)
		}
		req, _ := http.NewRequestWithContext(context.Background(), method, srv.URL+path, rd)
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var m map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&m)
		return resp.StatusCode, m
	}
	if code, m := call("POST", "/api/chat/channels/examplecad/messages", map[string]any{"text": "@cad-coord look at the fillet", "notify": true}); code != 201 || len(m["wakes"].([]any)) != 1 {
		t.Fatalf("post: %d %v", code, m)
	}
	if code, _ := call("POST", "/api/chat/channels/examplecad/messages", map[string]any{"text": "no notify field"}); code != 400 {
		t.Fatalf("post without notify: %d, want 400", code)
	}
	if code, m := call("GET", "/api/chat/channels/examplecad/messages?limit=10", nil); code != 200 || len(m["messages"].([]any)) != 1 {
		t.Fatalf("read: %d %v", code, m)
	}
	if code, _ := call("POST", "/api/chat/channels/examplecad/messages/1/reactions", map[string]any{"emoji": "🎉"}); code != 200 {
		t.Fatal(code)
	}
	if code, m := call("GET", "/api/chat/search?q=fillet+in:%23examplecad", nil); code != 200 || len(m["hits"].([]any)) != 1 {
		t.Fatalf("search: %d %v", code, m)
	}
	if code, m := call("POST", "/api/chat/dms", map[string]any{"users": []string{"cad-coord"}}); code != 200 || m["id"] != "dm~cad-coord~erin" {
		t.Fatalf("dm: %d %v", code, m)
	}
	if code, m := call("POST", "/api/announcements", map[string]any{"text": "x", "groups": []string{"all-agents"}, "dry_run": true}); code != 200 || m["coordinators"].(float64) != 3 {
		t.Fatalf("preview: %d %v", code, m)
	}
	code, m := call("POST", "/api/announcements", map[string]any{"kind": "alert", "text": "freeze", "recipients": []string{"sam", "cad-coord"}})
	if code != 201 {
		t.Fatalf("announce: %d %v", code, m)
	}
	id := m["announcement"].(map[string]any)["id"].(string)
	if code, m = call("GET", "/api/announcements/"+id, nil); code != 200 || len(m["receipts"].([]any)) != 2 {
		t.Fatalf("log: %d %v", code, m)
	}
	who = "sam"
	if code, m = call("POST", "/api/announcements/"+id+"/ack", map[string]any{}); code != 200 || m["state"] != "acked" {
		t.Fatalf("ack: %d %v", code, m)
	}
	// Errors map to HTTP codes; forms are refused; signed-out is 401.
	if code, _ = call("PATCH", "/api/chat/channels/examplecad/messages/1", map[string]any{"text": "not mine"}); code != 403 {
		t.Fatal(code)
	}
	req, _ := http.NewRequest("POST", srv.URL+"/api/chat/channels/general/messages", strings.NewReader("text=hi"))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	if resp, _ := http.DefaultClient.Do(req); resp.StatusCode != 415 {
		t.Fatal(resp.StatusCode)
	}
	who = ""
	if code, _ = call("GET", "/api/chat/channels", nil); code != 401 {
		t.Fatal(code)
	}
}
