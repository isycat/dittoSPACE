// Package update keeps the companion up to date by itself: it reads a
// signed release manifest, downloads the build for this OS, checks its
// hash, swaps the running executable and hands over to the new one.
//
// Releases come from the dittoSPACE server the companion is paired with
// (<backend>/companion/update/latest.json), signed with the server's update
// key, whose public half the companion pins from /companion/config the
// first time it sees it. Nothing about a deployment is built in.
//
// Windows locks a running exe against writes, not renames: Swap renames
// the running exe aside (exe.prev, kept as the one rollback copy) and puts
// the new one in its place, so an update never fails on the lock.
package update

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// Build is this binary's build number (unix seconds of the release), set
// with -ldflags "-X …/update.Build=…"; empty for a dev build.
var Build string

// PinnedPublicKey is an optional build-time base64 Ed25519 public key set via
// -ldflags "-X …/update.PinnedPublicKey=…". When non-empty it overrides TOFU
// key pinning from /companion/config.
var PinnedPublicKey string

// FeedPath is the manifest's path on the backend; its signature is at
// FeedPath + ".sig".
const FeedPath = "/companion/update/latest.json"

// Manifest describes one release. It is signed as raw bytes, so the JSON
// layout doesn't matter to verification.
type Manifest struct {
	Version string `json:"version"`
	Build   int64  `json:"build"`
	// Assets is a hash of the app integration files built into this
	// release (plugin, prompts, rules); see connect.AssetsHash.
	Assets string          `json:"assets"`
	Files  map[string]File `json:"files"` // "windows-amd64", "linux-amd64"
}

// File is one platform's binary.
type File struct {
	URL    string `json:"url"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

// Platform is this binary's key in Manifest.Files.
func Platform() string { return runtime.GOOS + "-" + runtime.GOARCH }

// CurrentBuild is Build as a number (0 for a dev build).
func CurrentBuild() int64 {
	n, _ := strconv.ParseInt(Build, 10, 64)
	return n
}

// ErrNoUpdate means the feed has nothing newer for this OS.
var ErrNoUpdate = errors.New("no newer release")

// Client checks and fetches releases.
type Client struct {
	HTTP *http.Client
	Feed string
	Key  ed25519.PublicKey
}

// New returns a Client for the backend's feed and the pinned key.
func New(backend, publicKey string) (*Client, error) {
	if backend == "" || publicKey == "" {
		return nil, errors.New("no update key from the server yet")
	}
	k, err := base64.StdEncoding.DecodeString(strings.TrimSpace(publicKey))
	if err != nil || len(k) != ed25519.PublicKeySize {
		return nil, errors.New("bad update public key")
	}
	return &Client{HTTP: &http.Client{Timeout: 5 * time.Minute}, Feed: strings.TrimRight(backend, "/") + FeedPath, Key: k}, nil
}

func (c *Client) get(ctx context.Context, url string, max int64) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("GET %s: %s", url, resp.Status)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, max+1))
	if err != nil {
		return nil, err
	}
	if int64(len(b)) > max {
		return nil, fmt.Errorf("GET %s: too large", url)
	}
	return b, nil
}

// Check fetches and verifies the manifest. It returns ErrNoUpdate when
// the release is not newer than build or has no file for this OS.
func (c *Client) Check(ctx context.Context, build int64) (Manifest, error) {
	var m Manifest
	raw, err := c.get(ctx, c.Feed, 1<<20)
	if err != nil {
		return m, err
	}
	sig, err := c.get(ctx, c.Feed+".sig", 4096)
	if err != nil {
		return m, err
	}
	if err := Verify(c.Key, raw, sig); err != nil {
		return m, err
	}
	if err := json.Unmarshal(raw, &m); err != nil {
		return m, err
	}
	if m.Build <= build {
		return m, ErrNoUpdate
	}
	if _, ok := m.Files[Platform()]; !ok {
		return m, ErrNoUpdate
	}
	return m, nil
}

// Verify checks a base64 ed25519 signature over raw.
func Verify(key ed25519.PublicKey, raw, sig []byte) error {
	s, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(sig)))
	if err != nil || !ed25519.Verify(key, raw, s) {
		return errors.New("release signature does not match")
	}
	return nil
}

// Download fetches this OS's binary into a temp file beside exe and checks
// its size and hash. It returns the temp file's path.
func (c *Client) Download(ctx context.Context, m Manifest, exe string) (string, error) {
	f := m.Files[Platform()]
	if f.Size <= 0 || f.Size > 200<<20 || len(f.SHA256) != 64 {
		return "", errors.New("release file entry is incomplete")
	}
	u, err := url.Parse(c.Feed)
	if err != nil {
		return "", err
	}
	fu, err := u.Parse(f.URL) // file URLs are paths on the same server
	if err != nil || fu.Host != u.Host || fu.Scheme != u.Scheme {
		return "", errors.New("release file is not on the update server")
	}
	b, err := c.get(ctx, fu.String(), f.Size)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(b)
	if int64(len(b)) != f.Size || !strings.EqualFold(hex.EncodeToString(sum[:]), f.SHA256) {
		return "", errors.New("downloaded file does not match the signed release")
	}
	tmp := exe + ".new"
	if err := os.WriteFile(tmp, b, 0o755); err != nil {
		return "", err
	}
	return tmp, nil
}

// Swap puts newFile in place of exe. The exe (running or not) is renamed
// to exe + ".prev" first, replacing the previous rollback copy: Windows
// allows renaming a running exe, not writing it.
func Swap(exe, newFile string) error {
	old := exe + ".prev"
	if err := os.Remove(old); err != nil && !os.IsNotExist(err) {
		// The previous copy is still running (two updates in a row before
		// a restart): move it out of the way under another name.
		_ = os.Rename(old, fmt.Sprintf("%s.%d.old", exe, time.Now().UnixNano()))
	}
	if _, err := os.Stat(exe); os.IsNotExist(err) {
		return os.Rename(newFile, exe)
	}
	if err := os.Rename(exe, old); err != nil {
		return err
	}
	if err := os.Rename(newFile, exe); err != nil {
		_ = os.Rename(old, exe) // put it back
		return err
	}
	return nil
}

// Cleanup removes what an earlier update left beside exe, keeping the one
// rollback copy (exe.prev).
func Cleanup(exe string) {
	_ = os.Remove(exe + ".new")
	_ = os.Remove(exe + ".old") // older versions' name
	if m, _ := filepath.Glob(exe + ".*.old"); m != nil {
		for _, p := range m {
			_ = os.Remove(p)
		}
	}
}

// Install copies src to dst through dst.new and Swap, so it works while
// dst is running.
func Install(src, dst string) error {
	b, err := os.ReadFile(src)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	tmp := dst + ".new"
	if err := os.WriteFile(tmp, b, 0o755); err != nil {
		return err
	}
	return Swap(dst, tmp)
}
