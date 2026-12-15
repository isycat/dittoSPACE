package chat

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"time"

	"cloud.google.com/go/firestore"
	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Git archive (spec §2.11): every message also lives in the data repo as
//
//	chat/<channel>/<yyyy>/<yyyy-mm-dd>.md      open channels
//	chat/dm/<dm id>/<yyyy>/<yyyy-mm-dd>.md     DMs and group DMs
//
// YAML front matter for the channel, then one block per message: a
// "## <seq>" heading, a yaml block (author, time, thread, reactions) and the
// text quoted with "> " on every line, so no message text can look like
// structure. No JSON. The flush is event-driven, never scheduled: after 50
// unarchived messages in a channel, at shutdown and at cold start
// (FlushAll). Edits, deletes and reactions on archived messages mark their
// day dirty; the next flush rewrites that day's file.

// FlushEvery is the number of pending messages that triggers a flush.
const FlushEvery = 50

// ArchiveFile is one file to write.
type ArchiveFile struct {
	Path    string
	Content []byte
}

// Committer writes archive files to the data repo in one commit and lists
// them back for a rebuild. RemoteCommitter is the gitstore implementation.
type Committer interface {
	CommitFiles(ctx context.Context, files []ArchiveFile, message string) error
	ArchiveFiles(ctx context.Context) (map[string][]byte, error)
}

// ArchivePath is the repo path of one channel day.
func ArchivePath(channel, day string) string {
	dir := "chat/" + channel
	if strings.HasPrefix(channel, "dm~") || strings.HasPrefix(channel, "gdm~") {
		dir = "chat/dm/" + channel
	}
	return dir + "/" + day[:4] + "/" + day + ".md"
}

type archiveFront struct {
	Channel string   `yaml:"channel"`
	Kind    string   `yaml:"kind"`
	Name    string   `yaml:"name"`
	Project string   `yaml:"project,omitempty"`
	Members []string `yaml:"members,omitempty,flow"`
	Topic   string   `yaml:"topic,omitempty"`
	Day     string   `yaml:"day"`
}

type archiveMeta struct {
	Author      string              `yaml:"author"`
	Kind        string              `yaml:"kind"`
	At          time.Time           `yaml:"at"`
	ThreadOf    int64               `yaml:"thread_of,omitempty"`
	AlsoChannel bool                `yaml:"also_channel,omitempty"`
	ReplyCount  int                 `yaml:"reply_count,omitempty"`
	LastReplyAt *time.Time          `yaml:"last_reply_at,omitempty"`
	Mentions    []string            `yaml:"mentions,omitempty,flow"`
	Reactions   map[string][]string `yaml:"reactions,omitempty"`
	EditedAt    *time.Time          `yaml:"edited_at,omitempty"`
	Deleted     bool                `yaml:"deleted,omitempty"`
}

// RenderDay renders one channel day (messages in seq order).
func RenderDay(c *Channel, day string, msgs []Message) ([]byte, error) {
	var b bytes.Buffer
	fm, err := yaml.Marshal(archiveFront{Channel: c.ID, Kind: c.Kind, Name: c.Name, Project: c.Project, Members: c.Members, Topic: c.Topic, Day: day})
	if err != nil {
		return nil, err
	}
	b.WriteString("---\n")
	b.Write(fm)
	b.WriteString("---\n")
	for _, m := range msgs {
		meta, err := yaml.Marshal(archiveMeta{Author: m.Author, Kind: m.Kind, At: m.At.UTC(), ThreadOf: m.ThreadOf, AlsoChannel: m.AlsoChannel,
			ReplyCount: m.ReplyCount, LastReplyAt: m.LastReplyAt, Mentions: m.Mentions, Reactions: nonEmpty(m.Reactions), EditedAt: m.EditedAt, Deleted: m.Deleted})
		if err != nil {
			return nil, err
		}
		fmt.Fprintf(&b, "\n## %d\n\n```yaml\n%s```\n", m.Seq, meta)
		if m.Text != "" {
			b.WriteString("\n")
			for _, line := range strings.Split(m.Text, "\n") {
				if line == "" {
					b.WriteString(">\n")
				} else {
					b.WriteString("> " + line + "\n")
				}
			}
		}
	}
	return b.Bytes(), nil
}

func nonEmpty(r map[string][]string) map[string][]string {
	if len(r) == 0 {
		return nil
	}
	return r
}

// ParseDay reads a file written by RenderDay.
func ParseDay(src []byte) (*Channel, []Message, error) {
	s := strings.ReplaceAll(string(src), "\r\n", "\n")
	if !strings.HasPrefix(s, "---\n") {
		return nil, nil, errors.New("archive: no front matter")
	}
	end := strings.Index(s[4:], "\n---\n")
	if end < 0 {
		return nil, nil, errors.New("archive: front matter not closed")
	}
	var fm archiveFront
	if err := yaml.Unmarshal([]byte(s[4:4+end+1]), &fm); err != nil {
		return nil, nil, fmt.Errorf("archive front matter: %w", err)
	}
	c := &Channel{ID: fm.Channel, Kind: fm.Kind, Name: fm.Name, Project: fm.Project, Members: fm.Members, Topic: fm.Topic}
	lines := strings.Split(s[4+end+5:], "\n")
	var msgs []Message
	var cur *Message
	var text []string
	finish := func() {
		if cur != nil {
			cur.Text = strings.Join(text, "\n")
			msgs = append(msgs, *cur)
		}
		cur, text = nil, nil
	}
	for i := 0; i < len(lines); i++ {
		l := lines[i]
		switch {
		case strings.HasPrefix(l, "## "):
			finish()
			seq, err := strconv.ParseInt(strings.TrimSpace(l[3:]), 10, 64)
			if err != nil {
				return nil, nil, fmt.Errorf("archive: bad heading %q", l)
			}
			cur = &Message{Seq: seq}
		case l == "```yaml" && cur != nil:
			j := i + 1
			for j < len(lines) && lines[j] != "```" {
				j++
			}
			var meta archiveMeta
			if err := yaml.Unmarshal([]byte(strings.Join(lines[i+1:j], "\n")), &meta); err != nil {
				return nil, nil, fmt.Errorf("archive message %d: %w", cur.Seq, err)
			}
			cur.Author, cur.Kind, cur.At, cur.ThreadOf, cur.AlsoChannel = meta.Author, meta.Kind, meta.At, meta.ThreadOf, meta.AlsoChannel
			cur.ReplyCount, cur.LastReplyAt, cur.Mentions, cur.EditedAt, cur.Deleted = meta.ReplyCount, meta.LastReplyAt, meta.Mentions, meta.EditedAt, meta.Deleted
			cur.Reactions = meta.Reactions
			if cur.Reactions == nil {
				cur.Reactions = map[string][]string{}
			}
			cur.InChannel = cur.ThreadOf == 0 || cur.AlsoChannel
			i = j
		case cur != nil && (l == ">" || strings.HasPrefix(l, "> ")):
			text = append(text, strings.TrimPrefix(strings.TrimPrefix(l, ">"), " "))
		}
	}
	finish()
	return c, msgs, nil
}

// messagesAfter returns the channel's messages with seq > after, from chunks.
func (s *Service) messagesAfter(ctx context.Context, c *Channel, after int64) ([]Message, error) {
	if len(c.Chunks) == 0 || after >= c.Seq {
		return nil, nil
	}
	from := c.locate(after + 1)
	if from < 0 {
		from = c.Chunks[0].N
	}
	var out []Message
	for n := from; n <= c.newest(); n++ {
		k, err := s.chunk(ctx, c.ID, n)
		if err != nil {
			return nil, err
		}
		for _, m := range k.Msgs {
			if m.Seq > after {
				out = append(out, m)
			}
		}
	}
	return out, nil
}

// messagesOfDay returns one UTC day's messages, reading only the chunks
// whose time range overlaps it.
func (s *Service) messagesOfDay(ctx context.Context, c *Channel, day string) ([]Message, error) {
	start, err := time.Parse("2006-01-02", day)
	if err != nil {
		return nil, err
	}
	end := start.Add(24 * time.Hour)
	var out []Message
	for i, r := range c.Chunks {
		if !r.FirstAt.Before(end) {
			break
		}
		if i+1 < len(c.Chunks) && c.Chunks[i+1].FirstAt.Before(start) {
			continue
		}
		k, err := s.chunk(ctx, c.ID, r.N)
		if err != nil {
			return nil, err
		}
		for _, m := range k.Msgs {
			if Day(m.At) == day {
				out = append(out, m)
			}
		}
	}
	return out, nil
}

// packChunks splits seq-ordered messages into chunks by the append rule.
func packChunks(msgs []Message) ([]*Chunk, []ChunkRef) {
	var ks []*Chunk
	var refs []ChunkRef
	var cur *Chunk
	for _, m := range msgs {
		if cur == nil || len(cur.Msgs) >= ChunkMax || cur.Bytes+msgSize(&m) > ChunkMaxBytes {
			cur = &Chunk{N: len(ks)}
			ks = append(ks, cur)
			refs = append(refs, ChunkRef{N: cur.N, FirstSeq: m.Seq, FirstAt: m.At})
		}
		cur.Msgs = append(cur.Msgs, m)
		cur.Bytes += msgSize(&m)
	}
	for _, k := range ks {
		k.recount()
	}
	return ks, refs
}

// FlushChannel writes the channel's new messages and dirty days to git.
func (s *Service) FlushChannel(ctx context.Context, channel string) error {
	if s.Archive == nil {
		return nil
	}
	s.flushMu.Lock()
	defer s.flushMu.Unlock()
	c, err := s.getChannel(ctx, nil, channel)
	if err != nil {
		return err
	}
	if c.Seq <= c.ArchivedThroughSeq && len(c.DirtyDays) == 0 {
		return nil
	}
	days := map[string]bool{}
	for _, d := range c.DirtyDays {
		days[d] = true
	}
	if c.Seq > c.ArchivedThroughSeq {
		fresh, err := s.messagesAfter(ctx, c, c.ArchivedThroughSeq)
		if err != nil {
			return err
		}
		for _, m := range fresh {
			days[Day(m.At)] = true
		}
	}
	var files []ArchiveFile
	var list []string
	for d := range days {
		list = append(list, d)
	}
	sort.Strings(list)
	for _, d := range list {
		dm, err := s.messagesOfDay(ctx, c, d)
		if err != nil {
			return err
		}
		sort.Slice(dm, func(i, j int) bool { return dm[i].Seq < dm[j].Seq })
		b, err := RenderDay(c, d, dm)
		if err != nil {
			return err
		}
		files = append(files, ArchiveFile{Path: ArchivePath(c.ID, d), Content: b})
	}
	if len(files) > 0 {
		msg := fmt.Sprintf("chat: archive %s through %d", chanLabel(c), c.Seq)
		if err := s.Archive.CommitFiles(ctx, files, msg); err != nil {
			return err
		}
	}
	ups := []firestore.Update{{Path: "archived_through_seq", Value: c.Seq}}
	if len(c.DirtyDays) > 0 {
		var rm []any
		for _, d := range c.DirtyDays {
			rm = append(rm, d)
		}
		ups = append(ups, firestore.Update{Path: "dirty_days", Value: firestore.ArrayRemove(rm...)})
	}
	if _, err := s.chanRef(c.ID).Update(ctx, ups); err != nil {
		return err
	}
	c.ArchivedThroughSeq, c.DirtyDays = c.Seq, nil
	s.remember(c)
	if err := s.SaveIndex(); err != nil {
		s.log().Warn("chat search index save", "err", err)
	}
	return nil
}

// FlushAll flushes every channel with pending messages or dirty days. Call
// at cold start and on SIGTERM.
func (s *Service) FlushAll(ctx context.Context) error {
	if s.Archive == nil {
		return s.SaveIndex()
	}
	chans, err := s.listChannels(ctx, s.FS.Collection("channels").Query)
	if err != nil {
		return err
	}
	var errs []error
	for _, c := range chans {
		if c.Seq > c.ArchivedThroughSeq || len(c.DirtyDays) > 0 {
			if err := s.FlushChannel(ctx, c.ID); err != nil {
				errs = append(errs, fmt.Errorf("%s: %w", c.ID, err))
			}
		}
	}
	if err := s.SaveIndex(); err != nil {
		errs = append(errs, err)
	}
	return errors.Join(errs...)
}

// Restore writes archived chat back into Firestore (rebuild after a wipe,
// spec §2.1). Messages newer than the archive are kept as they are.
func (s *Service) Restore(ctx context.Context, files map[string][]byte) error {
	type acc struct {
		ch   *Channel
		msgs []Message
		max  int64
		last time.Time
	}
	byChan := map[string]*acc{}
	paths := make([]string, 0, len(files))
	for p := range files {
		paths = append(paths, p)
	}
	sort.Strings(paths)
	for _, p := range paths {
		c, msgs, err := ParseDay(files[p])
		if err != nil {
			return fmt.Errorf("%s: %w", p, err)
		}
		a := byChan[c.ID]
		if a == nil {
			a = &acc{ch: c}
			byChan[c.ID] = a
		}
		a.ch.Topic, a.ch.Members = c.Topic, c.Members
		for _, m := range msgs {
			a.msgs = append(a.msgs, m)
			if m.Seq > a.max {
				a.max, a.last = m.Seq, m.At
			}
		}
	}
	for id, a := range byChan {
		sort.Slice(a.msgs, func(i, j int) bool { return a.msgs[i].Seq < a.msgs[j].Seq })
		ks, refs := packChunks(a.msgs)
		err := s.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
			cur, err := s.getChannel(ctx, tx, id)
			if err != nil && !errors.Is(err, ErrNotFound) {
				return err
			}
			if cur == nil {
				cur = &Channel{Kind: a.ch.Kind, Name: a.ch.Name, Project: a.ch.Project, Members: a.ch.Members, Topic: a.ch.Topic,
					CreatedBy: KindSystem, CreatedAt: s.now()}
			}
			if len(cur.Chunks) > 0 {
				return errf(ErrInvalid, "channel %s already has messages; restore into an empty database", id)
			}
			cur.Chunks = refs
			for _, k := range ks {
				k.UpdatedAt = s.now()
				if err := tx.Set(s.chunkRef(id, k.N), k); err != nil {
					return err
				}
			}
			if a.max > cur.Seq {
				cur.Seq, cur.LastAt = a.max, a.last
			}
			if a.max > cur.ArchivedThroughSeq {
				cur.ArchivedThroughSeq = a.max
			}
			return tx.Set(s.chanRef(id), cur)
		})
		if err != nil {
			return err
		}
	}
	s.ResetCache()
	return nil
}

// LoadIndex loads the search index from its blob, or rebuilds it from the
// git archive plus the messages not archived yet. Call at cold start.
func (s *Service) LoadIndex(ctx context.Context) error {
	if s.IndexBlob != nil {
		if b, err := s.IndexBlob.Load(); err == nil && len(b) > 0 {
			if x, err := UnmarshalIndex(b); err == nil {
				s.Index = x
				return nil
			} else {
				s.log().Warn("chat search index corrupt; rebuilding", "err", err)
			}
		}
	}
	x := NewIndex()
	if s.Archive != nil {
		files, err := s.Archive.ArchiveFiles(ctx)
		if err != nil {
			return err
		}
		for _, b := range files {
			c, msgs, err := ParseDay(b)
			if err != nil {
				continue
			}
			for i := range msgs {
				x.Put(c.ID, &msgs[i])
			}
		}
	}
	chans, err := s.listChannels(ctx, s.FS.Collection("channels").Query)
	if err != nil {
		return err
	}
	for _, c := range chans {
		from := c.ArchivedThroughSeq
		if s.Archive == nil {
			from = 0
		}
		if c.Seq <= from {
			continue
		}
		msgs, err := s.messagesAfter(ctx, c, from)
		if err != nil {
			return err
		}
		for i := range msgs {
			x.Put(c.ID, &msgs[i])
		}
	}
	s.Index = x
	return s.SaveIndex()
}

// RemoteCommitter commits archive files straight to the data repo
// (gitstore.Remote), retrying when the branch moved under it.
type RemoteCommitter struct {
	Remote      gitstore.Remote
	AuthorName  string
	AuthorEmail string
}

func (r RemoteCommitter) CommitFiles(ctx context.Context, files []ArchiveFile, message string) error {
	var err error
	for attempt := 0; attempt < 4; attempt++ {
		var head string
		if head, err = r.Remote.Head(ctx); err != nil {
			return err
		}
		changes := make([]gitstore.FileChange, 0, len(files))
		for _, f := range files {
			_, sha, rerr := r.Remote.ReadFile(ctx, head, f.Path)
			if rerr != nil && !errors.Is(rerr, gitstore.ErrNotFound) {
				return rerr
			}
			changes = append(changes, gitstore.FileChange{Path: f.Path, Content: f.Content, BaseBlob: sha})
		}
		_, err = r.Remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Files: changes, Message: message,
			AuthorName: r.AuthorName, AuthorEmail: r.AuthorEmail})
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return err
}

func (r RemoteCommitter) ArchiveFiles(ctx context.Context) (map[string][]byte, error) {
	head, err := r.Remote.Head(ctx)
	if err != nil {
		return nil, err
	}
	list, err := r.Remote.ListFiles(ctx, head, "chat/")
	if err != nil {
		return nil, err
	}
	out := map[string][]byte{}
	for p, sha := range list {
		if !strings.HasSuffix(p, ".md") {
			continue
		}
		b, err := r.Remote.ReadBlob(ctx, sha)
		if err != nil {
			return nil, err
		}
		out[p] = b
	}
	return out, nil
}
