package authz

import (
	"github.com/isycat/dittoSPACE/backend/internal/serverpage"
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
	ReturnTo              string // Redirect, shortened for reading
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
		Client: name, Redirect: p.Redirect, ReturnTo: returnHost(p.Redirect), Err: errMsg, Runtimes: s.oauthRuntimes(), Hint: hint,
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
	serverpage.Header(w, formActionHosts(p.Redirect))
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
	if p.State != "" {
		if s.handoff == nil {
			s.handoff = map[string]handoffCode{}
		}
		for k, v := range s.handoff {
			if s.now().After(v.exp) {
				delete(s.handoff, k)
			}
		}
		if len(s.handoff) < 100 {
			s.handoff[rtID+"\x00"+p.State] = handoffCode{code: code, exp: s.now().Add(CodeTTL)}
		}
	}
	s.mu.Unlock()
	s.log().Info("oauth consent", "runtime", rtID, "client", c.Name, "by", who)
	q := url.Values{"code": {code}, "iss": {s.Base}}
	if p.State != "" {
		q.Set("state", p.State)
	}
	http.Redirect(w, r, addQuery(p.Redirect, q), http.StatusFound)
}

// returnHost shortens the redirect for reading ("Returns to localhost:5000").
func returnHost(redirect string) string {
	u, err := url.Parse(redirect)
	switch {
	case err != nil:
		return redirect
	case u.Scheme == "http" || u.Scheme == "https":
		return u.Host
	default:
		return u.Scheme + "://" + u.Host
	}
}

var consentTmpl = serverpage.Page("consent", `{{template "head" "Connect"}}{{template "applink"}}
{{if eq .State "signin"}}
<h1>Sign in to connect {{.Client}}</h1>
<p>Sign in to dittoSPACE and you'll come straight back here to approve it.</p>
{{if .Err}}<p class="err" role="alert">{{.Err}}</p>{{end}}
<div class="acts"><a class="btn fill" href="{{.SignInURL}}">Sign in</a><a class="btn" href="{{.CancelURL}}">Cancel</a></div>
<details><summary>Headless? Use the owner key</summary>
<form method="post" action="/oauth/authorize">
{{range $k, $v := .Hidden}}<input type="hidden" name="{{$k}}" value="{{$v}}">{{end}}
{{if not .Hint}}<label for="rt2">Which install is this?</label>
<select id="rt2" name="runtime" required><option value="" disabled selected>Choose</option>{{range .Runtimes}}<option value="{{.ID}}">{{.Label}}</option>{{end}}</select>{{end}}
<label for="k2">Owner key</label>
<input id="k2" name="owner_key" type="password" autocomplete="current-password" required>
<div class="acts"><button class="btn fill" type="submit">Approve</button></div>
</form></details>
{{else if eq .State "notowner"}}
<h1>Only the owner can connect apps</h1>
<p>You're signed in as {{.Member}}. Ask the owner to connect {{.Client}}.</p>
<div class="acts"><a class="btn fill" href="{{.CancelURL}}">Back</a></div>
{{else}}
<h1>Connect {{.Client}}</h1>
<p>It will be able to read and update your dittoSPACE work.</p>
{{if .Err}}<p class="err" role="alert">{{.Err}}</p>{{end}}
<form method="post" action="/oauth/authorize">
{{range $k, $v := .Hidden}}<input type="hidden" name="{{$k}}" value="{{$v}}">{{end}}
{{if .Hint}}
<div class="box"><svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="m8 12 3 3 5-6"/></svg><div><b>{{.HintLabel}}</b>{{if .Member}}<span>Signed in as {{.Member}}</span>{{end}}</div></div>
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
<div class="acts"><button class="btn fill" type="submit">Approve</button><a class="btn" href="{{.CancelURL}}">Cancel</a></div>
</form>
{{if and .Member (not .Hint)}}<p class="fine">Signed in as {{.Member}}</p>{{end}}
{{end}}
<p class="fine" title="{{.Redirect}}">Returns to {{.ReturnTo}}</p>
{{template "foot"}}`)
