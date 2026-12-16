package chat

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"regexp"
	"sync"
	"time"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// Images in chat (owner 21:03: "Attach image" was a stub). An image is one
// Firestore doc chat_images/{id} (clients have no rules for it; the backend
// serves it to people who can read the channel it was posted in). The id is a
// hash of the bytes, so the browser caches it for good and the same image
// posted twice is stored once. A message shows it by a line
// ![image](/api/chat/images/{id}) in its text.

// MaxImage keeps a doc under Firestore's 1 MiB limit; the web app scales
// bigger pictures down before upload.
const MaxImage = 900 << 10

// ImagesPerHour caps uploads per person (bill guard).
const ImagesPerHour = 60

var imageTypes = map[string]bool{"image/png": true, "image/jpeg": true, "image/webp": true, "image/gif": true}

var imageID = regexp.MustCompile(`^[0-9a-f]{32}$`)

type imageDoc struct {
	Channel string    `firestore:"channel"`
	Type    string    `firestore:"type"`
	Data    []byte    `firestore:"data"`
	By      string    `firestore:"by"`
	At      time.Time `firestore:"at"`
}

type imageLimiter struct {
	mu   sync.Mutex
	hits map[string][]time.Time
}

var uploads imageLimiter

func (l *imageLimiter) allow(id string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.hits == nil {
		l.hits = map[string][]time.Time{}
	}
	keep := l.hits[id][:0]
	for _, t := range l.hits[id] {
		if now.Sub(t) < time.Hour {
			keep = append(keep, t)
		}
	}
	if len(keep) >= ImagesPerHour {
		l.hits[id] = keep
		return false
	}
	l.hits[id] = append(keep, now)
	return true
}

// PutImage stores an image for channel and returns its id. Only PNG, JPEG,
// WebP and GIF (sniffed from the bytes, never trusted from the client).
func (s *Service) PutImage(ctx context.Context, a Actor, channel string, data []byte) (string, error) {
	c, err := s.Channel(ctx, a, channel)
	if err != nil {
		return "", err
	}
	if !s.canPost(a, c) {
		return "", errf(ErrForbidden, "can't post in %s", channel)
	}
	if len(data) == 0 {
		return "", errf(ErrInvalid, "empty image")
	}
	if len(data) > MaxImage {
		return "", errf(ErrTooLarge, "image over %d KB", MaxImage>>10)
	}
	ct := http.DetectContentType(data)
	if !imageTypes[ct] {
		return "", errf(ErrInvalid, "not a PNG, JPEG, WebP or GIF image")
	}
	if !uploads.allow(a.ID, s.now()) {
		return "", errf(ErrRate, "at most %d images an hour", ImagesPerHour)
	}
	sum := sha256.Sum256(append([]byte(c.ID+"\x00"), data...))
	id := hex.EncodeToString(sum[:16])
	_, err = s.FS.Collection("chat_images").Doc(id).Create(ctx, imageDoc{Channel: c.ID, Type: ct, Data: data, By: a.ID, At: s.now()})
	if status.Code(err) == codes.AlreadyExists {
		err = nil
	}
	return id, err
}

// GetImage returns an image if a can read the channel it was posted in.
func (s *Service) GetImage(ctx context.Context, a Actor, id string) (contentType string, data []byte, err error) {
	if !imageID.MatchString(id) {
		return "", nil, errf(ErrNotFound, "no image %s", id)
	}
	snap, err := s.FS.Collection("chat_images").Doc(id).Get(ctx)
	if status.Code(err) == codes.NotFound {
		return "", nil, errf(ErrNotFound, "no image %s", id)
	}
	if err != nil {
		return "", nil, err
	}
	var d imageDoc
	if err := snap.DataTo(&d); err != nil {
		return "", nil, err
	}
	if _, err := s.Channel(ctx, a, d.Channel); err != nil {
		return "", nil, errf(ErrNotFound, "no image %s", id) // never reveal that it exists
	}
	return d.Type, d.Data, nil
}
