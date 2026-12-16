package gitstore

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

// LocalRepo is a Remote backed by a local bare git repository, driven with
// git plumbing. The branch moves with `git update-ref <ref> <new> <old>`,
// which fails when the ref is no longer <old>: the same non-force
// compare-and-swap the GitHub ref update gives. Used by tests and proofs.
type LocalRepo struct {
	Dir    string // bare repo
	Branch string // "main"
}

func (r *LocalRepo) ref() string { return "refs/heads/" + r.Branch }

func (r *LocalRepo) git(ctx context.Context, env []string, stdin []byte, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, "git", append([]string{"--git-dir", r.Dir}, args...)...)
	cmd.Env = append(os.Environ(), env...)
	if stdin != nil {
		cmd.Stdin = bytes.NewReader(stdin)
	}
	var out, errb bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &errb
	if err := cmd.Run(); err != nil {
		return out.String(), fmt.Errorf("git %s: %w: %s", strings.Join(args, " "), err, strings.TrimSpace(errb.String()))
	}
	return out.String(), nil
}

func (r *LocalRepo) Head(ctx context.Context) (string, error) {
	out, err := r.git(ctx, nil, nil, "rev-parse", "--verify", "-q", r.ref())
	if err != nil {
		return "", nil // empty repo: no commits yet
	}
	return strings.TrimSpace(out), nil
}

func (r *LocalRepo) ReadFile(ctx context.Context, commit, path string) ([]byte, string, error) {
	if commit == "" {
		return nil, "", ErrNotFound
	}
	out, err := r.git(ctx, nil, nil, "rev-parse", "--verify", "-q", commit+":"+path)
	if err != nil {
		return nil, "", ErrNotFound
	}
	sha := strings.TrimSpace(out)
	b, err := r.ReadBlob(ctx, sha)
	return b, sha, err
}

func (r *LocalRepo) ReadBlob(ctx context.Context, sha string) ([]byte, error) {
	out, err := r.git(ctx, nil, nil, "cat-file", "blob", sha)
	if err != nil {
		return nil, ErrNotFound
	}
	return []byte(out), nil
}

func (r *LocalRepo) Commit(ctx context.Context, c CommitRequest) (CommitResult, error) {
	idx, err := os.CreateTemp("", "gitstore-index-*")
	if err != nil {
		return CommitResult{}, err
	}
	idx.Close()
	os.Remove(idx.Name()) // git wants to create it
	defer os.Remove(idx.Name())
	env := []string{"GIT_INDEX_FILE=" + idx.Name()}
	if c.Parent != "" {
		if _, err := r.git(ctx, env, nil, "read-tree", c.Parent); err != nil {
			return CommitResult{}, err
		}
	}
	res := CommitResult{Parent: c.Parent, Blobs: map[string]string{}}
	for _, f := range c.Files {
		if f.Content == nil {
			// Mode 0 drops the entry; --force-remove needs a work tree,
			// which a bare repo has none of.
			if _, err := r.git(ctx, env, []byte("0 "+strings.Repeat("0", 40)+"\t"+f.Path+"\n"), "update-index", "--index-info"); err != nil {
				return CommitResult{}, err
			}
			res.Blobs[f.Path] = ""
			continue
		}
		out, err := r.git(ctx, nil, f.Content, "hash-object", "-w", "--stdin")
		if err != nil {
			return CommitResult{}, err
		}
		sha := strings.TrimSpace(out)
		if _, err := r.git(ctx, env, nil, "update-index", "--add", "--cacheinfo", "100644,"+sha+","+f.Path); err != nil {
			return CommitResult{}, err
		}
		res.Blobs[f.Path] = sha
	}
	tree, err := r.git(ctx, env, nil, "write-tree")
	if err != nil {
		return CommitResult{}, err
	}
	args := []string{"commit-tree", strings.TrimSpace(tree), "-F", "-"}
	if c.Parent != "" {
		args = append(args, "-p", c.Parent)
	}
	who := []string{"GIT_AUTHOR_NAME=" + c.AuthorName, "GIT_AUTHOR_EMAIL=" + c.AuthorEmail,
		"GIT_COMMITTER_NAME=dittoSPACE", "GIT_COMMITTER_EMAIL=bot@dittospace"}
	out, err := r.git(ctx, who, []byte(c.Message), args...)
	if err != nil {
		return CommitResult{}, err
	}
	res.SHA = strings.TrimSpace(out)
	old := c.Parent
	if old == "" {
		old = strings.Repeat("0", 40) // ref must not exist yet
	}
	if _, err := r.git(ctx, nil, nil, "update-ref", r.ref(), res.SHA, old); err != nil {
		return CommitResult{}, ErrConflict
	}
	return res, nil
}

func (r *LocalRepo) isAncestor(ctx context.Context, a, b string) bool {
	_, err := r.git(ctx, nil, nil, "merge-base", "--is-ancestor", a, b)
	return err == nil
}

func (r *LocalRepo) Compare(ctx context.Context, base, head string) (Comparison, error) {
	var c Comparison
	switch {
	case base == head:
		c.Status = "identical"
		return c, nil
	case r.isAncestor(ctx, base, head):
		c.Status = "ahead"
	case r.isAncestor(ctx, head, base):
		c.Status = "behind"
		return c, nil
	default:
		c.Status = "diverged"
		return c, nil
	}
	out, err := r.git(ctx, nil, nil, "diff-tree", "-r", "-M", "--name-status", "--no-commit-id", base, head)
	if err != nil {
		return c, err
	}
	for _, line := range strings.Split(strings.TrimSpace(out), "\n") {
		if line == "" {
			continue
		}
		f := strings.Split(line, "\t")
		switch {
		case f[0] == "A":
			c.Files = append(c.Files, ChangedFile{Path: f[1], Status: "added"})
		case f[0] == "D":
			c.Files = append(c.Files, ChangedFile{Path: f[1], Status: "removed"})
		case strings.HasPrefix(f[0], "R") && len(f) == 3:
			c.Files = append(c.Files, ChangedFile{Path: f[2], PreviousPath: f[1], Status: "renamed"})
		default:
			c.Files = append(c.Files, ChangedFile{Path: f[len(f)-1], Status: "modified"})
		}
	}
	return c, nil
}

func (r *LocalRepo) ListFiles(ctx context.Context, commit, prefix string) (map[string]string, error) {
	out := map[string]string{}
	if commit == "" {
		return out, nil
	}
	s, err := r.git(ctx, nil, nil, "ls-tree", "-r", commit, "--", strings.TrimSuffix(prefix, "/"))
	if err != nil {
		return nil, err
	}
	for _, line := range strings.Split(s, "\n") {
		// "<mode> blob <sha>\t<path>"
		tab := strings.IndexByte(line, '\t')
		if tab < 0 {
			continue
		}
		meta := strings.Fields(line[:tab])
		if len(meta) == 3 && meta[1] == "blob" {
			out[line[tab+1:]] = meta[2]
		}
	}
	return out, nil
}

// InitBareRepo creates an empty bare repo for tests and proofs.
func InitBareRepo(dir, branch string) (*LocalRepo, error) {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return nil, err
	}
	cmd := exec.Command("git", "init", "-q", "--bare", "-b", branch, filepath.Clean(dir))
	if out, err := cmd.CombinedOutput(); err != nil {
		return nil, fmt.Errorf("git init: %w: %s", err, out)
	}
	return &LocalRepo{Dir: dir, Branch: branch}, nil
}
