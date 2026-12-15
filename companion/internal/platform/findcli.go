package platform

import (
	"os"
	"path/filepath"
	"sort"
	"strings"
)

// lookupCLI returns the first existing candidate for name, or "". It is
// pure apart from reading the file system, so each OS's list is tested on
// any OS (findcli_test.go).
func lookupCLI(goos, name string, env func(string) string, home, path string) string {
	for _, c := range cliCandidates(goos, name, env, home, path) {
		if isFile(c) {
			return c
		}
	}
	return ""
}

func isFile(p string) bool {
	// Lstat: a Windows App Execution Alias is a reparse point that Stat
	// can't follow, but it runs fine.
	st, err := os.Lstat(p)
	return err == nil && !st.IsDir()
}

// cliCandidates lists where name may be installed, most likely first:
// PATH, then the places each install method puts it (native installers,
// npm/bun/volta/nvm globals, Homebrew, Cargo, snap, flatpak, winget,
// scoop, the Microsoft Store alias, /usr/local, /opt). The tray is often
// started without the user's shell PATH, which is why these matter.
func cliCandidates(goos, name string, env func(string) string, home, path string) []string {
	sep, exts := ":", []string{""}
	join := filepath.Join
	if goos == "windows" {
		sep, exts = ";", []string{".exe", ".cmd", ".bat"}
	}
	var dirs []string
	add := func(d ...string) {
		for _, x := range d {
			if x != "" {
				dirs = append(dirs, x)
			}
		}
	}
	add(strings.Split(path, sep)...)
	if p := env("NPM_CONFIG_PREFIX"); p != "" {
		if goos == "windows" {
			add(p)
		} else {
			add(join(p, "bin"))
		}
	}
	switch goos {
	case "windows":
		la, ad := env("LOCALAPPDATA"), env("APPDATA")
		pf, pf86 := env("ProgramFiles"), env("ProgramFiles(x86)")
		scoop := env("SCOOP")
		if scoop == "" && home != "" {
			scoop = join(home, "scoop")
		}
		add(join(home, ".local", "bin"), // Claude Code native installer
			join(ad, "npm"), // npm global (default prefix)
			env("NVM_SYMLINK"), join(la, "Volta", "bin"), join(home, ".bun", "bin"),
			join(la, "Microsoft", "WinGet", "Links"),
			join(scoop, "shims"),
			join(home, ".cargo", "bin"),
			join(la, "Programs", name), join(la, "Programs", name, "bin"),
			join(pf, name), join(pf, name, "bin"), join(pf86, name),
			join(la, "Microsoft", "WindowsApps")) // Store app execution aliases
	default: // linux, darwin, *bsd
		add(join(home, ".local", "bin"), join(home, "bin"),
			join(home, ".claude", "local"), // older Claude Code local installs
			join(home, ".npm-global", "bin"), join(home, ".bun", "bin"), join(home, ".volta", "bin"),
			join(home, ".cargo", "bin"))
		add(nvmBins(join(home, ".nvm", "versions", "node"))...)
		add("/usr/local/bin", "/opt/homebrew/bin", "/home/linuxbrew/.linuxbrew/bin",
			join(home, ".linuxbrew", "bin"), "/usr/bin",
			"/snap/bin", join(home, ".local", "share", "flatpak", "exports", "bin"),
			"/var/lib/flatpak/exports/bin",
			join("/opt", name), join("/opt", name, "bin"))
	}
	var out []string
	seen := map[string]bool{}
	for _, d := range dirs {
		if d == "" || d == "." || (home == "" && !filepath.IsAbs(d)) {
			continue
		}
		for _, e := range exts {
			c := join(d, name+e)
			if k := strings.ToLower(c); !seen[k] {
				seen[k] = true
				out = append(out, c)
			}
		}
	}
	return out
}

// nvmBins lists ~/.nvm/versions/node/*/bin, newest version first.
func nvmBins(root string) []string {
	ents, err := os.ReadDir(root)
	if err != nil {
		return nil
	}
	var vs []string
	for _, e := range ents {
		if e.IsDir() {
			vs = append(vs, e.Name())
		}
	}
	sort.Slice(vs, func(i, j int) bool { return versionLess(vs[j], vs[i]) })
	var out []string
	for _, v := range vs {
		out = append(out, filepath.Join(root, v, "bin"))
	}
	return out
}

// versionLess compares "v20.11.1"-style versions numerically.
func versionLess(a, b string) bool {
	pa, pb := strings.Split(strings.TrimPrefix(a, "v"), "."), strings.Split(strings.TrimPrefix(b, "v"), ".")
	for i := 0; i < len(pa) && i < len(pb); i++ {
		na, nb := atoi(pa[i]), atoi(pb[i])
		if na != nb {
			return na < nb
		}
	}
	return len(pa) < len(pb)
}

func atoi(s string) int {
	n := 0
	for _, c := range s {
		if c < '0' || c > '9' {
			break
		}
		n = n*10 + int(c-'0')
	}
	return n
}
