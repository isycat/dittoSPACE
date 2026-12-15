package chat

import (
	"context"
	"testing"
	"time"
)

func TestMentionsAndThreads(t *testing.T) {
	s := &Service{Dir: testDir(), Index: NewIndex()}
	at := time.Date(2026, 12, 15, 18, 0, 0, 0, time.UTC)
	put := func(c string, seq int64, author, text string, thread int64, mentions ...string) {
		s.Index.Put(c, &Message{Seq: seq, Author: author, Kind: KindMember, Text: text, ThreadOf: thread, Mentions: mentions, At: at.Add(time.Duration(seq) * time.Minute)})
	}
	put("general", 1, "cad-coord", "hi @ella can you look", 0, "ella")
	put("general", 2, "sam", "ellaborate on emails ella@x.com", 0)
	put("general", 3, "ella", "my question", 0)
	put("general", 4, "sam", "answer", 3)
	put("dittocad", 5, "sam", "root by sam", 0)
	put("dittocad", 6, "ella", "my reply", 5)
	put("dittocad", 7, "cad-coord", "later reply", 5)
	put("dm~sam~zed", 8, "sam", "@ella secret", 0, "ella")                                                          // not her DM
	s.Index.Put("general", &Message{Seq: 9, Author: "sam", Kind: KindMember, Text: "old style @Ella ping", At: at}) // no Mentions stored
	ella := Member("ella")

	hits, err := s.Mentions(context.Background(), ella, 0)
	if err != nil {
		t.Fatal(err)
	}
	var got []int64
	for _, h := range hits {
		got = append(got, h.Seq)
	}
	if len(got) != 2 || got[0] != 1 || got[1] != 9 {
		t.Fatalf("mentions %v", got) // seq 1 is newer than 9 (9 is at +0)
	}

	ts, err := s.Threads(context.Background(), ella, 0)
	if err != nil {
		t.Fatal(err)
	}
	if len(ts) != 2 || ts[0].Channel != "dittocad" || ts[0].Seq != 5 || ts[0].Replies != 2 || ts[0].LastAuthor != "cad-coord" ||
		ts[1].Channel != "general" || ts[1].Seq != 3 || ts[1].Snippet != "my question" {
		t.Fatalf("threads %+v", ts)
	}
}
