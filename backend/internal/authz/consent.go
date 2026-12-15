package authz

import (
	"html/template"
	"net/http"
	"net/url"
	"strings"

	"github.com/isycat/dittoSPACE/backend/internal/config"
)

// ResourceFor is the MCP URL of one runtime install: /mcp/<runtime>. Each
// install is configured with its own URL, so the consent page knows which
// runtime is connecting without asking (owner 14:31).
func (s *Server) ResourceFor(runtime string) string { return s.Resource() + "/" + runtime }

// resourceRuntime validates an RFC 8707 resource: empty or /mcp (no hint),
// or /mcp/<runtime> for a runtime that may sign in with OAuth.
func (s *Server) resourceRuntime(res string) (string, bool) {
	res = strings.TrimSuffix(res, "/")
	if res == "" || res == s.Resource() {
		return "", true
	}
	rt, ok := strings.CutPrefix(res, s.Resource()+"/")
	if !ok {
		return "", false
	}
	r, ok := s.Config.Runtime(rt)
	return rt, ok && r.OAuth()
}

func (s *Server) oauthRuntimes() []config.Runtime {
	var rts []config.Runtime
	for _, rt := range s.Config.Runtimes {
		if rt.OAuth() {
			rts = append(rts, rt)
		}
	}
	return rts
}

// signedInOwner reports the web session's member. ok is false when no one is
// signed in; owner is false for a signed-in non-owner.
func (s *Server) signedInOwner(r *http.Request) (id string, owner, ok bool) {
	if s.Member == nil {
		return "", false, false
	}
	id, role, err := s.Member(r)
	if err != nil || id == "" {
		return "", false, false
	}
	return id, role == "owner", true
}

type consentView struct {
	Client, Redirect, Err string
	State                 string // signin | owner | notowner | ownerkey
	SignInURL, CancelURL  string
	Member                string
	Runtimes              []config.Runtime
	Hint, HintLabel       string
	Hidden                map[string]string
	ShowKey               bool
}

func (s *Server) renderConsent(w http.ResponseWriter, r *http.Request, p authzParams, c client, errMsg string, code int) {
	name := c.Name
	if name == "" {
		name = "An MCP client"
	}
	hint, _ := s.resourceRuntime(p.Resource)
	v := consentView{
		Client: name, Redirect: p.Redirect, Err: errMsg, Runtimes: s.oauthRuntimes(), Hint: hint,
		Hidden: map[string]string{
			"client_id": p.ClientID, "redirect_uri": p.Redirect, "code_challenge": p.Challenge,
			"state": p.State, "resource": p.Resource, "scope": p.Scope,
		},
	}
	if rt, ok := s.Config.Runtime(hint); ok {
		v.HintLabel = rt.Label
	}
	cancel := url.Values{"error": {"access_denied"}, "iss": {s.Base}}
	if p.State != "" {
		cancel.Set("state", p.State)
	}
	v.CancelURL = addQuery(p.Redirect, cancel)
	switch id, owner, ok := s.signedInOwner(r); {
	case s.Member == nil:
		v.State, v.ShowKey = "ownerkey", true
	case !ok:
		// Back here after the web app's sign-in (it follows ?next= to /oauth/ only).
		back := "/oauth/authorize?" + r.URL.RawQuery
		if r.Method == http.MethodPost {
			back = "/oauth/authorize?" + url.Values{
				"response_type": {"code"}, "code_challenge_method": {"S256"}, "client_id": {p.ClientID},
				"redirect_uri": {p.Redirect}, "code_challenge": {p.Challenge}, "state": {p.State},
				"resource": {p.Resource}, "scope": {p.Scope},
			}.Encode()
		}
		v.State, v.SignInURL, v.ShowKey = "signin", "/?next="+url.QueryEscape(back), true
	case !owner:
		v.State, v.Member = "notowner", id
	default:
		v.State, v.Member = "owner", id
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; form-action 'self' "+formActionHosts(p.Redirect))
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.WriteHeader(code)
	_ = consentTmpl.Execute(w, v)
}

// sameOrigin rejects cross-site form posts (the session cookie is SameSite=Lax,
// so a cross-site POST carries no session anyway; this is the second lock).
func (s *Server) sameOrigin(r *http.Request) bool {
	if sf := r.Header.Get("Sec-Fetch-Site"); sf != "" {
		return sf == "same-origin"
	}
	o := r.Header.Get("Origin")
	return o == "" || o == s.Base
}

func (s *Server) authorizePost(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		http.Error(w, "bad form", 400)
		return
	}
	p, c, err := s.parseAuthz(r, r.PostForm)
	if err != nil {
		http.Error(w, "Invalid authorization request: "+err.Error(), 400)
		return
	}
	if len(p.Challenge) < 43 {
		s.redirectErr(w, r, p, "invalid_request", "PKCE S256 required")
		return
	}
	hint, ok := s.resourceRuntime(p.Resource)
	if !ok {
		s.redirectErr(w, r, p, "invalid_target", "unknown resource")
		return
	}
	who := ""
	if key := r.PostForm.Get("owner_key"); key != "" {
		if !CheckOwnerKey(s.OwnerKey, key) {
			s.renderConsent(w, r, p, c, "That owner key is wrong.", 403)
			return
		}
		who = "owner key"
	} else {
		id, owner, signed := s.signedInOwner(r)
		switch {
		case !s.sameOrigin(r):
			http.Error(w, "cross-site request", 403)
			return
		case !signed:
			s.renderConsent(w, r, p, c, "Your sign-in expired. Sign in again.", 401)
			return
		case !owner:
			s.renderConsent(w, r, p, c, "", 403)
			return
		}
		who = id
	}
	rtID := r.PostForm.Get("runtime")
	if rtID == "" {
		rtID = hint
	}
	rt, ok := s.Config.Runtime(rtID)
	if !ok || !rt.OAuth() {
		s.renderConsent(w, r, p, c, "Pick which install this is.", 400)
		return
	}
	code := randToken()
	s.mu.Lock()
	for k, v := range s.codes { // drop expired codes
		if s.now().After(v.Exp) {
			delete(s.codes, k)
		}
	}
	s.codes[HashToken(code)] = &authCode{
		ClientID: p.ClientID, ClientName: c.Name, Redirect: p.Redirect, Challenge: p.Challenge,
		Runtime: rtID, Resource: p.Resource, Exp: s.now().Add(CodeTTL),
	}
	s.mu.Unlock()
	s.log().Info("oauth consent", "runtime", rtID, "client", c.Name, "by", who)
	q := url.Values{"code": {code}, "iss": {s.Base}}
	if p.State != "" {
		q.Set("state", p.State)
	}
	http.Redirect(w, r, addQuery(p.Redirect, q), http.StatusFound)
}

// Page in the app's M3 dark palette with the [ ] mark (docs/mockups).
var consentTmpl = template.Must(template.New("c").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="dark light"><title>Connect to dittoSPACE</title>
<style>
:root{--bg:#111318;--card:#1d2026;--on:#e2e2e9;--muted:#c4c6d0;--line:#43474e;--pri:#aac7ff;--onpri:#0a305f;--err:#ffb4ab;--chip:#2a2d34}
@media (prefers-color-scheme:light){:root{--bg:#f9f9ff;--card:#fff;--on:#191c20;--muted:#44474e;--line:#c4c6d0;--pri:#405f91;--onpri:#fff;--err:#ba1a1a;--chip:#e7e8ee}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--on);font:16px/1.5 "Google Sans Text","Roboto",system-ui,sans-serif;padding:16px}
main{background:var(--card);border-radius:28px;padding:32px 28px;width:100%;max-width:440px;box-shadow:0 1px 3px #0004}
.mark{display:flex;align-items:center;gap:10px;font:600 20px "Google Sans","Roboto",system-ui,sans-serif;margin-bottom:28px}
.mark b{font-family:ui-monospace,"Roboto Mono",monospace;color:var(--pri);letter-spacing:.12em}
h1{font:400 24px/1.3 "Google Sans","Roboto",system-ui,sans-serif;margin:0 0 8px}
p{margin:0 0 16px;color:var(--muted)}.err{color:var(--err)}
.who{display:inline-flex;align-items:center;gap:8px;background:var(--chip);border-radius:8px;padding:6px 12px;margin:0 0 20px;font-size:14px}
label{display:block;font-size:14px;color:var(--muted);margin:16px 0 6px}
select,input{width:100%;padding:14px 16px;border-radius:12px;border:1px solid var(--line);background:transparent;color:inherit;font:inherit}
select option{background:var(--card)}
.rt{display:flex;align-items:center;justify-content:space-between;gap:12px;border:1px solid var(--line);border-radius:12px;padding:14px 16px}
.rt span{font-weight:500}
details{margin-top:12px}summary{cursor:pointer;color:var(--pri);font-size:14px;list-style:none}summary::-webkit-details-marker{display:none}
.row{display:flex;gap:12px;margin-top:28px;justify-content:flex-end}
.btn{border:0;border-radius:20px;padding:10px 24px;font:500 14px "Google Sans","Roboto",system-ui,sans-serif;cursor:pointer;text-decoration:none;display:inline-block}
.fill{background:var(--pri);color:var(--onpri)}.text{background:none;color:var(--pri)}
.fine{font-size:12px;margin-top:24px;word-break:break-all}
</style></head><body><main>
<div class="mark"><b>[ ]</b> dittoSPACE</div>
{{if eq .State "signin"}}
<h1>Sign in to connect {{.Client}}</h1>
<p>Sign in to dittoSPACE and you'll come straight back here to approve it.</p>
{{if .Err}}<p class="err">{{.Err}}</p>{{end}}
<div class="row"><a class="btn text" href="{{.CancelURL}}">Cancel</a><a class="btn fill" href="{{.SignInURL}}">Sign in</a></div>
{{else if eq .State "notowner"}}
<h1>Only the owner can connect apps</h1>
<p>You're signed in as {{.Member}}. Ask the owner to connect {{.Client}}.</p>
<div class="row"><a class="btn fill" href="{{.CancelURL}}">Back</a></div>
{{else}}
<h1>Connect {{.Client}}</h1>
<p>It will be able to read and update your dittoSPACE work as this install.</p>
{{if .Member}}<div class="who">Signed in as {{.Member}}</div>{{end}}
{{if .Err}}<p class="err">{{.Err}}</p>{{end}}
<form method="post" action="/oauth/authorize">
{{range $k, $v := .Hidden}}<input type="hidden" name="{{$k}}" value="{{$v}}">{{end}}
{{if .Hint}}
<div class="rt"><span>{{.HintLabel}}</span></div>
<details><summary>Not this install?</summary>
<label for="rt">Install</label>
<select id="rt" name="runtime"><option value="">{{.HintLabel}}</option>{{range .Runtimes}}<option value="{{.ID}}">{{.Label}}</option>{{end}}</select>
</details>
{{else}}
<label for="rt">Which install is this?</label>
<select id="rt" name="runtime" required><option value="" disabled selected>Choose</option>{{range .Runtimes}}<option value="{{.ID}}">{{.Label}}</option>{{end}}</select>
{{end}}
{{if eq .State "ownerkey"}}
<label for="k">Owner key</label>
<input id="k" name="owner_key" type="password" autocomplete="current-password" required>
{{end}}
<div class="row"><a class="btn text" href="{{.CancelURL}}">Cancel</a><button class="btn fill" type="submit">Approve</button></div>
</form>
{{end}}
{{if eq .State "signin"}}
<details><summary>Headless? Use the owner key</summary>
<form method="post" action="/oauth/authorize">
{{range $k, $v := .Hidden}}<input type="hidden" name="{{$k}}" value="{{$v}}">{{end}}
{{if not .Hint}}<label for="rt2">Which install is this?</label>
<select id="rt2" name="runtime" required>{{range .Runtimes}}<option value="{{.ID}}">{{.Label}}</option>{{end}}</select>{{end}}
<label for="k2">Owner key</label>
<input id="k2" name="owner_key" type="password" autocomplete="current-password" required>
<div class="row"><button class="btn fill" type="submit">Approve</button></div>
</form></details>
{{end}}
<p class="fine">Returns to {{.Redirect}}</p>
</main></body></html>`))
