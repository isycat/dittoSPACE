package chat

import (
	"container/list"
	"context"
	"errors"
	"fmt"
	"sort"
	"sync"
	"time"

	"cloud.google.com/go/firestore"
)

// Chunks (owner 2026-12-15, "cheapest option"): messages are packed about
// 200 to a Firestore doc, so one read loads a whole page.
//
//	channels/{c}                  channel doc; chunks[] lists {n, first_seq, first_at}
//	channels/{c}/chunks/{n:06d}   {n, first_seq, last_seq, msgs: [...], bytes, updated_at}
//
// The web listens to the newest chunk only (1 read per change) and reads
// older chunks on scroll (1 read per ~200 messages). The backend is the
// only writer; it keeps recently used chunks and channel docs in memory
// (write-through), so coordinators reading chat through MCP usually cost
// no Firestore reads at all. Writes always read inside a transaction, never
// from the cache.

const (
	ChunkMax      = 200     // messages per chunk
	ChunkMaxBytes = 900_000 // stay well under Firestore's 1 MiB per doc
	cacheChunks   = 150     // chunks kept in memory (~30 MiB worst case; fits 256Mi Cloud Run)
	cacheTTL      = 6 * time.Hour
)

// ChunkRef locates a chunk from the channel doc.
type ChunkRef struct {
	N        int       `firestore:"n" json:"n"`
	FirstSeq int64     `firestore:"first_seq" json:"first_seq"`
	FirstAt  time.Time `firestore:"first_at" json:"first_at"`
}

// Chunk is channels/{c}/chunks/{n}.
type Chunk struct {
	N         int       `firestore:"n" json:"n"`
	FirstSeq  int64     `firestore:"first_seq" json:"first_seq"`
	LastSeq   int64     `firestore:"last_seq" json:"last_seq"`
	Msgs      []Message `firestore:"msgs" json:"msgs"`
	Bytes     int       `firestore:"bytes" json:"bytes"`
	UpdatedAt time.Time `firestore:"updated_at" json:"updated_at"`
}

// msgSize estimates a message's stored size (text, ids, field names).
func msgSize(m *Message) int {
	n := 220 + len(m.Text) + len(m.Author)
	for _, u := range m.Mentions {
		n += len(u) + 4
	}
	for e, us := range m.Reactions {
		n += len(e) + 8
		for _, u := range us {
			n += len(u) + 4
		}
	}
	return n
}

func (c *Chunk) recount() {
	c.Bytes = 0
	for i := range c.Msgs {
		c.Bytes += msgSize(&c.Msgs[i])
	}
	if len(c.Msgs) > 0 {
		c.FirstSeq, c.LastSeq = c.Msgs[0].Seq, c.Msgs[len(c.Msgs)-1].Seq
	}
}

// find returns the index of seq in the chunk, or -1.
func (c *Chunk) find(seq int64) int {
	i := sort.Search(len(c.Msgs), func(i int) bool { return c.Msgs[i].Seq >= seq })
	if i < len(c.Msgs) && c.Msgs[i].Seq == seq {
		return i
	}
	return -1
}

func (s *Service) chunkRef(c string, n int) *firestore.DocumentRef {
	return s.chanRef(c).Collection("chunks").Doc(fmt.Sprintf("%06d", n))
}

// locate returns the chunk number holding seq (-1: none).
func (c *Channel) locate(seq int64) int {
	i := sort.Search(len(c.Chunks), func(i int) bool { return c.Chunks[i].FirstSeq > seq }) - 1
	if i < 0 {
		return -1
	}
	return c.Chunks[i].N
}

func (c *Channel) newest() int {
	if len(c.Chunks) == 0 {
		return -1
	}
	return c.Chunks[len(c.Chunks)-1].N
}

// --- cache (single instance; the backend is the only writer) ---

type cacheEntry struct {
	key string
	at  time.Time
	ch  *Channel
	ck  *Chunk
}

type cache struct {
	mu          sync.Mutex
	ll          *list.List
	items       map[string]*list.Element
	openChans   []*Channel
	openChansAt time.Time
}

func (k *cache) get(key string) *cacheEntry {
	k.mu.Lock()
	defer k.mu.Unlock()
	if k.items == nil {
		return nil
	}
	el := k.items[key]
	if el == nil {
		return nil
	}
	e := el.Value.(*cacheEntry)
	if time.Since(e.at) > cacheTTL {
		k.ll.Remove(el)
		delete(k.items, key)
		return nil
	}
	k.ll.MoveToFront(el)
	return e
}

func (k *cache) put(e *cacheEntry) {
	k.mu.Lock()
	defer k.mu.Unlock()
	if k.items == nil {
		k.items, k.ll = map[string]*list.Element{}, list.New()
	}
	e.at = time.Now()
	if el := k.items[e.key]; el != nil {
		el.Value = e
		k.ll.MoveToFront(el)
		return
	}
	k.items[e.key] = k.ll.PushFront(e)
	for k.ll.Len() > cacheChunks {
		old := k.ll.Back()
		k.ll.Remove(old)
		delete(k.items, old.Value.(*cacheEntry).key)
	}
}

// Reset drops the cache (tests; after a restore).
func (s *Service) ResetCache() {
	s.cache.mu.Lock()
	s.cache.items, s.cache.ll = nil, nil
	s.cache.openChans, s.cache.openChansAt = nil, time.Time{}
	s.cache.mu.Unlock()
}

func cloneChunk(c *Chunk) *Chunk {
	d := *c
	d.Msgs = append([]Message(nil), c.Msgs...)
	return &d
}

func cloneChannel(c *Channel) *Channel {
	d := *c
	d.Chunks = append([]ChunkRef(nil), c.Chunks...)
	return &d
}

func (s *Service) remember(c *Channel, chunks ...*Chunk) {
	if c != nil {
		cp := cloneChannel(c)
		s.cache.put(&cacheEntry{key: "c/" + c.ID, ch: cp})
		if c.Kind == ChanChannel {
			s.cache.mu.Lock()
			if s.cache.openChans != nil {
				found := false
				for i, oc := range s.cache.openChans {
					if oc.ID == c.ID {
						s.cache.openChans[i] = cloneChannel(cp)
						found = true
						break
					}
				}
				if !found {
					s.cache.openChans = nil
					s.cache.openChansAt = time.Time{}
				}
			}
			s.cache.mu.Unlock()
		}
	}
	for _, k := range chunks {
		if k != nil && c != nil {
			s.cache.put(&cacheEntry{key: fmt.Sprintf("k/%s/%d", c.ID, k.N), ck: cloneChunk(k)})
		}
	}
}

// openChannelsCached returns all kind=="channel" docs through the in-memory
// cache (single-instance write-through), avoiding repeated Firestore collection
// queries on every chat_channels / sidebar refresh.
func (s *Service) openChannelsCached(ctx context.Context) ([]*Channel, error) {
	s.cache.mu.Lock()
	if s.cache.openChans != nil && time.Since(s.cache.openChansAt) <= cacheTTL {
		out := make([]*Channel, len(s.cache.openChans))
		for i, c := range s.cache.openChans {
			out[i] = cloneChannel(c)
		}
		s.cache.mu.Unlock()
		s.Stats.CacheHits.Add(1)
		return out, nil
	}
	s.cache.mu.Unlock()
	open, err := s.listChannels(ctx, s.FS.Collection("channels").Where("kind", "==", ChanChannel))
	if err != nil {
		return nil, err
	}
	cp := make([]*Channel, len(open))
	for i, c := range open {
		cp[i] = cloneChannel(c)
	}
	s.cache.mu.Lock()
	s.cache.openChans = cp
	s.cache.openChansAt = time.Now()
	s.cache.mu.Unlock()
	return open, nil
}

// channelCached reads a channel doc through the cache (reads only).
func (s *Service) channelCached(ctx context.Context, id string) (*Channel, error) {
	if e := s.cache.get("c/" + id); e != nil {
		s.Stats.CacheHits.Add(1)
		return cloneChannel(e.ch), nil
	}
	c, err := s.getChannel(ctx, nil, id)
	if err != nil {
		return nil, err
	}
	s.remember(c)
	return c, nil
}

// chunk reads one chunk through the cache.
func (s *Service) chunk(ctx context.Context, channel string, n int) (*Chunk, error) {
	key := fmt.Sprintf("k/%s/%d", channel, n)
	if e := s.cache.get(key); e != nil {
		s.Stats.CacheHits.Add(1)
		return cloneChunk(e.ck), nil
	}
	s.Stats.ChunkReads.Add(1)
	snap, err := s.chunkRef(channel, n).Get(ctx)
	if notFound(err) {
		return &Chunk{N: n}, nil
	}
	if err != nil {
		return nil, err
	}
	var k Chunk
	if err := snap.DataTo(&k); err != nil {
		return nil, err
	}
	s.cache.put(&cacheEntry{key: key, ck: cloneChunk(&k)})
	return &k, nil
}

func (s *Service) txChunk(tx *firestore.Transaction, channel string, n int) (*Chunk, error) {
	snap, err := tx.Get(s.chunkRef(channel, n))
	if notFound(err) {
		return &Chunk{N: n}, nil
	}
	if err != nil {
		return nil, err
	}
	var k Chunk
	if err := snap.DataTo(&k); err != nil {
		return nil, err
	}
	return &k, nil
}

// appendPlan holds the chunks one append touches (read in the transaction).
type appendPlan struct {
	c      *Channel
	newest *Chunk // nil: channel has no chunks yet
	parent *Chunk // chunk of the thread parent when it is not the newest
}

// readForAppend does the transaction reads for an append (and a thread
// parent, if any). Call before any transaction write.
func (s *Service) readForAppend(tx *firestore.Transaction, c *Channel, threadOf int64) (*appendPlan, *Message, error) {
	if c.Seq > 0 && len(c.Chunks) == 0 {
		return nil, nil, errf(ErrInvalid, "channel %s still has messages in the old layout; restart the backend to move them", c.ID)
	}
	p := &appendPlan{c: c}
	if n := c.newest(); n >= 0 {
		k, err := s.txChunk(tx, c.ID, n)
		if err != nil {
			return nil, nil, err
		}
		p.newest = k
	}
	if threadOf <= 0 {
		return p, nil, nil
	}
	pn := c.locate(threadOf)
	if pn < 0 {
		return nil, nil, errf(ErrNotFound, "no message %d in %s", threadOf, c.ID)
	}
	k := p.newest
	if k == nil || k.N != pn {
		var err error
		if k, err = s.txChunk(tx, c.ID, pn); err != nil {
			return nil, nil, err
		}
		p.parent = k
	}
	i := k.find(threadOf)
	if i < 0 {
		return nil, nil, errf(ErrNotFound, "no message %d in %s", threadOf, c.ID)
	}
	return p, &k.Msgs[i], nil
}

// write appends m (and bumps its thread parent), then writes the chunks and
// the channel doc. Returns the chunks written, for the cache.
func (s *Service) writeAppend(tx *firestore.Transaction, p *appendPlan, m Message, now time.Time) ([]*Chunk, error) {
	c := p.c
	// Thread parent bookkeeping (in whichever chunk holds it).
	if m.ThreadOf > 0 {
		for _, k := range []*Chunk{p.newest, p.parent} {
			if k == nil {
				continue
			}
			if i := k.find(m.ThreadOf); i >= 0 {
				pm := &k.Msgs[i]
				pm.ReplyCount++
				t := now
				pm.LastReplyAt, pm.LastReplySeq = &t, m.Seq
			}
		}
	}
	var written []*Chunk
	target := p.newest
	if target == nil || len(target.Msgs) >= ChunkMax || target.Bytes+msgSize(&m) > ChunkMaxBytes {
		if target != nil {
			written = append(written, target) // may carry a parent update
		}
		target = &Chunk{N: c.newest() + 1}
		c.Chunks = append(c.Chunks, ChunkRef{N: target.N, FirstSeq: m.Seq, FirstAt: m.At})
	}
	target.Msgs = append(target.Msgs, m)
	written = append(written, target)
	if p.parent != nil {
		written = append(written, p.parent)
	}
	for _, k := range written {
		k.recount()
		k.UpdatedAt = now
		if err := tx.Set(s.chunkRef(c.ID, k.N), k); err != nil {
			return nil, err
		}
	}
	c.Seq, c.LastAt = m.Seq, now
	return written, tx.Update(s.chanRef(c.ID), []firestore.Update{
		{Path: "seq", Value: c.Seq}, {Path: "last_at", Value: now}, {Path: "chunks", Value: c.Chunks}})
}

// errUnchanged from a changeMessage callback: nothing to write.
var errUnchanged = errors.New("unchanged")

// changeMessage reads the chunk holding seq in a transaction, lets f change
// the message, and writes the chunk back.
func (s *Service) changeMessage(ctx context.Context, channel string, seq int64,
	f func(tx *firestore.Transaction, c *Channel, m *Message) error) (*Channel, *Chunk, error) {
	var outC *Channel
	var outK *Chunk
	err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		c, err := s.getChannel(ctx, tx, channel)
		if err != nil {
			return err
		}
		n := c.locate(seq)
		if n < 0 || seq > c.Seq {
			return errf(ErrNotFound, "no message %d", seq)
		}
		k, err := s.txChunk(tx, channel, n)
		if err != nil {
			return err
		}
		i := k.find(seq)
		if i < 0 {
			return errf(ErrNotFound, "no message %d", seq)
		}
		if err := f(tx, c, &k.Msgs[i]); err != nil {
			if err == errUnchanged {
				outC = c
			}
			return err
		}
		k.recount()
		k.UpdatedAt = s.now()
		outC, outK = c, k
		return tx.Set(s.chunkRef(channel, n), k)
	})
	if err == errUnchanged {
		return outC, nil, nil
	}
	if err != nil {
		return nil, nil, err
	}
	s.remember(outC, outK)
	return outC, outK, nil
}

// forget drops a channel doc (and the open-channel list) from the cache after
// a write that did not return the new doc (topic, pins, agents, create).
func (s *Service) forget(channel string) {
	s.cache.mu.Lock()
	defer s.cache.mu.Unlock()
	if el := s.cache.items["c/"+channel]; el != nil {
		s.cache.ll.Remove(el)
		delete(s.cache.items, "c/"+channel)
	}
	s.cache.openChans = nil
	s.cache.openChansAt = time.Time{}
}
