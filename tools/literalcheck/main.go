// Command literalcheck fails if the code repo contains a value that belongs to
// one deployment (spec §0: "nothing owner-specific is hard-coded"). Such
// values live in deploy.yaml, the data repo or per-device settings.
//
// The values themselves can't appear here, so banned.txt lists their SHA-256
// hashes, one per line ("# comment" lines allowed). Each line of each tracked
// file is split into words two ways: on every non-alphanumeric character
// ("owner"), and keeping dots and dashes ("example.web.app",
// "eu-region-1"). Every word is lowercased and hashed.
//
// docs/ is skipped: the spec uses this deployment's values as examples. The
// code repo's own module path (from go.mod files) is allowed, since it names
// the code, not a deployment.
//
// Add a value:   printf '%s' 'value' | sha256sum   and append the hash.
// Check a deploy.yaml locally (every value in it):
//
//	cd tools/literalcheck && go run . -deploy ~/.dittospace/deploy.yaml
//
// Usage: cd tools/literalcheck && go run .   (scans the whole repo)
package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
)

//go:embed banned.txt
var bannedTxt string

var (
	splitAlnum = regexp.MustCompile(`[^a-z0-9]+`)
	splitHost  = regexp.MustCompile(`[^a-z0-9.@-]+`)
	modLine    = regexp.MustCompile(`(?m)^module\s+(\S+)`)
)

func hash(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

func main() {
	deploy := flag.String("deploy", "", "also ban every value in this deploy.yaml (flat key: value lines)")
	flag.Parse()
	banned := map[string]bool{}
	for _, l := range strings.Split(bannedTxt, "\n") {
		if l = strings.TrimSpace(l); l != "" && !strings.HasPrefix(l, "#") {
			banned[strings.Fields(l)[0]] = true
		}
	}
	if *deploy != "" {
		b, err := os.ReadFile(*deploy)
		if err != nil {
			fail(err)
		}
		for _, l := range strings.Split(string(b), "\n") {
			if k, v, ok := strings.Cut(l, ":"); ok && !strings.HasPrefix(strings.TrimSpace(k), "#") {
				v = strings.Trim(strings.TrimSpace(v), `"'`)
				if len(v) >= 6 { // short values (true, 50, 1Gi) are too common to ban
					banned[hash(strings.ToLower(v))] = true
				}
			}
		}
	}
	if top, err := exec.Command("git", "rev-parse", "--show-toplevel").Output(); err == nil {
		_ = os.Chdir(strings.TrimSpace(string(top)))
	}
	files, err := tracked()
	if err != nil {
		fail(err)
	}
	allow := modulePrefixes(files)
	var hits []string
	for _, f := range files {
		if strings.HasPrefix(f, "docs/") || f == "tools/literalcheck/banned.txt" {
			continue
		}
		b, err := os.ReadFile(f)
		if err != nil || bytes.IndexByte(b, 0) >= 0 {
			continue // deleted in the worktree, or binary
		}
		sc := bufio.NewScanner(bytes.NewReader(b))
		sc.Buffer(make([]byte, 1<<20), 1<<20)
		for n := 1; sc.Scan(); n++ {
			line := sc.Text()
			for _, a := range allow {
				line = strings.ReplaceAll(line, a, "")
			}
			line = strings.ToLower(line)
			if word := find(line, banned); word != "" {
				hits = append(hits, fmt.Sprintf("%s:%d: deployment value %q", f, n, word))
			}
		}
	}
	if len(hits) > 0 {
		sort.Strings(hits)
		fmt.Fprintln(os.Stderr, strings.Join(hits, "\n"))
		fmt.Fprintf(os.Stderr, "\n%d line(s) hold deployment-specific values. Move them to deploy.yaml, the data repo or device settings (spec §0).\n", len(hits))
		os.Exit(1)
	}
	fmt.Printf("literalcheck: %d files clean\n", len(files))
}

func find(line string, banned map[string]bool) string {
	for _, re := range []*regexp.Regexp{splitAlnum, splitHost} {
		for _, w := range re.Split(line, -1) {
			w = strings.Trim(w, ".-@")
			if w != "" && banned[hash(w)] {
				return w
			}
		}
	}
	return ""
}

// tracked lists the files git tracks (plus untracked, not ignored ones), so
// build output and node_modules are never scanned.
func tracked() ([]string, error) {
	out, err := exec.Command("git", "ls-files", "--cached", "--others", "--exclude-standard").Output()
	if err != nil {
		return nil, fmt.Errorf("git ls-files: %w", err)
	}
	var fs []string
	for _, f := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		if f != "" {
			fs = append(fs, filepath.ToSlash(f))
		}
	}
	return fs, nil
}

// modulePrefixes returns "host/owner/repo" of every go.mod module path.
func modulePrefixes(files []string) []string {
	seen := map[string]bool{}
	var out []string
	for _, f := range files {
		if filepath.Base(f) != "go.mod" {
			continue
		}
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		m := modLine.FindSubmatch(b)
		if m == nil {
			continue
		}
		parts := strings.Split(string(m[1]), "/")
		if len(parts) < 3 || !strings.Contains(parts[0], ".") {
			continue
		}
		p := strings.Join(parts[:3], "/")
		if !seen[p] {
			seen[p] = true
			out = append(out, p)
		}
	}
	sort.Slice(out, func(i, j int) bool { return len(out[i]) > len(out[j]) })
	return out
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "literalcheck:", err)
	os.Exit(2)
}
