package gitstore

import (
	"context"
	"fmt"
	"net/url"
	"strings"
)

// CommitInfo is one commit in a file's history.
type CommitInfo struct {
	SHA     string `json:"sha"`
	Author  string `json:"author"` // dittoSPACE actor id from the DittoSpace-Actor trailer, else the git author name
	Date    string `json:"date"`   // RFC 3339
	Message string `json:"message"`
}

// Historian lists the commits that touched a path, newest first. GitHub and
// LocalRepo implement it; it is optional for other Remotes.
type Historian interface {
	FileLog(ctx context.Context, path string, limit int) ([]CommitInfo, error)
}

// actorOf reads the actor id from a commit message trailer
// ("DittoSpace-Actor: member:erin" or "agent:cad-coord runtime:…").
func actorOf(msg, fallback string) string {
	for _, l := range strings.Split(msg, "\n") {
		v, ok := strings.CutPrefix(strings.TrimSpace(l), "DittoSpace-Actor:")
		if !ok {
			continue
		}
		f := strings.Fields(v)
		if len(f) > 0 {
			_, id, _ := strings.Cut(f[0], ":")
			if id != "" {
				return id
			}
		}
	}
	return fallback
}

func firstLine(s string) string {
	l, _, _ := strings.Cut(s, "\n")
	return strings.TrimSpace(l)
}

// FileLog uses the commits API with a path filter (follows no renames).
func (g *GitHub) FileLog(ctx context.Context, path string, limit int) ([]CommitInfo, error) {
	if limit <= 0 || limit > 100 {
		limit = 30
	}
	var raw []struct {
		SHA    string `json:"sha"`
		Commit struct {
			Message string `json:"message"`
			Author  struct {
				Name string `json:"name"`
				Date string `json:"date"`
			} `json:"author"`
		} `json:"commit"`
	}
	q := url.Values{"sha": {g.Branch}, "path": {path}, "per_page": {fmt.Sprint(limit)}}
	if err := g.do(ctx, "GET", "/commits?"+q.Encode(), nil, &raw); err != nil {
		if s := status(err); s == 404 || s == 409 {
			return nil, nil
		}
		return nil, err
	}
	out := make([]CommitInfo, 0, len(raw))
	for _, c := range raw {
		out = append(out, CommitInfo{SHA: c.SHA, Author: actorOf(c.Commit.Message, c.Commit.Author.Name), Date: c.Commit.Author.Date, Message: firstLine(c.Commit.Message)})
	}
	return out, nil
}

// FileLog runs git log on the bare repo.
func (r *LocalRepo) FileLog(ctx context.Context, path string, limit int) ([]CommitInfo, error) {
	if limit <= 0 || limit > 100 {
		limit = 30
	}
	out, err := r.git(ctx, nil, nil, "log", fmt.Sprintf("-n%d", limit), "--format=%H%x1f%an%x1f%aI%x1f%B%x1e", r.ref(), "--", path)
	if err != nil {
		return nil, nil // empty repo
	}
	var res []CommitInfo
	for _, rec := range strings.Split(out, "\x1e") {
		f := strings.SplitN(strings.TrimLeft(rec, "\n"), "\x1f", 4)
		if len(f) < 4 {
			continue
		}
		res = append(res, CommitInfo{SHA: f[0], Author: actorOf(f[3], f[1]), Date: f[2], Message: firstLine(f[3])})
	}
	return res, nil
}
