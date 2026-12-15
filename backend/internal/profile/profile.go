// Package profile serves each member's own profile (/api/me) and the member
// list the web shows. The display name comes from the member record, set
// through PATCH /api/me, and defaults to the handle. It is never taken from
// the sign-in provider. The id (handle) and role never change here.
//
//	GET   /api/me                    Me
//	PATCH /api/me                    {name?, status?, avatar?: initial|provider|upload}
//	POST  /api/me/avatar             {data_url: "data:image/png;base64,..."} (≤256 KB)
//	GET   /api/members               {members: [Member]}
//	GET   /api/avatars/{id}          the uploaded image
package profile

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strings"
	"time"
	"unicode"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/store"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

// MaxAvatar is the largest uploaded avatar.
const MaxAvatar = 256 << 10

// Images keeps uploaded avatars (Firestore avatars/{id}; nil: uploads off).
type Images interface {
	Put(ctx context.Context, id, contentType string, data []byte) error
	Get(ctx context.Context, id string) (contentType string, data []byte, err error)
}

// ErrNoImage means no avatar was uploaded.
var ErrNoImage = errors.New("no image")

type API struct {
	Config *config.Config
	State  *store.Store
	Images Images
	Now    func() time.Time
}

func (a *API) now() time.Time {
	if a.Now != nil {
		return a.Now()
	}
	return time.Now()
}

func (a *API) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(p string, f http.HandlerFunc) { mux.Handle(p, wrap(f)) }
	h("GET /api/me", a.me)
	h("PATCH /api/me", a.patch)
	h("POST /api/me/avatar", a.upload)
	h("GET /api/members", a.members)
	h("GET /api/avatars/{id}", a.avatar)
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, errCode, msg string) {
	send(w, code, map[string]any{"error": map[string]string{"code": errCode, "message": msg}})
}

// view is the public part of a member, as every member sees it.
func view(m config.Member, p *store.Profile) map[string]any {
	if p == nil {
		p = &store.Profile{}
	}
	name := p.Name
	if name == "" {
		name = m.Name
	}
	if name == "" {
		name = m.ID
	}
	kind, url := p.Avatar, ""
	switch {
	case kind == "upload" && p.AvatarHash != "":
		url = "/api/avatars/" + m.ID + "?v=" + p.AvatarHash[:12]
	// A "provider" choice saved before photo_from existed was meant as the GitHub photo but stored the
	// Google sign-in picture (owner 16:29, 17:08: the orange "I"). Use the GitHub photo when one is linked.
	case kind == "provider" && p.PhotoFrom == "" && githubPhoto(m) != "":
		url = githubPhoto(m)
	case kind == "provider" && p.Photo != "":
		url = p.Photo
	default:
		kind = "initial"
	}
	return map[string]any{"id": m.ID, "handle": m.ID, "kind": "member", "name": name, "role": m.Role,
		"status": p.Status, "avatar": map[string]any{"kind": kind, "url": url}}
}

func (a *API) who(r *http.Request) (config.Member, bool) {
	m, ok := webapp.MemberFrom(r.Context())
	return m, ok && m.ID != ""
}

func (a *API) meView(r *http.Request, m config.Member) map[string]any {
	si := webapp.SignInFrom(r.Context())
	var p store.Profile
	a.State.View(func(st *store.State) {
		if cur := st.Profiles[m.ID]; cur != nil {
			p = *cur
		}
	})
	// Remember a new sign-in photo so others see it too, when chosen. A chosen GitHub photo is kept as is:
	// the sign-in picture is usually Google's, and must not replace it.
	if pic := si.Picture; p.PhotoFrom != "github.com" && pic != p.Photo && strings.HasPrefix(pic, "https://") && len(pic) <= 1000 {
		_ = a.State.Update(func(st *store.State) error {
			cur := st.Profiles[m.ID]
			if cur == nil {
				cur = &store.Profile{}
				st.Profiles[m.ID] = cur
			}
			cur.Photo = pic
			p = *cur
			return nil
		})
	}
	out := view(m, &p)
	providers := make([]map[string]any, 0, len(si.Providers))
	for _, id := range si.Providers {
		pr := map[string]any{"id": id}
		if id == "google.com" && m.Google != "" {
			pr["email"] = m.Google
		}
		if id == "github.com" && m.GitHub != "" {
			pr["login"] = m.GitHub
		}
		providers = append(providers, pr)
	}
	out["providers"] = providers
	out["provider_photo"] = p.Photo
	// Each linked account's own photo, so the web offers the right one under the right name.
	photos := map[string]string{}
	if strings.HasPrefix(si.Picture, "https://") && len(si.Picture) <= 1000 {
		photos["google.com"] = si.Picture
	}
	if gh := githubPhoto(m); gh != "" {
		photos["github.com"] = gh
	}
	out["provider_photos"] = photos
	out["has_upload"] = p.AvatarHash != ""
	out["uploads"] = a.Images != nil
	out["editable"] = []string{"name", "status", "avatar"}
	return out
}

func (a *API) me(w http.ResponseWriter, r *http.Request) {
	m, ok := a.who(r)
	if !ok {
		fail(w, 401, "not_signed_in", "sign in")
		return
	}
	send(w, 200, a.meView(r, m))
}

func cleanText(s string, max int) (string, bool) {
	s = strings.TrimSpace(s)
	if len([]rune(s)) > max {
		return "", false
	}
	for _, c := range s {
		if unicode.IsControl(c) {
			return "", false
		}
	}
	return s, true
}

func decode(w http.ResponseWriter, r *http.Request, v any, limit int64) bool {
	b, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		fail(w, 413, "too_large", "body too large")
		return false
	}
	d := json.NewDecoder(bytes.NewReader(b))
	d.DisallowUnknownFields()
	if err := d.Decode(v); err != nil {
		fail(w, 400, "invalid", "only name, status and avatar can change: "+err.Error())
		return false
	}
	return true
}

func (a *API) patch(w http.ResponseWriter, r *http.Request) {
	m, ok := a.who(r)
	if !ok {
		fail(w, 401, "not_signed_in", "sign in")
		return
	}
	var in struct {
		Name   *string `json:"name"`
		Status *string `json:"status"`
		Avatar *string `json:"avatar"`
		// Provider picks whose photo "provider" means: google.com (the sign-in picture) or github.com.
		Provider *string `json:"provider"`
	}
	if !decode(w, r, &in, 4<<10) {
		return
	}
	var name, status string
	if in.Name != nil {
		if name, ok = cleanText(*in.Name, 40); !ok {
			fail(w, 400, "invalid", "name: at most 40 characters, no control characters")
			return
		}
	}
	if in.Status != nil {
		if status, ok = cleanText(*in.Status, 80); !ok {
			fail(w, 400, "invalid", "status: at most 80 characters, no control characters")
			return
		}
	}
	err := a.State.Update(func(st *store.State) error {
		p := st.Profiles[m.ID]
		if p == nil {
			p = &store.Profile{}
		}
		if in.Name != nil {
			p.Name = name // empty: back to the default (handle)
		}
		if in.Status != nil {
			p.Status = status
		}
		if in.Avatar != nil {
			switch *in.Avatar {
			case "initial", "":
				p.Avatar = ""
			case "provider":
				if in.Provider != nil {
					switch *in.Provider {
					case "github.com":
						gh := githubPhoto(m)
						if gh == "" {
							return errors.New("no GitHub account is linked")
						}
						p.Photo, p.PhotoFrom = gh, "github.com"
					case "google.com":
						pic := webapp.SignInFrom(r.Context()).Picture
						if !strings.HasPrefix(pic, "https://") || len(pic) > 1000 {
							return errors.New("no Google photo")
						}
						p.Photo, p.PhotoFrom = pic, "google.com"
					default:
						return errors.New("provider must be google.com or github.com")
					}
				}
				if p.Photo == "" {
					return errors.New("no provider photo")
				}
				p.Avatar = "provider"
			case "upload":
				if p.AvatarHash == "" {
					return errors.New("upload an image first")
				}
				p.Avatar = "upload"
			default:
				return errors.New("avatar must be initial, provider or upload")
			}
		}
		p.Updated = a.now().UTC()
		st.Profiles[m.ID] = p
		return nil
	})
	if err != nil {
		fail(w, 400, "invalid", err.Error())
		return
	}
	send(w, 200, a.meView(r, m))
}

var imageTypes = map[string]bool{"image/png": true, "image/jpeg": true, "image/webp": true, "image/gif": true}

func (a *API) upload(w http.ResponseWriter, r *http.Request) {
	m, ok := a.who(r)
	if !ok {
		fail(w, 401, "not_signed_in", "sign in")
		return
	}
	if a.Images == nil {
		fail(w, 503, "unavailable", "image uploads are off")
		return
	}
	var in struct {
		DataURL string `json:"data_url"`
	}
	if !decode(w, r, &in, MaxAvatar*4/3+1024) {
		return
	}
	head, b64, found := strings.Cut(in.DataURL, ",")
	ctype, isB64 := strings.CutSuffix(strings.TrimPrefix(head, "data:"), ";base64")
	if !found || !isB64 || !strings.HasPrefix(head, "data:") {
		fail(w, 400, "invalid", "data_url must be data:image/...;base64,...")
		return
	}
	data, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(data) == 0 {
		fail(w, 400, "invalid", "bad base64")
		return
	}
	if len(data) > MaxAvatar {
		fail(w, 413, "too_large", "image over 256 KB")
		return
	}
	// Trust the bytes, not the label.
	sniffed := http.DetectContentType(data)
	if !imageTypes[sniffed] || !imageTypes[ctype] {
		fail(w, 400, "invalid", "PNG, JPEG, WebP or GIF only")
		return
	}
	if err := a.Images.Put(r.Context(), m.ID, sniffed, data); err != nil {
		fail(w, 503, "unavailable", "could not store the image")
		return
	}
	sum := sha256.Sum256(data)
	_ = a.State.Update(func(st *store.State) error {
		p := st.Profiles[m.ID]
		if p == nil {
			p = &store.Profile{}
			st.Profiles[m.ID] = p
		}
		p.AvatarHash, p.Avatar, p.Updated = hex.EncodeToString(sum[:]), "upload", a.now().UTC()
		return nil
	})
	send(w, 200, a.meView(r, m))
}

func (a *API) members(w http.ResponseWriter, r *http.Request) {
	out := []map[string]any{}
	a.State.View(func(st *store.State) {
		for _, m := range a.Config.Members {
			out = append(out, view(m, st.Profiles[m.ID]))
		}
	})
	send(w, 200, map[string]any{"members": out})
}

func (a *API) avatar(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	known := false
	for _, m := range a.Config.Members {
		known = known || m.ID == id
	}
	if !known || a.Images == nil {
		fail(w, 404, "not_found", "no avatar")
		return
	}
	ctype, data, err := a.Images.Get(r.Context(), id)
	if errors.Is(err, ErrNoImage) {
		fail(w, 404, "not_found", "no avatar")
		return
	}
	if err != nil || !imageTypes[ctype] {
		fail(w, 503, "unavailable", "could not read the image")
		return
	}
	w.Header().Set("Content-Type", ctype)
	w.Header().Set("Cache-Control", "private, max-age=86400")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'")
	_, _ = w.Write(data)
}

// DisplayName is a member's name everywhere (web, chat, MCP): the profile
// name, then the config name, then the handle. Unknown ids come back as is.
func DisplayName(c *config.Config, st *store.Store, id string) string {
	m, ok := c.Member(id)
	if !ok {
		return id
	}
	var p *store.Profile
	st.View(func(s *store.State) {
		if x := s.Profiles[id]; x != nil {
			cp := *x
			p = &cp
		}
	})
	return view(m, p)["name"].(string)
}

// githubPhoto is the member's GitHub avatar, from the GitHub login in members.yaml (github.com/<login>.png
// redirects to the current avatar). Empty when no GitHub account is linked.
func githubPhoto(m config.Member) string {
	login := strings.TrimSpace(m.GitHub)
	if login == "" || strings.ContainsAny(login, "/?#@ ") || len(login) > 39 {
		return ""
	}
	return "https://github.com/" + login + ".png"
}
