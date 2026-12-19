package backlog

import (
	"context"
	"net/url"
	"regexp"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Valid link types (spec §2.3, §4, DS-7, DS-19).
var validLinkTypes = []string{"repo", "issue", "pr", "commit", "code", "url", "wiki", "depends_on", "blocks"}

var (
	// codePermalinkRe enforces GitHub blob permalinks with a full 40-hex commit SHA
	// (no branch names like main or dev) and optional #L<n> or #L<n>-L<m> range.
	codePermalinkRe = regexp.MustCompile(`^https://github\.com/([A-Za-z0-9._-]+/[A-Za-z0-9._-]+)/blob/([0-9a-f]{40})/([^\s#]+?)(?:#L\d+(?:-L\d+)?)?$`)
	wikiSpaceRe     = regexp.MustCompile(`^[a-z0-9][a-z0-9-]{0,39}$`)
)

// MaxLinkLabel caps link labels.
const MaxLinkLabel = 160

// MaxLinkURL caps external URLs.
const MaxLinkURL = 1000

// AddLink validates and adds one typed link to an item (spec §4 link_add).
// Element op: always merges without requiring base_sha.
func (s *Service) AddLink(ctx context.Context, by gitstore.Actor, ref string, in gitstore.Link) (*Entry, error) {
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, err
	}
	link, err := s.validateLink(ctx, e, in)
	if err != nil {
		return nil, err
	}
	return s.submit(ctx, e, e.SHA, gitstore.AddLink{Link: link}, by)
}

// RemoveLink removes a link matching url or id (spec §4 link_remove).
// Element op: always merges without requiring base_sha.
func (s *Service) RemoveLink(ctx context.Context, by gitstore.Actor, ref, target string) (*Entry, error) {
	target = strings.TrimSpace(target)
	if target == "" {
		return nil, errf(CodeInvalid, "url or id is required")
	}
	e, err := s.Get(ctx, ref)
	if err != nil {
		return nil, err
	}
	return s.submit(ctx, e, e.SHA, gitstore.RemoveLink{URL: target}, by)
}

func (s *Service) validateLink(ctx context.Context, e *Entry, in gitstore.Link) (gitstore.Link, error) {
	typ := strings.ToLower(strings.TrimSpace(in.Type))
	if !slices.Contains(validLinkTypes, typ) {
		return gitstore.Link{}, errf(CodeInvalid, "unknown link type %q (allowed: %s)", in.Type, strings.Join(validLinkTypes, ", "))
	}
	label := strings.TrimSpace(in.Label)
	if utf8.RuneCountInString(label) > MaxLinkLabel {
		return gitstore.Link{}, errf(CodeTooLarge, "label over %d characters", MaxLinkLabel)
	}
	rawURL := strings.TrimSpace(in.URL)
	rawID := strings.TrimSpace(in.ID)

	switch typ {
	case "depends_on", "blocks":
		target := rawID
		if target == "" {
			target = rawURL
		}
		if target == "" {
			return gitstore.Link{}, errf(CodeInvalid, "%s link requires an item id", typ)
		}
		other, err := s.Get(ctx, target)
		if err != nil {
			return gitstore.Link{}, errf(CodeInvalid, "%s %s: no such item", typ, target)
		}
		if other.Key() == e.Key() {
			return gitstore.Link{}, errf(CodeInvalid, "an item cannot link to itself")
		}
		id := other.ID
		if other.Project != e.Project {
			id = other.Key()
		}
		return gitstore.Link{Type: typ, ID: id, Label: label}, nil

	case "wiki":
		target := rawID
		if target == "" {
			target = rawURL
		}
		target = strings.TrimPrefix(target, "/wiki/")
		target = strings.Trim(target, "/")
		space, path, ok := strings.Cut(target, "/")
		space = strings.ToLower(space)
		path = strings.ToLower(strings.Trim(path, "/"))
		if !ok || !wikiSpaceRe.MatchString(space) || path == "" || len(path) > 200 || strings.Contains(path, "..") || strings.ContainsAny(path, " \t\r\n") {
			return gitstore.Link{}, errf(CodeInvalid, "wiki link must be <space>/<path> (e.g. examplecad/design/sketcher)")
		}
		return gitstore.Link{Type: "wiki", ID: space + "/" + path, Label: label}, nil

	case "code":
		if rawURL == "" {
			return gitstore.Link{}, errf(CodeInvalid, "code link requires a GitHub permalink url")
		}
		if len(rawURL) > MaxLinkURL {
			return gitstore.Link{}, errf(CodeTooLarge, "url over %d characters", MaxLinkURL)
		}
		m := codePermalinkRe.FindStringSubmatch(rawURL)
		if m == nil {
			return gitstore.Link{}, errf(CodeInvalid, "code link must be a GitHub blob permalink with a 40-hex commit SHA (https://github.com/<owner>/<repo>/blob/<40-hex-sha>/<path>#L<n>), not a branch name")
		}
		repo := m[1]
		s.mu.Lock()
		proj, ok := s.projectLocked(e.Project)
		s.mu.Unlock()
		if ok && len(proj.Repos) > 0 {
			matched := false
			for _, r := range proj.Repos {
				if strings.EqualFold(strings.TrimSpace(r), repo) {
					matched = true
					break
				}
			}
			if !matched {
				return gitstore.Link{}, errf(CodeInvalid, "code link repo %s is not one of %s's repos (%s)", repo, proj.ID, strings.Join(proj.Repos, ", "))
			}
		}
		return gitstore.Link{Type: "code", URL: rawURL, Label: label}, nil

	default:
		if rawURL == "" {
			return gitstore.Link{}, errf(CodeInvalid, "%s link requires url", typ)
		}
		if len(rawURL) > MaxLinkURL {
			return gitstore.Link{}, errf(CodeTooLarge, "url over %d characters", MaxLinkURL)
		}
		u, err := url.Parse(rawURL)
		if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Host == "" {
			return gitstore.Link{}, errf(CodeInvalid, "url must be http:// or https://")
		}
		return gitstore.Link{Type: typ, URL: rawURL, Label: label}, nil
	}
}

// ItemsLinkingWiki returns all items that have a {type: wiki, id: "<space>/<path>"}
// link pointing to the given wiki page (DS-19 derived backlinks).
func (s *Service) ItemsLinkingWiki(ctx context.Context, space, path string) []*Entry {
	if err := s.ensure(ctx); err != nil {
		return nil
	}
	space = strings.ToLower(strings.TrimSpace(space))
	path = strings.ToLower(strings.Trim(strings.TrimSpace(path), "/"))
	altSpace := space
	if space == "_shared" {
		altSpace = "shared"
	} else if space == "shared" {
		altSpace = "_shared"
	}
	want1 := space + "/" + path
	want2 := altSpace + "/" + path
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []*Entry
	for _, e := range s.items {
		for _, l := range e.Meta.Links {
			if l.Type != "wiki" {
				continue
			}
			id := strings.ToLower(strings.Trim(l.ID, "/"))
			if id == want1 || id == want2 {
				out = append(out, e)
				break
			}
		}
	}
	slices.SortFunc(out, func(a, b *Entry) int {
		if a.Project != b.Project {
			return strings.Compare(a.Project, b.Project)
		}
		return strings.Compare(a.ID, b.ID)
	})
	return out
}
