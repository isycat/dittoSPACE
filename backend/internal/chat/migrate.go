package chat

import (
	"context"
	"sort"

	"cloud.google.com/go/firestore"
	"google.golang.org/api/iterator"
)

// MigrateToChunks moves messages from the first layout (one doc per
// message under channels/{c}/msgs) into chunks. It runs at start-up and
// only touches channels that have messages but no chunks yet, so it is
// safe to run again. The old docs are left in place (nothing is deleted);
// they can be removed once the web reads chunks.
func (s *Service) MigrateToChunks(ctx context.Context) (moved int, err error) {
	chans, err := s.listChannels(ctx, s.FS.Collection("channels").Query)
	if err != nil {
		return 0, err
	}
	for _, c := range chans {
		if c.Seq == 0 || len(c.Chunks) > 0 {
			continue
		}
		var msgs []Message
		it := s.chanRef(c.ID).Collection("msgs").Documents(ctx)
		for {
			snap, e := it.Next()
			if e == iterator.Done {
				break
			}
			if e != nil {
				it.Stop()
				return moved, e
			}
			var m Message
			if snap.DataTo(&m) == nil && m.Seq > 0 {
				msgs = append(msgs, m)
			}
		}
		it.Stop()
		sort.Slice(msgs, func(i, j int) bool { return msgs[i].Seq < msgs[j].Seq })
		// Thread pointers the old layout did not keep.
		bySeq := map[int64]int{}
		for i := range msgs {
			bySeq[msgs[i].Seq] = i
		}
		for _, m := range msgs {
			if p, ok := bySeq[m.ThreadOf]; ok && m.ThreadOf > 0 && m.Seq > msgs[p].LastReplySeq {
				msgs[p].LastReplySeq = m.Seq
			}
		}
		ks, refs := packChunks(msgs)
		id := c.ID
		err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
			cur, err := s.getChannel(ctx, tx, id)
			if err != nil {
				return err
			}
			if len(cur.Chunks) > 0 {
				return nil // someone else migrated it
			}
			now := s.now()
			for _, k := range ks {
				k.UpdatedAt = now
				if err := tx.Set(s.chunkRef(id, k.N), k); err != nil {
					return err
				}
			}
			seq := cur.Seq
			if len(msgs) > 0 && msgs[len(msgs)-1].Seq > seq {
				seq = msgs[len(msgs)-1].Seq
			}
			return tx.Update(s.chanRef(id), []firestore.Update{{Path: "chunks", Value: refs}, {Path: "seq", Value: seq}})
		})
		if err != nil {
			return moved, err
		}
		moved += len(msgs)
		s.forget(id)
		s.log().Info("chat: moved messages into chunks", "channel", id, "messages", len(msgs), "chunks", len(ks))
	}
	return moved, nil
}
