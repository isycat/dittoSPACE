//go:build emulator

// Proof 3 on the emulators (run scripts/emulator-test.sh). It plays the
// backend's part (custom token, admin writes) and checks the companion side:
// sign-in with a custom token, a listener under rules, denied reads, and a
// forced reconnect. Sleep/resume and billed reads need the real PC and
// project; see docs/proof-3-firestore-listener.md.
package deliveries

import (
	"context"
	"os"
	"testing"
	"time"

	"cloud.google.com/go/firestore"
	"golang.org/x/oauth2"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/isycat/dittoSPACE/companion/internal/fbauth"
)

const project = "demo-dittospace"

func customToken(uid string, claims map[string]any) string {
	now := time.Now().Unix()
	return fbauth.UnsignedJWT(map[string]any{
		"iss": "test@" + project + ".iam.gserviceaccount.com", "sub": "test@" + project + ".iam.gserviceaccount.com",
		"aud": "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit",
		"iat": now, "exp": now + 3600, "uid": uid, "claims": claims,
	})
}

func TestProof3OnEmulator(t *testing.T) {
	authHost, fsHost := os.Getenv("DITTO_AUTH_EMULATOR"), os.Getenv("DITTO_FS_EMULATOR")
	if authHost == "" || fsHost == "" {
		t.Skip("emulators not running")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	// Backend part: admin client ("Bearer owner" bypasses rules on the emulator).
	admin, err := Connect(ctx, project, "dittospace", fsHost, oauth2.StaticTokenSource(&oauth2.Token{AccessToken: "owner"}))
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()

	// Companion part: custom token -> ID/refresh token -> token source.
	ac := &fbauth.Client{APIKey: "fake-api-key", Emulator: authHost}
	tok, err := ac.SignInWithCustomToken(ctx, customToken("companion-pc-main",
		map[string]any{"companion": true, "device": "pc-main", "runtimes": []string{"codex-local"}}))
	if err != nil {
		t.Fatal(err)
	}
	claims, _ := fbauth.Claims(tok.IDToken)
	if claims["companion"] != true || claims["device"] != "pc-main" {
		t.Fatalf("custom claims missing from ID token: %v", claims)
	}
	ts := fbauth.NewTokenSource(ac, tok.RefreshToken, nil) // exercises the refresh path
	fs, err := Connect(ctx, project, "dittospace", fsHost, ts)
	if err != nil {
		t.Fatal(err)
	}
	defer fs.Close()

	put := func(id, device string) {
		t.Helper()
		_, err := admin.Collection("deliveries").Doc(id).Set(ctx, map[string]any{
			"coordinator": "code-coord", "runtime": "codex-local", "route": RouteCodex, "device": device,
			"state": "pending", "attempts": 1, "created": time.Now(),
		})
		if err != nil {
			t.Fatal(err)
		}
	}
	if _, err := admin.Collection("items").Doc("CAD-1").Set(ctx, map[string]any{"title": "secret"}); err != nil {
		t.Fatal(err)
	}
	put("w_other", "pc-other")

	got := make(chan Delivery, 10)
	states := make(chan bool, 10)
	l := &Listener{Client: fs, Device: "pc-main", Routes: []string{RouteCodex, RouteControl},
		Handler: func(_ context.Context, d Delivery) { got <- d },
		OnState: func(c bool, err error) {
			if err != nil {
				t.Logf("listener state: %v", err)
			}
			states <- c
		}}
	go l.Run(ctx)
	waitState(t, states, true)

	start := time.Now()
	put("w_1", "pc-main")
	d := waitDelivery(t, got)
	if d.WakeID != "w_1" {
		t.Fatalf("got %s, want w_1 (another device's delivery leaked?)", d.WakeID)
	}
	if el := time.Since(start); el > 2*time.Second {
		t.Errorf("delivery took %v, proof wants < 2 s", el)
	}
	t.Logf("delivery seen after %v", time.Since(start))

	// Rules: other reads are denied.
	denied := func(what string, err error) {
		t.Helper()
		if status.Code(err) != codes.PermissionDenied {
			t.Errorf("%s: want PermissionDenied, got %v", what, err)
		}
	}
	_, err = fs.Collection("items").Doc("CAD-1").Get(ctx)
	denied("read items", err)
	_, err = fs.Collection("deliveries").Doc("w_other").Get(ctx)
	denied("read other device's delivery", err)
	_, err = fs.Collection("deliveries").Where("state", "==", "pending").Documents(ctx).GetAll()
	denied("query without device filter", err)
	_, err = fs.Collection("deliveries").Doc("w_x").Set(ctx, map[string]any{"device": "pc-main"})
	denied("write", err)

	// Re-sent attempt of the same wake is delivered again; a repeat is not.
	_, err = admin.Collection("deliveries").Doc("w_1").Update(ctx, []firestore.Update{{Path: "attempts", Value: 2}})
	if err != nil {
		t.Fatal(err)
	}
	if d := waitDelivery(t, got); d.WakeID != "w_1" || d.Attempts != 2 {
		t.Fatalf("resend: got %+v", d)
	}

	// Acked deliveries leave the query.
	_, _ = admin.Collection("deliveries").Doc("w_1").Update(ctx, []firestore.Update{{Path: "state", Value: "acked"}})

	// Forced reconnect (what resume-from-sleep does) still sees new deliveries.
	l.Restart()
	waitState(t, states, true)
	put("w_2", "pc-main")
	if d := waitDelivery(t, got); d.WakeID != "w_2" {
		t.Fatalf("after restart got %s", d.WakeID)
	}
	select {
	case d := <-got:
		t.Fatalf("unexpected extra delivery %+v", d)
	case <-time.After(500 * time.Millisecond):
	}
}

func waitDelivery(t *testing.T, ch chan Delivery) Delivery {
	t.Helper()
	select {
	case d := <-ch:
		return d
	case <-time.After(10 * time.Second):
		t.Fatal("no delivery within 10 s")
	}
	return Delivery{}
}

func waitState(t *testing.T, ch chan bool, want bool) {
	t.Helper()
	deadline := time.After(10 * time.Second)
	for {
		select {
		case s := <-ch:
			if s == want {
				return
			}
		case <-deadline:
			t.Fatalf("listener never reached connected=%v", want)
		}
	}
}
