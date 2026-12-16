package main

import (
	"context"
	"log/slog"
	"strings"
	"time"

	"github.com/isycat/dittoSPACE/backend/internal/backlog"
	"github.com/isycat/dittoSPACE/backend/internal/config"
	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
	"github.com/isycat/dittoSPACE/backend/internal/wake"
	"github.com/isycat/dittoSPACE/backend/internal/wiki"
)

// maxWikiMentions caps the coordinators one page edit can wake.
const maxWikiMentions = 10

// newWiki makes the wiki service on the data repo: a space per project in
// projects.yaml (hidden test projects left out) plus Shared; item ids in
// pages link through the backlog; new @mentions of coordinators wake them.
func newWiki(remote gitstore.Remote, bl *backlog.Service, cfg *config.Config, wd *wake.Dispatcher, base string, log *slog.Logger) *wiki.Service {
	w := &wiki.Service{Remote: remote, Log: log}
	if bl != nil {
		w.Spaces = func(ctx context.Context) ([]wiki.SpaceInfo, error) {
			ps, err := bl.Projects(ctx)
			if err != nil {
				return nil, err
			}
			var out []wiki.SpaceInfo
			for _, p := range ps {
				if p.Hidden {
					continue
				}
				name := p.Name
				if name == "" {
					name = p.ID
				}
				out = append(out, wiki.SpaceInfo{ID: p.ID, Name: name, Icon: p.IconEmoji(), IconImage: p.IconImage})
			}
			return out, nil
		}
		w.Item = func(id string) (string, bool) {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			e, err := bl.Get(ctx, id)
			if err != nil || e == nil {
				return "", false
			}
			return e.Project, true
		}
	}
	w.Changed = func(ctx context.Context, ev wiki.ChangeEvent) {
		log.Info("wiki: "+ev.What, "space", ev.Space, "path", ev.Path, "new_path", ev.NewPath, "by", ev.By.ID)
		if wd == nil || len(ev.Mentions) == 0 {
			return
		}
		var targets []string
		for _, m := range ev.Mentions {
			if _, ok := cfg.Agent(m); ok && m != ev.By.ID {
				targets = append(targets, m)
			}
			if len(targets) == maxWikiMentions {
				break
			}
		}
		if len(targets) == 0 {
			return
		}
		origin := "human"
		if ev.By.Agent {
			origin = "coordinator"
		}
		project := ev.Space
		if project == wiki.SharedSpace {
			project = ""
		}
		ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
		defer cancel()
		title := strings.TrimSpace(ev.Title)
		if _, _, err := wd.Emit(ctx, wake.EventIn{Type: "wiki.mentioned", Project: project, Origin: origin, Actor: ev.By.ID,
			Title: "mentioned you on wiki page " + title, Link: base + wiki.PageURL(ev.Space, ev.Path),
			Body: "Read it with wiki_get space=" + ev.Space + " path=" + ev.Path, Targets: targets, CauseWake: ev.By.Wake}); err != nil {
			log.Warn("wiki: mention wake failed", "err", err)
		}
	}
	return w
}
