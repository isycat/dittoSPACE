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
	put("general", 1, "cad-coord", "hi @erin can you look", 0, "erin")
	put("general", 2, "sam", "ellaborate on emails erin@x.com", 0)
	put("general", 3, "erin", "my question", 0)
	put("general", 4, "sam", "answer", 3)
	put("examplecad", 5, "sam", "root by sam", 0)
	put("examplecad", 6, "erin", "my reply", 5)
	put("examplecad", 7, "cad-coord", "later reply", 5)
	put("dm~sam~zed", 8, "sam", "@erin secret", 0, "erin")                                                          // not their DM
	s.Index.Put("general", &Message{Seq: 9, Author: "sam", Kind: KindMember, Text: "old style @Erin ping", At: at}) // no Mentions stored
	erin := Member("erin")

	hits, err := s.Mentions(context.Background(), erin, 0)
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

	ts, err := s.Threads(context.Background(), erin, 0)
	if err != nil {
		t.Fatal(err)
	}
	if len(ts) != 2 || ts[0].Channel != "examplecad" || ts[0].Seq != 5 || ts[0].Replies != 2 || ts[0].LastAuthor != "cad-coord" ||
		ts[1].Channel != "general" || ts[1].Seq != 3 || ts[1].Snippet != "my question" {
		t.Fatalf("threads %+v", ts)
	}
}
