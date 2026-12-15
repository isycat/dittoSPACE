package chat

import (
	"fmt"
	"testing"
	"time"

	"cloud.google.com/go/firestore"
)

func TestChunksRollOverAndCache(t *testing.T) {
	r := newRig(t)
	erin := Member("erin")
	for i := 1; i <= ChunkMax+5; i++ {
		r.post(t, erin, "general", fmt.Sprintf("m%d", i), 0)
	}
	// Reply to a message in the first chunk from the second.
	r.post(t, Member("sam"), "general", "late reply", 3)
	c, _ := r.s.Channel(r.ctx, erin, "general")
	if len(c.Chunks) != 2 || c.Chunks[1].FirstSeq != ChunkMax+1 {
		t.Fatalf("chunks: %+v", c.Chunks)
	}
	// Reads come from the cache: zero Firestore chunk reads.
	before := r.s.Stats.ChunkReads.Load()
	p, err := r.s.Read(r.ctx, Agent("cad-coord", ""), ReadIn{Channel: "general"})
	if err != nil || len(p.Messages) != MaxPage || p.Messages[len(p.Messages)-1].Text != fmt.Sprintf("m%d", ChunkMax+5) {
		t.Fatalf("page: %v %d", err, len(p.Messages))
	}
	th, _ := r.s.Read(r.ctx, erin, ReadIn{Channel: "general", ThreadOf: 3})
	if len(th.Messages) != 2 || th.Messages[0].ReplyCount != 1 || th.Messages[1].Text != "late reply" {
		t.Fatalf("thread across chunks: %+v", th.Messages)
	}
	if n := r.s.Stats.ChunkReads.Load() - before; n != 0 {
		t.Fatalf("cached reads cost %d chunk reads", n)
	}
	// A cold cache reads whole chunks: paging 205 messages back costs 2 reads.
	r.s.ResetCache()
	before = r.s.Stats.ChunkReads.Load()
	var seen int
	var beforeSeq int64
	for {
		p, err := r.s.Read(r.ctx, erin, ReadIn{Channel: "general", BeforeSeq: beforeSeq})
		if err != nil {
			t.Fatal(err)
		}
		seen += len(p.Messages)
		if !p.More {
			break
		}
		beforeSeq = p.Messages[0].Seq
	}
	if seen != ChunkMax+5 { // the thread-only reply is not in the channel view
		t.Fatalf("paged %d", seen)
	}
	if n := r.s.Stats.ChunkReads.Load() - before; n != 2 {
		t.Fatalf("cold paging cost %d chunk reads, want 2", n)
	}
}

func TestMigrateOldLayout(t *testing.T) {
	r := newRig(t)
	at := time.Date(2026, 12, 15, 12, 0, 0, 0, time.UTC)
	ref := r.s.chanRef("general")
	for i := int64(1); i <= 3; i++ {
		m := Message{Seq: i, Author: "erin", Kind: KindMember, Text: fmt.Sprintf("old %d", i), InChannel: i != 3, At: at}
		if i == 3 {
			m.ThreadOf = 1
		}
		if _, err := ref.Collection("msgs").Doc(fmt.Sprintf("%012d", i)).Set(r.ctx, &m); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := ref.Update(r.ctx, []firestore.Update{{Path: "seq", Value: int64(3)}}); err != nil {
		t.Fatal(err)
	}
	r.s.ResetCache()
	if _, err := r.s.Post(r.ctx, Member("erin"), PostIn{Channel: "general", Text: "too early"}); err == nil {
		t.Fatal("posted before migration")
	}
	n, err := r.s.MigrateToChunks(r.ctx)
	if err != nil || n != 3 {
		t.Fatal(n, err)
	}
	if n, _ = r.s.MigrateToChunks(r.ctx); n != 0 {
		t.Fatal("migrated twice")
	}
	r.post(t, Member("erin"), "general", "new one", 0)
	p, _ := r.s.Read(r.ctx, Member("erin"), ReadIn{Channel: "general"})
	if len(p.Messages) != 3 || p.Messages[0].Text != "old 1" || p.Messages[2].Seq != 4 {
		t.Fatalf("%+v", p.Messages)
	}
	th, _ := r.s.Read(r.ctx, Member("erin"), ReadIn{Channel: "general", ThreadOf: 1})
	if len(th.Messages) != 2 {
		t.Fatalf("thread: %+v", th.Messages)
	}
}
