// Package webapp serves the web bundle, its runtime config and the sign-in
// check POST /api/session (spec §3.1).
package webapp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

const sessionDays = 14

// errBadToken means Firebase rejected the ID token.
var errBadToken = errors.New("bad id token")

// Session checks a signed-in Firebase user against the member list, sets the
// `member` claim the Firestore rules read, and sets the session cookie.
type Session struct {
	Project, APIKey string
	Members         []config.Member
	Token           func(context.Context) (string, error) // access token with Firebase Auth admin rights
	Log             *slog.Logger
	API             string // Identity Toolkit origin; tests override it
}

type account struct {
	LocalID          string `json:"localId"`
	Email            string `json:"email"`
	EmailVerified    bool   `json:"emailVerified"`
	CustomAttributes string `json:"customAttributes"`
	Providers        []struct {
		ProviderID string `json:"providerId"`
		RawID      string `json:"rawId"`
		Email      string `json:"email"`
	} `json:"providerUserInfo"`
}

func (s *Session) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var in struct {
		IDToken string `json:"idToken"`
	}
	if json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10)).Decode(&in) != nil || in.IDToken == "" {
		reply(w, http.StatusBadRequest, map[string]any{"error": "bad_json"})
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	acc, err := s.lookup(ctx, in.IDToken)
	if errors.Is(err, errBadToken) {
		reply(w, http.StatusUnauthorized, map[string]any{"error": "bad_token"})
		return
	}
	if err != nil {
		s.fail(w, "lookup", err)
		return
	}
	m, ok := s.member(acc)
	if !ok {
		reply(w, http.StatusForbidden, map[string]any{"error": "not_a_member"})
		return
	}
	tok, err := s.Token(ctx)
	if err != nil {
		s.fail(w, "access token", err)
		return
	}
	claims, _ := json.Marshal(map[string]any{"member": true, "role": m.Role, "mid": m.ID})
	if acc.CustomAttributes != string(claims) {
		if err := s.call(ctx, "/v1/projects/"+s.Project+"/accounts:update", tok,
			map[string]any{"localId": acc.LocalID, "customAttributes": string(claims)}, nil); err != nil {
			s.fail(w, "set claim", err)
			return
		}
	}
	var c struct {
		SessionCookie string `json:"sessionCookie"`
	}
	if err := s.call(ctx, "/v1/projects/"+s.Project+":createSessionCookie", tok,
		map[string]any{"idToken": in.IDToken, "validDuration": strconv.Itoa(sessionDays * 24 * 3600)}, &c); err != nil {
		s.fail(w, "session cookie", err)
		return
	}
	// Firebase Hosting forwards only a cookie with this name to Cloud Run.
	http.SetCookie(w, &http.Cookie{Name: "__session", Value: c.SessionCookie, Path: "/",
		HttpOnly: true, Secure: true, SameSite: http.SameSiteLaxMode, MaxAge: sessionDays * 24 * 3600})
	reply(w, http.StatusOK, map[string]any{"member": true, "id": m.ID, "role": m.Role})
}

// lookup has Firebase validate the ID token and return the account behind it.
func (s *Session) lookup(ctx context.Context, idToken string) (account, error) {
	var out struct {
		Users []account `json:"users"`
	}
	err := s.call(ctx, "/v1/accounts:lookup?key="+url.QueryEscape(s.APIKey), "", map[string]any{"idToken": idToken}, &out)
	var ae *apiError
	if errors.As(err, &ae) && ae.status == http.StatusBadRequest {
		return account{}, errBadToken
	}
	if err != nil {
		return account{}, err
	}
	if len(out.Users) != 1 {
		return account{}, errBadToken
	}
	return out.Users[0], nil
}

// member matches by verified email (Google or GitHub sign-in; Firebase sets
// emailVerified) and GitHub by numeric id. Other providers never match.
func (s *Session) member(a account) (config.Member, bool) {
	for _, p := range a.Providers {
		for _, m := range s.Members {
			switch p.ProviderID {
			case "google.com":
				if m.Google != "" && a.EmailVerified && strings.EqualFold(m.Google, p.Email) {
					return m, true
				}
			case "github.com":
				if m.GitHubID != 0 && p.RawID == strconv.FormatInt(m.GitHubID, 10) {
					return m, true
				}
				if m.Google != "" && a.EmailVerified && strings.EqualFold(m.Google, p.Email) {
					return m, true
				}
			}
		}
	}
	return config.Member{}, false
}

type apiError struct {
	status int
	body   string
}

func (e *apiError) Error() string {
	return fmt.Sprintf("identity toolkit HTTP %d: %s", e.status, e.body)
}

func (s *Session) call(ctx context.Context, path, bearer string, in, out any) error {
	b, err := json.Marshal(in)
	if err != nil {
		return err
	}
	api := s.API
	if api == "" {
		api = "https://identitytoolkit.googleapis.com"
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, api+path, bytes.NewReader(b))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	if resp.StatusCode != http.StatusOK {
		return &apiError{resp.StatusCode, string(body[:min(len(body), 400)])}
	}
	if out == nil {
		return nil
	}
	return json.Unmarshal(body, out)
}

func (s *Session) fail(w http.ResponseWriter, step string, err error) {
	s.Log.Error("session", "step", step, "err", err)
	reply(w, http.StatusBadGateway, map[string]any{"error": "unavailable"})
}

func reply(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}
