package backlog

import (
	"errors"
	"strings"
	"testing"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

func TestProjectIcon(t *testing.T) {
	s, repo, _, ctx := newService(t)
	by := gitstore.Actor{ID: "examplecad-claude", Agent: true}
	file := func(path string) string {
		head, _ := repo.Head(ctx)
		b, _, err := repo.ReadFile(ctx, head, path)
		if errors.Is(err, gitstore.ErrNotFound) {
			return "<none>"
		}
		if err != nil {
			t.Fatal(err)
		}
		return string(b)
	}

	p, err := s.SetProjectIcon(ctx, "examplecad", IconIn{Emoji: "📐"}, by)
	if err != nil || p.IconEmoji() != "📐" {
		t.Fatalf("emoji: %+v %v", p, err)
	}
	y := file("config/projects.yaml")
	if !strings.Contains(y, `icon: "📐"`) || !strings.Contains(y, "kernel blends") || !strings.Contains(y, "id: examplecode") {
		t.Fatalf("projects.yaml after emoji:\n%s", y)
	}

	svg := []byte(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><rect width="8" height="8"/></svg>`)
	p, err = s.SetProjectIcon(ctx, "CAD", IconIn{Image: svg}, by)
	if err != nil || p.IconKind() != "image" || !strings.HasPrefix(p.IconImage, "data:image/svg+xml;base64,") {
		t.Fatalf("image: %+v %v", p, err)
	}
	if file("config/icons/examplecad.svg") != string(svg) || !strings.Contains(file("config/projects.yaml"), "icon: icons/examplecad.svg") {
		t.Fatal("image not saved")
	}
	png := append([]byte("\x89PNG\r\n\x1a\n"), make([]byte, 40)...)
	if _, err = s.SetProjectIcon(ctx, "examplecad", IconIn{Image: png}, by); err != nil {
		t.Fatal(err)
	}
	if file("config/icons/examplecad.svg") != "<none>" || file("config/icons/examplecad.png") == "<none>" {
		t.Fatal("old svg should be removed, png saved")
	}
	p, err = s.SetProjectIcon(ctx, "examplecad", IconIn{Clear: true}, by)
	if err != nil || p.Icon != "" || p.IconImage != "" {
		t.Fatalf("clear: %+v %v", p, err)
	}
	if strings.Contains(file("config/projects.yaml"), "icon:") || file("config/icons/examplecad.png") != "<none>" {
		t.Fatal("clear left the icon behind")
	}

	for _, bad := range []IconIn{{}, {Emoji: "A"}, {Emoji: "🚀 x"}, {Image: []byte("hello")},
		{Image: []byte(`<svg><script>alert(1)</script></svg>`)}, {Image: make([]byte, MaxIconBytes+1)},
		{Emoji: "🚀", Clear: true}} {
		if _, err := s.SetProjectIcon(ctx, "examplecad", bad, by); err == nil {
			t.Errorf("accepted %+v", bad)
		}
	}
	if _, err := s.SetProjectIcon(ctx, "nope", IconIn{Emoji: "🚀"}, by); Code(err) != CodeNotFound {
		t.Errorf("unknown project: %v", err)
	}
}
