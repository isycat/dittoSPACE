package platform

import (
	"errors"
	"fmt"
	"net/url"
	"path/filepath"
	"strings"
)

// blockedOpenExts are file extensions that Desktop.Open must never hand to
// ShellExecute / xdg-open / open as local files, since doing so executes code
// instead of opening a viewer or editor.
var blockedOpenExts = map[string]bool{
	".exe": true, ".bat": true, ".cmd": true, ".com": true, ".msi": true,
	".ps1": true, ".psm1": true, ".vbs": true, ".vbe": true, ".js": true,
	".jse": true, ".wsf": true, ".wsh": true, ".hta": true, ".scr": true,
	".pif": true, ".lnk": true, ".reg": true, ".cpl": true, ".msc": true,
	".jar": true, ".sh": true, ".bash": true, ".zsh": true, ".command": true,
	".app": true, ".desktop": true,
}

// ValidateWebURL allows only https:// URLs and loopback http:// URLs, with no
// control characters or userinfo.
func ValidateWebURL(raw string) error {
	raw = strings.TrimSpace(raw)
	if raw == "" || strings.ContainsAny(raw, "\r\n\x00") {
		return errors.New("platform: invalid URL")
	}
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" || u.User != nil {
		return fmt.Errorf("platform: invalid URL %q", raw)
	}
	host := u.Hostname()
	local := host == "localhost" || host == "127.0.0.1" || host == "::1"
	if u.Scheme == "https" || (u.Scheme == "http" && local) {
		return nil
	}
	return fmt.Errorf("platform: refusing to open non-https URL scheme %q", u.Scheme)
}

// ValidateOpenTarget checks any target handed to Desktop.Open (ShellExecute,
// xdg-open, open). URLs must pass ValidateWebURL; local paths must be
// non-UNC absolute paths and must not carry an executable extension.
func ValidateOpenTarget(target string) error {
	target = strings.TrimSpace(target)
	if target == "" || strings.ContainsAny(target, "\r\n\x00") {
		return errors.New("platform: empty or invalid open target")
	}
	// Reject UNC / network share paths (\\host\share or //host/share).
	if strings.HasPrefix(target, `\\`) || strings.HasPrefix(target, "//") {
		return errors.New("platform: refusing to open network share path")
	}
	// Any URI scheme (excluding Windows drive letters like C:\ or C:/).
	if hasURIScheme(target) {
		return ValidateWebURL(target)
	}
	// Local file or folder path (e.g. logs folder, companion.yaml).
	if !isAbsPath(target) {
		return fmt.Errorf("platform: refusing to open relative path %q", target)
	}
	if blockedOpenExts[strings.ToLower(filepath.Ext(target))] {
		return fmt.Errorf("platform: refusing to open executable path %q", target)
	}
	return nil
}

func hasURIScheme(s string) bool {
	i := strings.IndexByte(s, ':')
	if i <= 0 {
		return false
	}
	// Single ASCII letter followed by :\ or :/ is a Windows drive path, not a URI scheme.
	if i == 1 && ((s[0] >= 'a' && s[0] <= 'z') || (s[0] >= 'A' && s[0] <= 'Z')) {
		if len(s) >= 3 && (s[2] == '\\' || s[2] == '/') {
			return false
		}
	}
	for j := 0; j < i; j++ {
		c := s[j]
		ok := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
			(j > 0 && ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.'))
		if !ok {
			return false
		}
	}
	return true
}

func isAbsPath(p string) bool {
	if filepath.IsAbs(p) {
		return true
	}
	// Accept Windows drive paths even when validating on Linux (and vice versa in unit tests).
	if len(p) >= 3 && ((p[0] >= 'a' && p[0] <= 'z') || (p[0] >= 'A' && p[0] <= 'Z')) &&
		p[1] == ':' && (p[2] == '\\' || p[2] == '/') {
		return true
	}
	return strings.HasPrefix(p, "/")
}
