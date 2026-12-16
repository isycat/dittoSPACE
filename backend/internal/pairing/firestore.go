package pairing

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"cloud.google.com/go/firestore"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// FirestoreStore keeps pairing state in Firestore: pairings/{sha256(code)}
// (backend only), devices/{device} (backend only) and deliveries/{wake_id}
// (companions read their own, see firestore.rules).
type FirestoreStore struct {
	FS *firestore.Client
}

func (f FirestoreStore) PutCode(ctx context.Context, hash string, c Code) error {
	_, err := f.FS.Collection("pairings").Doc(hash).Create(ctx, map[string]any{
		"device": c.Device, "challenge": c.Challenge, "owner": c.Owner, "name": c.Name,
		"expires": c.Expires.UTC(), // TTL field
	})
	return err
}

func (f FirestoreStore) TakeCode(ctx context.Context, hash string) (Code, error) {
	var c Code
	ref := f.FS.Collection("pairings").Doc(hash)
	err := f.FS.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		snap, err := tx.Get(ref)
		if status.Code(err) == codes.NotFound {
			return ErrNoCode
		}
		if err != nil {
			return err
		}
		var d struct {
			Device, Challenge, Owner, Name string
			Expires                        time.Time
		}
		if err := snap.DataTo(&d); err != nil {
			return err
		}
		c = Code{Device: d.Device, Challenge: d.Challenge, Owner: d.Owner, Name: d.Name, Expires: d.Expires}
		return tx.Delete(ref)
	})
	return c, err
}

func (f FirestoreStore) PutDevice(ctx context.Context, device string, fields map[string]any) error {
	_, err := f.FS.Collection("devices").Doc(device).Set(ctx, fields, firestore.MergeAll)
	return err
}

func (f FirestoreStore) DeviceActive(ctx context.Context, device string) (bool, error) {
	snap, err := f.FS.Collection("devices").Doc(device).Get(ctx)
	if status.Code(err) == codes.NotFound {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	revoked, _ := snap.Data()["revoked"].(bool)
	return !revoked, nil
}

func (f FirestoreStore) MirrorDelivery(ctx context.Context, d MirroredDelivery) error {
	doc := map[string]any{
		"coordinator": d.Coordinator, "runtime": d.Runtime, "route": d.Route, "device": d.Device,
		"state": d.State, "cmd": d.Cmd, "attempts": d.Attempts, "quiet": d.Quiet, "session": d.Session,
		"created": d.Created.UTC(), "expires": d.Created.UTC().Add(30 * 24 * time.Hour), // TTL field
	}
	if d.Route == RouteNotify {
		for k, v := range map[string]string{"kind": d.Kind, "title": d.Title, "body": d.Body, "ref": d.Ref, "link": d.Link, "detail": d.Detail} {
			doc[k] = v
		}
	}
	if d.Digest != "" {
		doc["digest"] = d.Digest
	}
	if d.Route == RouteStartThread {
		doc["kind"], doc["title"], doc["runtime_project"] = d.Kind, d.Title, d.RuntimeProject
	}
	_, err := f.FS.Collection("deliveries").Doc(d.WakeID).Set(ctx, doc)
	return err
}

func (f FirestoreStore) GetDelivery(ctx context.Context, wakeID string) (MirroredDelivery, bool, error) {
	snap, err := f.FS.Collection("deliveries").Doc(wakeID).Get(ctx)
	if status.Code(err) == codes.NotFound {
		return MirroredDelivery{}, false, nil
	}
	if err != nil {
		return MirroredDelivery{}, false, err
	}
	str := func(k string) string { v, _ := snap.Data()[k].(string); return v }
	return MirroredDelivery{WakeID: wakeID, Coordinator: str("coordinator"), Route: str("route"), Device: str("device"),
		State: str("state"), Kind: str("kind"), Title: str("title"), Body: str("body"), Ref: str("ref"), Link: str("link"),
		Detail: str("detail")}, true, nil
}

func (f FirestoreStore) SetDeliveryState(ctx context.Context, wakeID, state string) error {
	_, err := f.FS.Collection("deliveries").Doc(wakeID).Update(ctx, []firestore.Update{{Path: "state", Value: state}})
	if status.Code(err) == codes.NotFound {
		return nil
	}
	return err
}

// IAMSigner signs Firebase custom tokens with the service account the
// backend runs as, through the IAM Credentials signJwt call. The account
// needs roles/iam.serviceAccountTokenCreator on itself; no key file exists.
type IAMSigner struct {
	Email string       // service account; empty: ask the metadata server
	HTTP  *http.Client // authorized client (google.DefaultClient)
	Now   func() time.Time

	once sync.Once
	err  error
}

const customTokenAud = "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit"

func (s *IAMSigner) email(ctx context.Context) (string, error) {
	s.once.Do(func() {
		if s.Email != "" {
			return
		}
		req, _ := http.NewRequestWithContext(ctx, http.MethodGet, "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/email", nil)
		req.Header.Set("Metadata-Flavor", "Google")
		resp, err := (&http.Client{Timeout: 5 * time.Second}).Do(req)
		if err != nil {
			s.err = err
			return
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		if resp.StatusCode != 200 {
			s.err = fmt.Errorf("metadata email: HTTP %d", resp.StatusCode)
			return
		}
		s.Email = strings.TrimSpace(string(b))
	})
	return s.Email, s.err
}

func (s *IAMSigner) CustomToken(ctx context.Context, uid string, claims map[string]any) (string, error) {
	email, err := s.email(ctx)
	if err != nil {
		return "", err
	}
	now := time.Now()
	if s.Now != nil {
		now = s.Now()
	}
	payload, _ := json.Marshal(map[string]any{
		"iss": email, "sub": email, "aud": customTokenAud, "uid": uid, "claims": claims,
		"iat": now.Unix(), "exp": now.Add(time.Hour).Unix(),
	})
	body, _ := json.Marshal(map[string]string{"payload": string(payload)})
	u := "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/" + url.PathEscape(email) + ":signJwt"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, u, bytes.NewReader(body))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := s.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("signJwt: HTTP %d: %s", resp.StatusCode, strings.TrimSpace(string(b)))
	}
	var out struct {
		SignedJwt string `json:"signedJwt"`
	}
	if err := json.Unmarshal(b, &out); err != nil || strings.Count(out.SignedJwt, ".") != 2 {
		return "", errors.New("signJwt: bad response")
	}
	return out.SignedJwt, nil
}
