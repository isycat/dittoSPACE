package wiki

import (
	"bytes"
	"regexp"
	"strings"
	"unicode"

	"github.com/microcosm-cc/bluemonday"
	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	"github.com/yuin/goldmark/parser"
	"github.com/yuin/goldmark/text"
	"github.com/yuin/goldmark/util"
)

// Markdown is rendered on the server with goldmark (MIT) plus its GitHub
// Flavored Markdown extension, then cleaned with bluemonday (BSD-3). Raw HTML
// in a page is never passed through: goldmark drops it (no WithUnsafe) and
// bluemonday strips anything else.

// Resolver turns wiki and item references into links while rendering.
type Resolver struct {
	Space string
	// Page says whether a page exists (for the "missing page" style).
	Page func(space, path string) bool
	// Item gives the project of an item id ("CAD-142" → "examplecad").
	Item func(id string) (project string, ok bool)
}

// Heading is one table-of-contents entry.
type Heading struct {
	Level int    `json:"level"`
	Text  string `json:"text"`
	ID    string `json:"id"`
}

// PageURL is the web app's address of a page.
func PageURL(space, path string) string {
	u := "/wiki/" + space
	if path != "" {
		u += "/" + path
	}
	return u
}

// ParseRef reads a [[...]] target relative to space: "a/b", "space:a/b",
// "space:" (that space's home). Returns ok=false for a bad path.
func ParseRef(space, ref string) (string, string, bool) {
	ref = strings.TrimSpace(ref)
	if s, p, ok := strings.Cut(ref, ":"); ok && !strings.Contains(s, "/") {
		space, ref = strings.ToLower(strings.TrimSpace(s)), p
		if space == "shared" {
			space = SharedSpace
		}
	}
	if i := strings.IndexByte(ref, '#'); i >= 0 {
		ref = ref[:i]
	}
	p, err := CleanPath(ref)
	if err != nil || space == "" {
		return "", "", false
	}
	return space, p, true
}

// --- [[wiki links]] ---

var kindWikiLink = ast.NewNodeKind("WikiLink")

type wikiLinkParser struct{ r *Resolver }

func (p *wikiLinkParser) Trigger() []byte { return []byte{'['} }

func (p *wikiLinkParser) Parse(parent ast.Node, block text.Reader, pc parser.Context) ast.Node {
	line, _ := block.PeekLine()
	if !bytes.HasPrefix(line, []byte("[[")) {
		return nil
	}
	end := bytes.Index(line, []byte("]]"))
	if end < 3 {
		return nil
	}
	inner := string(line[2:end])
	if strings.ContainsAny(inner, "[]\n") {
		return nil
	}
	target, label, _ := strings.Cut(inner, "|")
	space, path, ok := ParseRef(p.r.Space, target)
	if !ok {
		return nil
	}
	block.Advance(end + 2)
	if label = strings.TrimSpace(label); label == "" {
		label = strings.TrimSpace(target)
	}
	link := ast.NewLink()
	dest := PageURL(space, path)
	if _, frag, ok := strings.Cut(target, "#"); ok && frag != "" {
		dest += "#" + Slug(frag)
	}
	link.Destination = []byte(dest)
	cls := "wikilink"
	if p.r.Page != nil && !p.r.Page(space, path) {
		cls += " missing"
	}
	link.SetAttributeString("class", []byte(cls))
	link.AppendChild(link, ast.NewString([]byte(label)))
	return link
}

// --- item ids (CAD-142) and @mentions ---

var itemRe = regexp.MustCompile(`^[A-Z][A-Z0-9]{0,11}-[0-9]{1,6}\b`)
var mentionRe = regexp.MustCompile(`^@[a-z0-9][a-z0-9_-]{0,39}`)

type refParser struct{ r *Resolver }

// goldmark only tries inline parsers at punctuation, at spaces and at the
// start of a line, so this triggers on those (like its linkify extension):
// a leading space or bracket is kept as text and the reference after it
// becomes the node.
func (p *refParser) Trigger() []byte { return []byte{' ', '(', '@'} }

func (p *refParser) Parse(parent ast.Node, block text.Reader, pc parser.Context) ast.Node {
	if pc.IsInLinkLabel() {
		return nil
	}
	line, seg := block.PeekLine()
	if len(line) == 0 {
		return nil
	}
	lead := 0
	if line[0] == ' ' || line[0] == '(' || line[0] == '\t' {
		lead = 1
	} else if line[0] == '@' {
		if prev := block.PrecendingCharacter(); unicode.IsLetter(prev) || unicode.IsDigit(prev) || strings.ContainsRune("-/#_.", prev) {
			return nil
		}
	}
	rest := line[lead:]
	var node ast.Node
	var n int
	if m := mentionRe.Find(rest); m != nil {
		// An <em class="mention"> (the web app's CSS styles it as a chip, not italics).
		e := ast.NewEmphasis(1)
		e.SetAttributeString("class", []byte("mention"))
		e.SetAttributeString("data-mention", m[1:])
		e.AppendChild(e, ast.NewString(m))
		node, n = e, len(m)
	} else if m := itemRe.Find(rest); m != nil && p.r.Item != nil {
		project, ok := p.r.Item(string(m))
		if !ok {
			return nil
		}
		link := ast.NewLink()
		link.Destination = []byte("/p/" + project + "/items/" + string(m))
		link.SetAttributeString("class", []byte("itemref"))
		link.AppendChild(link, ast.NewString(m))
		node, n = link, len(m)
	} else {
		return nil
	}
	if lead > 0 {
		ast.MergeOrAppendTextSegment(parent, seg.WithStop(seg.Start+lead))
	}
	block.Advance(lead + n)
	return node
}

// headingIDs collects the table of contents after goldmark gave headings ids.
type tocCollector struct{ out *[]Heading }

func (t tocCollector) Transform(doc *ast.Document, reader text.Reader, pc parser.Context) {
	_ = ast.Walk(doc, func(n ast.Node, entering bool) (ast.WalkStatus, error) {
		if !entering {
			return ast.WalkContinue, nil
		}
		h, ok := n.(*ast.Heading)
		if !ok || h.Level > 3 {
			return ast.WalkContinue, nil
		}
		id, _ := h.AttributeString("id")
		idb, _ := id.([]byte)
		*t.out = append(*t.out, Heading{Level: h.Level, Text: plainText(h, reader.Source()), ID: string(idb)})
		return ast.WalkSkipChildren, nil
	})
}

func plainText(n ast.Node, src []byte) string {
	var b strings.Builder
	_ = ast.Walk(n, func(c ast.Node, entering bool) (ast.WalkStatus, error) {
		if !entering {
			return ast.WalkContinue, nil
		}
		switch t := c.(type) {
		case *ast.Text:
			b.Write(t.Segment.Value(src))
		case *ast.String:
			b.Write(t.Value)
		}
		return ast.WalkContinue, nil
	})
	return b.String()
}

var policy = func() *bluemonday.Policy {
	p := bluemonday.UGCPolicy()
	p.AllowAttrs("class").Matching(regexp.MustCompile(`^[a-z0-9 _-]{1,60}$`)).Globally()
	p.AllowAttrs("data-mention").Matching(regexp.MustCompile(`^[a-z0-9_-]{1,40}$`)).OnElements("em")
	p.AllowAttrs("type").Matching(regexp.MustCompile(`^checkbox$`)).OnElements("input")
	p.AllowAttrs("checked", "disabled").OnElements("input")
	p.AllowAttrs("align").Matching(regexp.MustCompile(`^(left|right|center)$`)).OnElements("td", "th")
	p.RequireNoReferrerOnLinks(true)
	return p
}()

// Render turns page markdown into safe HTML and its table of contents.
func Render(md string, r *Resolver) (string, []Heading) {
	if r == nil {
		r = &Resolver{}
	}
	var toc []Heading
	g := goldmark.New(
		goldmark.WithExtensions(extension.GFM, extension.Footnote),
		goldmark.WithParserOptions(
			parser.WithAutoHeadingID(),
			parser.WithAttribute(),
			parser.WithInlineParsers(
				util.Prioritized(&wikiLinkParser{r}, 150), // before the link parser (200)
				util.Prioritized(&refParser{r}, 900),
			),
			parser.WithASTTransformers(util.Prioritized(tocCollector{&toc}, 1000)),
		),
	)
	var buf bytes.Buffer
	if err := g.Convert([]byte(md), &buf); err != nil {
		return "<p>" + bluemonday.StrictPolicy().Sanitize(md) + "</p>", nil
	}
	return policy.Sanitize(buf.String()), toc
}

// linkTargets lists the pages a body links to with [[...]] (for backlinks).
var wikiLinkRe = regexp.MustCompile(`\[\[([^\[\]\n|]+)(?:\|[^\[\]\n]*)?\]\]`)

func linkTargets(space, body string) []string {
	var out []string
	seen := map[string]bool{}
	for _, m := range wikiLinkRe.FindAllStringSubmatch(body, -1) {
		s, p, ok := ParseRef(space, m[1])
		if !ok {
			continue
		}
		k := s + "/" + p
		if !seen[k] {
			seen[k] = true
			out = append(out, k)
		}
	}
	return out
}

var mentionAnyRe = regexp.MustCompile(`(?:^|[^\w@./-])@([a-z0-9][a-z0-9_-]{0,39})`)

// Mentions lists the @ids in a text.
func Mentions(s string) []string {
	var out []string
	seen := map[string]bool{}
	for _, m := range mentionAnyRe.FindAllStringSubmatch(s, -1) {
		if !seen[m[1]] {
			seen[m[1]] = true
			out = append(out, m[1])
		}
	}
	return out
}
