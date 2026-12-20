package codex

import (
	"bufio"
	"errors"
	"os"
	"path/filepath"
	"strings"
)

// ProjectDir finds the folder of a Codex project for a new thread. name is
// either an exact path or the last path element of a folder explicitly listed
// as [projects."<folder>"] in Codex's config.toml (the folders the owner
// trusted in Codex), compared without case. Arbitrary paths not present in
// config.toml (or explicitly marked trust_level = "untrusted") are refused.
func ProjectDir(configPath, name string) (string, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return "", errors.New("codex: no project named")
	}
	f, err := os.Open(configPath)
	if err != nil {
		return "", err
	}
	defer f.Close()

	type entry struct {
		dir       string
		untrusted bool
	}
	var entries []entry
	cur := -1
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if strings.HasPrefix(line, "[") {
			cur = -1
			rest, ok := strings.CutPrefix(line, "[projects.")
			if !ok || !strings.HasSuffix(rest, "]") {
				continue
			}
			dir := unquoteTOMLKey(strings.TrimSuffix(rest, "]"))
			if dir != "" {
				entries = append(entries, entry{dir: dir})
				cur = len(entries) - 1
			}
			continue
		}
		if cur >= 0 {
			if k, v, ok := strings.Cut(line, "="); ok && strings.TrimSpace(k) == "trust_level" {
				val := strings.TrimSpace(strings.SplitN(v, "#", 2)[0])
				if strings.EqualFold(unquoteTOMLKey(val), "untrusted") {
					entries[cur].untrusted = true
				}
			}
		}
	}

	isPath := filepath.IsAbs(name) || strings.Contains(name, `:\`) || strings.Contains(name, `:/`) || strings.ContainsAny(name, `/\`)
	wantNorm := normalizeProjectPath(name)

	var found []string
	for _, e := range entries {
		if e.untrusted {
			continue
		}
		if isPath {
			if strings.EqualFold(normalizeProjectPath(e.dir), wantNorm) {
				found = append(found, e.dir)
			}
		} else {
			base := filepath.Base(strings.ReplaceAll(e.dir, `\`, "/"))
			if strings.EqualFold(base, name) {
				found = append(found, e.dir)
			}
		}
	}
	switch len(found) {
	case 0:
		return "", errors.New("codex: no trusted project " + name + " in Codex (open and trust the folder in Codex once)")
	case 1:
		return found[0], nil
	}
	return "", errors.New("codex: more than one Codex project is called " + name)
}

func normalizeProjectPath(p string) string {
	s := strings.ReplaceAll(strings.TrimSpace(p), `\`, "/")
	for strings.HasSuffix(s, "/") && len(s) > 1 && !(len(s) == 3 && s[1] == ':') {
		s = strings.TrimSuffix(s, "/")
	}
	return s
}

// unquoteTOMLKey reads a "basic" or 'literal' TOML key.
func unquoteTOMLKey(k string) string {
	k = strings.TrimSpace(k)
	if len(k) >= 2 && k[0] == '\'' && k[len(k)-1] == '\'' {
		return k[1 : len(k)-1]
	}
	if len(k) >= 2 && k[0] == '"' && k[len(k)-1] == '"' {
		r := strings.NewReplacer(`\\`, `\`, `\"`, `"`)
		return r.Replace(k[1 : len(k)-1])
	}
	return k
}
