package codex

import (
	"bufio"
	"errors"
	"os"
	"path/filepath"
	"strings"
)

// ProjectDir finds the folder of a Codex project for a new thread. name is
// an absolute folder, or a project's name: the last element of a folder
// listed as [projects."<folder>"] in Codex's config.toml (the folders the
// owner trusted in Codex), compared without case.
func ProjectDir(configPath, name string) (string, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return "", errors.New("codex: no project named")
	}
	if filepath.IsAbs(name) || strings.Contains(name, `:\`) {
		if st, err := os.Stat(name); err == nil && st.IsDir() {
			return name, nil
		}
		return "", errors.New("codex: no folder " + name)
	}
	f, err := os.Open(configPath)
	if err != nil {
		return "", err
	}
	defer f.Close()
	var found []string
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		rest, ok := strings.CutPrefix(line, "[projects.")
		if !ok || !strings.HasSuffix(rest, "]") {
			continue
		}
		dir := unquoteTOMLKey(strings.TrimSuffix(rest, "]"))
		base := filepath.Base(strings.ReplaceAll(dir, `\`, "/"))
		if strings.EqualFold(base, name) {
			found = append(found, dir)
		}
	}
	switch len(found) {
	case 0:
		return "", errors.New("codex: no project " + name + " in Codex (open the folder in Codex once)")
	case 1:
		return found[0], nil
	}
	return "", errors.New("codex: more than one Codex project is called " + name)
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
