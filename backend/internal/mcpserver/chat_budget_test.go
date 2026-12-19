package mcpserver

import (
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/chat"
)

func TestTrimChatBudget(t *testing.T) {
	big := strings.Repeat("x", 3500)
	msgs := []chat.Message{
		{Seq: 1, Text: big},
		{Seq: 2, Text: big},
		{Seq: 3, Text: big},
		{Seq: 4, Text: big},
	}

	// Newest-first (default / before_seq): drops oldest messages first.
	kept, trimmed := trimChatBudget(msgs, 8000, true, false)
	if !trimmed || len(kept) != 2 || kept[0].Seq != 3 || kept[1].Seq != 4 {
		t.Fatalf("newest trim: trimmed=%v seqs=%v", trimmed, seqsOf(kept))
	}

	// Forward (since_seq): keeps oldest messages first.
	kept, trimmed = trimChatBudget(msgs, 8000, false, false)
	if !trimmed || len(kept) != 2 || kept[0].Seq != 1 || kept[1].Seq != 2 {
		t.Fatalf("forward trim: trimmed=%v seqs=%v", trimmed, seqsOf(kept))
	}

	// Thread read: keeps parent (seq 1) + newest replies that fit.
	kept, trimmed = trimChatBudget(msgs, 8000, true, true)
	if !trimmed || len(kept) != 2 || kept[0].Seq != 1 || kept[1].Seq != 4 {
		t.Fatalf("thread trim: trimmed=%v seqs=%v", trimmed, seqsOf(kept))
	}

	// Single oversized message: always returns at least one message.
	one, trimmed := trimChatBudget([]chat.Message{{Seq: 9, Text: big}}, 500, true, false)
	if trimmed || len(one) != 1 || one[0].Seq != 9 {
		t.Fatalf("single oversized: trimmed=%v seqs=%v", trimmed, seqsOf(one))
	}

	// Small messages under budget: untouched.
	small := []chat.Message{{Seq: 1, Text: "hi"}, {Seq: 2, Text: "yo"}}
	kept, trimmed = trimChatBudget(small, mcpChatMaxBytes, true, false)
	if trimmed || len(kept) != 2 {
		t.Fatalf("small untrimmed: trimmed=%v len=%d", trimmed, len(kept))
	}
}

func seqsOf(ms []chat.Message) []int64 {
	out := make([]int64, len(ms))
	for i, m := range ms {
		out[i] = m.Seq
	}
	return out
}
