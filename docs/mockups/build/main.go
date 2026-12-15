// Command build assembles the dittoSPACE HTML mockups.
//
// Every output file is the whole app: all screens, CSS, JS, the Roboto Flex
// font and the Material Symbols sprite are inlined, so each file opens on its
// own (Claude's file viewer loads no sibling files). Files differ only in the
// screen they start on.
//
// Edit src/body.html (markup of every screen), src/screens.css, tokens.css,
// app.css or app.js, then run from docs/mockups:
//
//	go run ./build
package main

import (
	"encoding/json"
	"fmt"
	"html"
	"os"
	"path/filepath"
	"strings"
)

type screen struct {
	ID    string `json:"id"`
	Title string `json:"title"`
}

func read(name string) string {
	b, err := os.ReadFile(name)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	return string(b)
}

func main() {
	var screens []screen
	if err := json.Unmarshal([]byte(read("src/screens.json")), &screens); err != nil {
		fmt.Fprintln(os.Stderr, "src/screens.json:", err)
		os.Exit(1)
	}
	css := strings.Join([]string{read("src/font.css"), read("tokens.css"), read("app.css"), read("src/screens.css")}, "\n")
	head, body, js := read("src/head.html"), read("src/body.html"), read("app.js")
	for _, s := range screens {
		var b strings.Builder
		b.WriteString("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
		b.WriteString("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">\n")
		fmt.Fprintf(&b, "<title>%s · dittoSPACE</title>\n", html.EscapeString(s.Title))
		b.WriteString(head)
		b.WriteString("<style>\n" + css + "\n</style>\n</head>\n")
		fmt.Fprintf(&b, "<body data-start=\"%s\">\n", html.EscapeString(s.ID))
		b.WriteString(body)
		b.WriteString("<div class=\"snack\" id=\"snack\" role=\"status\"></div>\n<script>\n" + js + "\n</script>\n</body>\n</html>\n")
		out := filepath.Join(".", s.ID+".html")
		if err := os.WriteFile(out, []byte(b.String()), 0o644); err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
		fmt.Printf("%-12s %7d bytes\n", out, b.Len())
	}
}
