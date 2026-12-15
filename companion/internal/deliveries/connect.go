package deliveries

import (
	"context"

	"cloud.google.com/go/firestore"
	"golang.org/x/oauth2"
	"google.golang.org/api/option"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials/insecure"
)

// Connect opens a Firestore client that authenticates as the companion's
// Firebase user (ID token as bearer), never as a service account.
//
// emulator is host:port of the Firestore emulator, or empty for production.
// The SDK's own emulator mode (FIRESTORE_EMULATOR_HOST) sends "Bearer owner",
// which bypasses rules; we dial the emulator ourselves and send the real user
// token instead, so the emulator enforces the rules as production would.
// [V] https://firebase.google.com/docs/emulator-suite/connect_firestore
// (rules are evaluated for requests carrying a user token).
func Connect(ctx context.Context, projectID, database, emulator string, ts oauth2.TokenSource) (*firestore.Client, error) {
	if emulator == "" {
		return firestore.NewClientWithDatabase(ctx, projectID, database, option.WithTokenSource(ts))
	}
	conn, err := grpc.NewClient(emulator,
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithPerRPCCredentials(plainBearer{ts}))
	if err != nil {
		return nil, err
	}
	return firestore.NewClientWithDatabase(ctx, projectID, database, option.WithGRPCConn(conn))
}

// plainBearer sends the token over a plaintext connection. Emulator only.
type plainBearer struct{ ts oauth2.TokenSource }

func (p plainBearer) GetRequestMetadata(ctx context.Context, _ ...string) (map[string]string, error) {
	t, err := p.ts.Token()
	if err != nil {
		return nil, err
	}
	return map[string]string{"authorization": "Bearer " + t.AccessToken}, nil
}

func (plainBearer) RequireTransportSecurity() bool { return false }
