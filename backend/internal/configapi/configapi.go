// Package configapi lets the owner change the live config from the web app:
// members and runtimes, which live in the data repo's config/ folder (spec
// §2.4: git is the source of truth). Each change is one commit that keeps the
// file's comments and order. The config is compiled once at startup and copied
// into sign-in, chat and wake routing, so after a commit the server restarts
// itself (graceful, a few seconds) to load it everywhere; the web app says so
// before the owner confirms.
//
//	POST   /api/members            {id, name, google?, github_id?}   add a member (owner)
//	PATCH  /api/runtimes/{id}      {label?, device?}                 edit a runtime (owner)
//	DELETE /api/runtimes/{id}                                        remove a runtime with no coordinators (owner)
package configapi

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/webapp"
)

// API serves the routes.
type API struct {
	Remote gitstore.Remote
	Config *config.Config
	// Restart reloads the config after a change (main: graceful self-restart).
	// nil: the change is only committed (tests).
	Restart func()
	// Owner returns the signed-in member; default webapp.MemberFrom.
	Owner func(*http.Request) (config.Member, bool)
}

func (a *API) Register(mux *http.ServeMux, wrap func(http.Handler) http.Handler) {
	h := func(p string, f http.HandlerFunc) { mux.Handle(p, wrap(a.ownerOnly(f))) }
	h("POST /api/members", a.addMember)
	h("PATCH /api/runtimes/{id}", a.editRuntime)
	h("DELETE /api/runtimes/{id}", a.removeRuntime)
}

func send(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, errCode, msg string) {
	send(w, code, map[string]string{"error": errCode, "message": msg})
}

func (a *API) ownerOnly(f http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		who := a.Owner
		if who == nil {
			who = func(r *http.Request) (config.Member, bool) { return webapp.MemberFrom(r.Context()) }
		}
		if m, ok := who(r); !ok || m.Role != "owner" {
			fail(w, 403, "owner_only", "only the owner can change members and runtimes")
			return
		}
		if r.Method != http.MethodDelete && !strings.HasPrefix(r.Header.Get("Content-Type"), "application/json") {
			fail(w, 415, "json_only", "send JSON")
			return
		}
		f(w, r)
	}
}

func decode(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 16<<10)).Decode(v); err != nil {
		fail(w, 400, "bad_json", err.Error())
		return false
	}
	return true
}

var idRe = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,31}$`)

func (a *API) addMember(w http.ResponseWriter, r *http.Request) {
	var in struct {
		ID       string `json:"id"`
		Name     string `json:"name"`
		Google   string `json:"google"`
		GitHubID string `json:"github_id"`
		GitHub   string `json:"github"`
	}
	if !decode(w, r, &in) {
		return
	}
	in.ID = strings.ToLower(strings.TrimPrefix(strings.TrimSpace(in.ID), "@"))
	in.Name, in.Google, in.GitHub = strings.TrimSpace(in.Name), strings.TrimSpace(in.Google), strings.TrimSpace(in.GitHub)
	switch {
	case !idRe.MatchString(in.ID):
		fail(w, 400, "invalid", "handle: lowercase letters, digits and dashes, up to 32")
		return
	case in.Name == "":
		fail(w, 400, "invalid", "name is required")
		return
	case in.Google == "" && in.GitHubID == "":
		fail(w, 400, "invalid", "give the Google email or the GitHub user id they sign in with")
		return
	case in.Google != "" && !strings.Contains(in.Google, "@"):
		fail(w, 400, "invalid", "that Google email has no @")
		return
	}
	if _, ok := a.Config.Member(in.ID); ok {
		fail(w, 409, "exists", "@"+in.ID+" is already a member")
		return
	}
	if _, ok := a.Config.Agent(in.ID); ok {
		fail(w, 409, "exists", "@"+in.ID+" is a coordinator's id")
		return
	}
	m := config.Member{ID: in.ID, Name: in.Name, Role: "member", Google: in.Google, GitHub: in.GitHub}
	if in.GitHubID != "" {
		n, err := strconv.ParseInt(strings.TrimSpace(in.GitHubID), 10, 64)
		if err != nil || n <= 0 {
			fail(w, 400, "invalid", "GitHub user id is a number (api.github.com/users/<login> shows it)")
			return
		}
		m.GitHubID = n
	}
	for _, x := range a.Config.Members {
		if m.Google != "" && strings.EqualFold(x.Google, m.Google) {
			fail(w, 409, "exists", m.Google+" already signs in as @"+x.ID)
			return
		}
	}
	err := a.edit(r.Context(), "config/members.yaml", "members", "config: member "+m.ID+" added from the web", func(list *yaml.Node) error {
		var n yaml.Node
		if err := n.Encode(m); err != nil {
			return err
		}
		list.Content = append(list.Content, &n)
		return nil
	})
	a.done(w, err, 201, map[string]any{"member": m})
}

func (a *API) editRuntime(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if _, ok := a.Config.Runtime(id); !ok {
		fail(w, 404, "not_found", "no runtime "+id)
		return
	}
	var in struct {
		Label  *string `json:"label"`
		Device *string `json:"device"`
	}
	if !decode(w, r, &in) {
		return
	}
	if in.Label != nil && strings.TrimSpace(*in.Label) == "" {
		fail(w, 400, "invalid", "label can't be empty")
		return
	}
	err := a.edit(r.Context(), "config/runtimes.yaml", "runtimes", "config: runtime "+id+" edited from the web", func(list *yaml.Node) error {
		item := find(list, id)
		if item == nil {
			return errNotFound
		}
		if in.Label != nil {
			set(item, "label", strings.TrimSpace(*in.Label))
		}
		if in.Device != nil {
			if d := strings.TrimSpace(*in.Device); d == "" {
				del(item, "device")
			} else {
				set(item, "device", d)
			}
		}
		return nil
	})
	a.done(w, err, 200, map[string]any{"ok": true})
}

func (a *API) removeRuntime(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if _, ok := a.Config.Runtime(id); !ok {
		fail(w, 404, "not_found", "no runtime "+id)
		return
	}
	// A coordinator on a missing runtime fails config validation, and the server would not start: refuse.
	if on := a.Config.AgentsOn(id); len(on) > 0 {
		ids := make([]string, len(on))
		for i, x := range on {
			ids[i] = x.ID
		}
		fail(w, 409, "in_use", "coordinators still use it: "+strings.Join(ids, ", ")+". Remove them first.")
		return
	}
	err := a.edit(r.Context(), "config/runtimes.yaml", "runtimes", "config: runtime "+id+" removed from the web", func(list *yaml.Node) error {
		for i, c := range list.Content {
			if scalar(c, "id") == id {
				list.Content = append(list.Content[:i:i], list.Content[i+1:]...)
				return nil
			}
		}
		return errNotFound
	})
	a.done(w, err, 200, map[string]any{"ok": true})
}

var errNotFound = errors.New("not in the file")

func (a *API) done(w http.ResponseWriter, err error, code int, out map[string]any) {
	switch {
	case errors.Is(err, errNotFound):
		fail(w, 404, "not_found", "not found in the data repo's config")
	case err != nil:
		fail(w, 502, "not_saved", "not saved: "+err.Error())
	default:
		out["restarting"] = a.Restart != nil
		send(w, code, out)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		if a.Restart != nil {
			a.Restart()
		}
	}
}

// edit changes the YAML list under listKey in a data repo config file and
// commits it, keeping comments and order. Retries when the repo moves.
func (a *API) edit(ctx context.Context, path, listKey, msg string, f func(list *yaml.Node) error) error {
	if a.Remote == nil {
		return errors.New("no data repo configured")
	}
	for try := 0; try < 3; try++ {
		head, err := a.Remote.Head(ctx)
		if err != nil {
			return err
		}
		old, blob, err := a.Remote.ReadFile(ctx, head, path)
		if errors.Is(err, gitstore.ErrNotFound) {
			old, err = []byte(listKey+": []\n"), nil
		}
		if err != nil {
			return err
		}
		body, err := Edit(old, listKey, f)
		if err != nil {
			return err
		}
		_, err = a.Remote.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: msg,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace",
			Files: []gitstore.FileChange{{Path: path, Content: body, BaseBlob: blob}}})
		if err == nil {
			return nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return err
		}
	}
	return errors.New("data repo kept moving; " + path + " not saved")
}

// Edit applies f to the sequence under listKey of a YAML document and returns
// the new document (2-space indent, comments kept).
func Edit(doc []byte, listKey string, f func(list *yaml.Node) error) ([]byte, error) {
	var root yaml.Node
	if err := yaml.Unmarshal(doc, &root); err != nil {
		return nil, err
	}
	if root.Kind == 0 {
		root = yaml.Node{Kind: yaml.DocumentNode, Content: []*yaml.Node{{Kind: yaml.MappingNode}}}
	}
	if root.Kind != yaml.DocumentNode || len(root.Content) == 0 || root.Content[0].Kind != yaml.MappingNode {
		return nil, fmt.Errorf("%s: not a YAML mapping", listKey)
	}
	m := root.Content[0]
	var list *yaml.Node
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == listKey {
			list = m.Content[i+1]
		}
	}
	if list == nil {
		list = &yaml.Node{Kind: yaml.SequenceNode}
		m.Content = append(m.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: listKey}, list)
	}
	if list.Kind == yaml.ScalarNode && (list.Value == "" || list.Tag == "!!null") {
		list.Kind, list.Tag, list.Value = yaml.SequenceNode, "", ""
	}
	if list.Kind != yaml.SequenceNode {
		return nil, fmt.Errorf("%s is not a list", listKey)
	}
	list.Style = 0 // "[]" becomes a block list once it has entries
	if err := f(list); err != nil {
		return nil, err
	}
	var b bytes.Buffer
	enc := yaml.NewEncoder(&b)
	enc.SetIndent(2)
	if err := enc.Encode(&root); err != nil {
		return nil, err
	}
	_ = enc.Close()
	return b.Bytes(), nil
}

func scalar(m *yaml.Node, key string) string {
	if m.Kind != yaml.MappingNode {
		return ""
	}
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1].Value
		}
	}
	return ""
}

func find(list *yaml.Node, id string) *yaml.Node {
	for _, c := range list.Content {
		if scalar(c, "id") == id {
			return c
		}
	}
	return nil
}

func set(m *yaml.Node, key, val string) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content[i+1].Kind, m.Content[i+1].Tag, m.Content[i+1].Value, m.Content[i+1].Style = yaml.ScalarNode, "!!str", val, 0
			return
		}
	}
	m.Content = append(m.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: key}, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: val})
}

func del(m *yaml.Node, key string) {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			m.Content = append(m.Content[:i:i], m.Content[i+2:]...)
			return
		}
	}
}
