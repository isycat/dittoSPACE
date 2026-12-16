package backlog

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf8"

	"gopkg.in/yaml.v3"

	"github.com/isycat/dittoSPACE/backend/internal/gitstore"
)

// Project icons (owner 2026-12-16: project owners set their project's icon).
// An icon is an emoji kept in projects.yaml, or a small image kept in the
// data repo at config/icons/<project>.<ext> and named by projects.yaml.

// MaxIconBytes caps an icon image. The web app gets icons inline with the
// project list, so they must stay small.
const MaxIconBytes = 32 << 10

const iconDir = "icons/" // under config/

var unescapeU = regexp.MustCompile(`\\U[0-9A-Fa-f]{8}`)

// IconIsImage says the icon names an image file rather than being an emoji.
func IconIsImage(icon string) bool { return strings.HasPrefix(icon, iconDir) }

// IconKind is "emoji", "image" or "" (none set).
func (p Project) IconKind() string {
	switch {
	case p.Icon == "":
		return ""
	case IconIsImage(p.Icon):
		return "image"
	}
	return "emoji"
}

// IconEmoji is the emoji icon, or "".
func (p Project) IconEmoji() string {
	if p.IconKind() == "emoji" {
		return p.Icon
	}
	return ""
}

// CheckEmoji accepts one emoji or symbol: 1-8 code points, no ASCII, no
// spaces or control characters.
func CheckEmoji(s string) error {
	n := utf8.RuneCountInString(s)
	if n == 0 || n > 8 || len(s) > 40 {
		return errf(CodeInvalid, "emoji: give one emoji, such as 🚀")
	}
	for _, r := range s {
		if r < 0x80 || unicode.IsSpace(r) || unicode.IsControl(r) {
			return errf(CodeInvalid, "emoji: give one emoji, such as 🚀 (no letters, digits or spaces)")
		}
	}
	return nil
}

// SniffIcon checks an icon image and returns its extension and MIME type.
// PNG, JPEG, WebP, GIF and SVG are accepted.
func SniffIcon(b []byte) (ext, mime string, err error) {
	if len(b) == 0 {
		return "", "", errf(CodeInvalid, "image is empty")
	}
	if len(b) > MaxIconBytes {
		return "", "", errf(CodeTooLarge, "image is %d bytes; the most is %d (32 KB). Use a smaller PNG or an SVG", len(b), MaxIconBytes)
	}
	switch {
	case bytes.HasPrefix(b, []byte("\x89PNG\r\n\x1a\n")):
		return "png", "image/png", nil
	case bytes.HasPrefix(b, []byte{0xFF, 0xD8, 0xFF}):
		return "jpg", "image/jpeg", nil
	case len(b) > 12 && string(b[:4]) == "RIFF" && string(b[8:12]) == "WEBP":
		return "webp", "image/webp", nil
	case bytes.HasPrefix(b, []byte("GIF87a")) || bytes.HasPrefix(b, []byte("GIF89a")):
		return "gif", "image/gif", nil
	}
	t := bytes.TrimSpace(bytes.TrimPrefix(b, []byte("\xEF\xBB\xBF")))
	low := bytes.ToLower(t)
	if (bytes.HasPrefix(low, []byte("<?xml")) || bytes.HasPrefix(low, []byte("<svg")) || bytes.HasPrefix(low, []byte("<!--"))) &&
		bytes.Contains(low, []byte("<svg")) && utf8.Valid(t) {
		if bytes.Contains(low, []byte("<script")) || bytes.Contains(low, []byte("<foreignobject")) {
			return "", "", errf(CodeInvalid, "SVG icons may not contain scripts or foreignObject")
		}
		return "svg", "image/svg+xml", nil
	}
	return "", "", errf(CodeInvalid, "image must be PNG, JPEG, WebP, GIF or SVG")
}

// iconDataURL makes the data: URL the web app shows.
func iconDataURL(b []byte) (string, bool) {
	_, mime, err := SniffIcon(b)
	if err != nil {
		return "", false
	}
	return "data:" + mime + ";base64," + base64.StdEncoding.EncodeToString(b), true
}

// IconIn is one icon change: an emoji, an image, or Clear.
type IconIn struct {
	Emoji string
	Image []byte
	Clear bool
}

// SetProjectIcon sets or clears a project's icon in the data repo (one
// commit: projects.yaml, plus the image file when there is one). The caller
// checks that by may change the project.
func (s *Service) SetProjectIcon(ctx context.Context, project string, in IconIn, by gitstore.Actor) (Project, error) {
	set := 0
	for _, b := range []bool{in.Emoji != "", len(in.Image) > 0, in.Clear} {
		if b {
			set++
		}
	}
	if set != 1 {
		return Project{}, errf(CodeInvalid, "give exactly one of emoji, image or clear")
	}
	var icon, imgPath, ext string
	switch {
	case in.Emoji != "":
		if err := CheckEmoji(in.Emoji); err != nil {
			return Project{}, err
		}
		icon = in.Emoji
	case len(in.Image) > 0:
		var err error
		if ext, _, err = SniffIcon(in.Image); err != nil {
			return Project{}, err
		}
	}
	if err := s.ensure(ctx); err != nil {
		return Project{}, err
	}
	s.mu.Lock()
	p, ok := s.projectLocked(project)
	s.mu.Unlock()
	if !ok {
		return Project{}, errf(CodeNotFound, "no project %s", project)
	}
	if ext != "" {
		icon = iconDir + p.ID + "." + ext
		imgPath = "config/" + icon
	}
	r := s.Writer.Remote
	for try := 0; try < 3; try++ {
		head, err := r.Head(ctx)
		if err != nil {
			return Project{}, err
		}
		old, blob, err := r.ReadFile(ctx, head, "config/projects.yaml")
		if err != nil {
			return Project{}, err
		}
		body, prev, err := setIconYAML(old, p.ID, icon)
		if err != nil {
			return Project{}, err
		}
		files := []gitstore.FileChange{{Path: "config/projects.yaml", Content: body, BaseBlob: blob}}
		if imgPath != "" {
			_, ib, err := r.ReadFile(ctx, head, imgPath)
			if err != nil && !errors.Is(err, gitstore.ErrNotFound) {
				return Project{}, err
			}
			files = append(files, gitstore.FileChange{Path: imgPath, Content: in.Image, BaseBlob: ib})
		}
		// Drop the old image file when it is no longer used.
		if IconIsImage(prev) && "config/"+prev != imgPath && strings.HasPrefix(prev, iconDir+p.ID+".") {
			if _, ob, err := r.ReadFile(ctx, head, "config/"+prev); err == nil {
				files = append(files, gitstore.FileChange{Path: "config/" + prev, Content: nil, BaseBlob: ob})
			}
		}
		what := "cleared"
		switch {
		case in.Emoji != "":
			what = "set to " + in.Emoji
		case imgPath != "":
			what = "set to an image"
		}
		msg := fmt.Sprintf("config: project %s icon %s\n\nDittoSpace-Actor: %s\n", p.ID, what, by.Trailer())
		_, err = r.Commit(ctx, gitstore.CommitRequest{Parent: head, Message: msg,
			AuthorName: "dittoSPACE", AuthorEmail: "config@system.dittospace", Files: files})
		if err == nil {
			s.Reload()
			ps, err := s.Projects(ctx)
			if err != nil {
				return Project{}, err
			}
			for _, x := range ps {
				if x.ID == p.ID {
					return x, nil
				}
			}
			return p, nil
		}
		if !errors.Is(err, gitstore.ErrConflict) {
			return Project{}, err
		}
	}
	return Project{}, errf(CodeBusy, "data repo kept moving; icon not saved, try again")
}

// setIconYAML sets (or, with icon "", removes) the icon key of project id in
// projects.yaml, keeping comments and the order of everything else. It
// returns the new file and the icon it replaced.
func setIconYAML(src []byte, id, icon string) ([]byte, string, error) {
	var doc yaml.Node
	if err := yaml.Unmarshal(src, &doc); err != nil {
		return nil, "", fmt.Errorf("projects.yaml: %w", err)
	}
	if len(doc.Content) == 0 || doc.Content[0].Kind != yaml.MappingNode {
		return nil, "", errors.New("projects.yaml: not a mapping")
	}
	var list *yaml.Node
	root := doc.Content[0]
	for i := 0; i+1 < len(root.Content); i += 2 {
		if root.Content[i].Value == "projects" {
			list = root.Content[i+1]
		}
	}
	if list == nil || list.Kind != yaml.SequenceNode {
		return nil, "", errors.New("projects.yaml: no projects list")
	}
	for _, m := range list.Content {
		if m.Kind != yaml.MappingNode || mapValue(m, "id") != id {
			continue
		}
		prev := mapValue(m, "icon")
		for i := 0; i+1 < len(m.Content); i += 2 {
			if m.Content[i].Value == "icon" {
				m.Content = append(m.Content[:i], m.Content[i+2:]...)
				break
			}
		}
		if icon != "" {
			m.Content = append(m.Content,
				&yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: "icon"},
				&yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: icon})
		}
		var out bytes.Buffer
		enc := yaml.NewEncoder(&out)
		enc.SetIndent(2)
		if err := enc.Encode(&doc); err != nil {
			return nil, "", err
		}
		// yaml.v3 writes emoji as \U escapes; put the characters back so the
		// file reads well on GitHub (still valid inside double quotes).
		b := unescapeU.ReplaceAllFunc(out.Bytes(), func(m []byte) []byte {
			n, err := strconv.ParseUint(string(m[2:]), 16, 32)
			if err != nil || !utf8.ValidRune(rune(n)) {
				return m
			}
			return []byte(string(rune(n)))
		})
		if _, err := ParseProjects(b); err != nil {
			return nil, "", err
		}
		return b, prev, nil
	}
	return nil, "", errf(CodeNotFound, "project %s is not in projects.yaml", id)
}

func mapValue(m *yaml.Node, key string) string {
	for i := 0; i+1 < len(m.Content); i += 2 {
		if m.Content[i].Value == key {
			return m.Content[i+1].Value
		}
	}
	return ""
}
