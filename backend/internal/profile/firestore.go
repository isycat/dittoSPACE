package profile

import (
	"context"

	"cloud.google.com/go/firestore"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// FirestoreImages keeps avatars in avatars/{member id} (backend only;
// served through GET /api/avatars/{id}).
type FirestoreImages struct{ FS *firestore.Client }

func (f FirestoreImages) Put(ctx context.Context, id, ctype string, data []byte) error {
	_, err := f.FS.Collection("avatars").Doc(id).Set(ctx, map[string]any{"type": ctype, "data": data})
	return err
}

func (f FirestoreImages) Get(ctx context.Context, id string) (string, []byte, error) {
	snap, err := f.FS.Collection("avatars").Doc(id).Get(ctx)
	if status.Code(err) == codes.NotFound {
		return "", nil, ErrNoImage
	}
	if err != nil {
		return "", nil, err
	}
	var d struct {
		Type string `firestore:"type"`
		Data []byte `firestore:"data"`
	}
	if err := snap.DataTo(&d); err != nil {
		return "", nil, err
	}
	return d.Type, d.Data, nil
}
