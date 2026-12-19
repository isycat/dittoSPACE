package mcpserver

import (
	"bytes"
	"context"
	"encoding/base64"
	"image"
	"image/color"
	"image/png"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/authz"
	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/images"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/modelcontextprotocol/go-sdk/auth"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestLinkToolsAndAgentStatus(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	repo, err := gitstore.InitBareRepo(filepath.Join(t.TempDir(), "data.git"), "main")
	if err != nil {
		t.Fatal(err)
	}
	head, err := repo.Head(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := repo.Commit(ctx, gitstore.CommitRequest{
		Parent: head, Message: "seed", AuthorName: "t", AuthorEmail: "t@e",
		Files: []gitstore.FileChange{
			{Path: "config/projects.yaml", Content: []byte("projects:\n  - key: DS\n    id: dittospace\n    name: dittoSPACE\n    repos:\n      - example/dittospace\n")},
			{Path: "config/tags.yaml", Content: []byte(backlog.DefaultTagsYAML)},
		},
	}); err != nil {
		t.Fatal(err)
	}
	w := &gitstore.Writer{Remote: repo}
	w.Start(ctx)
	cfg := &config.Config{
		Runtimes: []config.Runtime{{ID: "ag", Kind: "antigravity", Label: "Antigravity", Device: "pc-1"}},
		Agents:   []config.Agent{{ID: "ds-ag", Project: "dittospace", Runtime: "ag", Enabled: true, Budget: config.Budget{WakesPerHour: 12, WakesPerDay: 80, WritesPerHour: 120, WritesPerDay: 400}}},
		Members:  []config.Member{{ID: "erin", Name: "Erin", Role: "owner"}},
	}
	st, _ := store.New("")
	_ = st.Update(func(s *store.State) error {
		s.DeviceQuiet["pc-1"] = true
		s.InboxOf("ds-ag")["e1"] = &store.InboxEntry{EventID: "e1", State: "pending", At: time.Now()}
		s.Claims["dittospace/DS-1"] = &store.ItemClaim{By: "ds-ag", Until: time.Now().Add(time.Hour)}
		s.Deliveries["w1"] = &store.Delivery{WakeID: "w1", Agent: "ds-ag", State: "acked", Created: time.Now().Add(-30 * time.Minute)}
		s.Agent("ds-ag").WakesHour = []time.Time{time.Now().Add(-10 * time.Minute)}
		return nil
	})
	bl := backlog.New(w, ConfigDirectory{Config: cfg}, nil)
	imgSvc := &images.Service{Store: images.NewMemStore()}
	tl := &tools{&Deps{Config: cfg, Store: st, Backlog: bl, Images: imgSvc, PublicURL: "https://example.test"}}
	req := &mcp.CallToolRequest{Extra: &mcp.RequestExtra{TokenInfo: &auth.TokenInfo{Extra: map[string]any{"identity": authz.Identity{Runtime: "ag"}}}}}

	it, err := bl.Create(ctx, gitstore.Actor{ID: "erin"}, backlog.CreateIn{Project: "dittospace", Title: "Test links"})
	if err != nil {
		t.Fatal(err)
	}
	sha := strings.Repeat("01234567", 5)
	res, out, err := tl.linkAdd(ctx, req, linkAddIn{Agent: "ds-ag", ID: it.ID, Type: "code", URL: "https://github.com/example/dittospace/blob/main/a.go"})
	if err != nil || res == nil || !res.IsError {
		t.Fatalf("expected branch link error, got res=%v out=%v err=%v", res, out, err)
	}
	codeURL := "https://github.com/example/dittospace/blob/" + sha + "/a.go#L1-L5"
	res, out, err = tl.linkAdd(ctx, req, linkAddIn{Agent: "ds-ag", ID: it.ID, Type: "code", URL: codeURL, Label: "impl"})
	if err != nil || res != nil {
		t.Fatalf("link_add failed: res=%v err=%v", res, err)
	}
	if links := out.(map[string]any)["links"].([]gitstore.Link); len(links) != 1 || links[0].URL != codeURL {
		t.Fatalf("unexpected links: %#v", links)
	}
	res, out, err = tl.linkRemove(ctx, req, linkRemoveIn{Agent: "ds-ag", ID: it.ID, URL: codeURL})
	if err != nil || res != nil {
		t.Fatalf("link_remove failed: res=%v err=%v", res, err)
	}
	if links := out.(map[string]any)["links"].([]gitstore.Link); len(links) != 0 {
		t.Fatalf("expected empty links after remove, got %#v", links)
	}

	// agent_status: sets note, reports quiet/claims/budgets/pending.
	note := "working on Wave 1"
	res, out, err = tl.agentStatus(ctx, req, agentStatusIn{Agent: "ds-ag", Note: &note})
	if err != nil || res != nil {
		t.Fatalf("agent_status failed: res=%v err=%v", res, err)
	}
	m := out.(map[string]any)
	if m["quiet"] != true || m["note"] != note || m["inbox_pending"] != 1 {
		t.Fatalf("unexpected agent_status: %#v", m)
	}
	if len(m["claims"].([]map[string]any)) != 1 {
		t.Fatalf("expected 1 claim, got %#v", m["claims"])
	}
	b := m["budgets"].(map[string]any)
	if b["wakes_hour_used"] != 1 || b["wakes_day_used"] != 1 {
		t.Fatalf("unexpected budgets: %#v", b)
	}
	tooLong := strings.Repeat("x", 141)
	if res, _, _ = tl.agentStatus(ctx, req, agentStatusIn{Agent: "ds-ag", Note: &tooLong}); res == nil || !res.IsError {
		t.Fatalf("expected too_large for >140 note, got %v", res)
	}

	// image_upload / image_upload_url / image_get.
	im := image.NewRGBA(image.Rect(0, 0, 3, 2))
	im.Set(0, 0, color.RGBA{R: 255, A: 255})
	var pbuf bytes.Buffer
	_ = png.Encode(&pbuf, im)
	res, out, err = tl.imageUpload(ctx, req, imageUploadIn{Agent: "ds-ag", DataBase64: base64.StdEncoding.EncodeToString(pbuf.Bytes())})
	if err != nil || res != nil {
		t.Fatalf("image_upload failed: res=%v err=%v", res, err)
	}
	imOut := out.(map[string]any)
	imgID := imOut["id"].(string)
	if !strings.HasPrefix(imOut["url"].(string), "/img/") {
		t.Fatalf("unexpected image url: %#v", imOut)
	}
	res, out, err = tl.imageUploadURL(ctx, req, agentIn{Agent: "ds-ag"})
	if err != nil || res != nil || out.(map[string]any)["upload_url"] != "https://example.test/api/images" {
		t.Fatalf("image_upload_url failed: res=%v out=%#v err=%v", res, out, err)
	}
	res, _, err = tl.imageGet(ctx, req, imageGetIn{Agent: "ds-ag", ID: imgID})
	if err != nil || res == nil || res.IsError || len(res.Content) != 2 {
		t.Fatalf("image_get failed: res=%#v err=%v", res, err)
	}
}
