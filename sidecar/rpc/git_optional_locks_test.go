package rpc

import (
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

// GIT_OPTIONAL_LOCKS=0 must keep background git reads (diff checks, publish
// previews) from opportunistically rewriting .git/index, which is how they
// collide with the publish flow's required index locks. When a tracked file's
// stat cache is stale, a plain `git status` refreshes and rewrites the index;
// with the env set it must leave the index untouched even while .git/index.lock
// is held.
func TestGitStatusReadsDoNotTakeOptionalLock(t *testing.T) {
	workdir := t.TempDir()
	run := func(env []string, args ...string) (string, error) {
		cmd := exec.Command("git", args...)
		cmd.Dir = workdir
		cmd.Env = append(os.Environ(), env...)
		out, err := cmd.CombinedOutput()
		return string(out), err
	}
	for _, seq := range [][]string{
		{"init", "-q"},
		{"config", "user.email", "t@kratis.ai"},
		{"config", "user.name", "T"},
	} {
		if _, err := run(nil, seq...); err != nil {
			t.Fatalf("setup %v failed: %v", seq, err)
		}
	}
	if err := os.WriteFile(filepath.Join(workdir, "f.txt"), []byte("hi\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := run(nil, "add", "f.txt"); err != nil {
		t.Fatal(err)
	}

	addedAt, err := os.Stat(filepath.Join(workdir, "f.txt"))
	if err != nil {
		t.Fatal(err)
	}
	// Two distinct stale timestamps so the file is stat-stale against the index
	// after each intermediate refresh (mtime granularity safety margin).
	staleA := addedAt.ModTime().Add(-2 * time.Hour)
	staleB := staleA.Add(-5 * time.Second)
	setStale := func(mtime time.Time) {
		if err := os.Chtimes(filepath.Join(workdir, "f.txt"), mtime, mtime); err != nil {
			t.Fatalf("set f.txt mtime: %v", err)
		}
	}
	indexMtime := func() time.Time {
		info, err := os.Stat(filepath.Join(workdir, ".git", "index"))
		if err != nil {
			t.Fatalf("stat .git/index: %v", err)
		}
		return info.ModTime()
	}

	// Prove the rig exercises the optional-lock path: a plain status with stale
	// stat data opportunistically rewrites the index.
	setStale(staleA)
	before := indexMtime()
	if _, err := run(nil, "status", "--porcelain", "-uall"); err != nil {
		t.Fatalf("plain git status failed: %v", err)
	}
	if refreshed := indexMtime(); !refreshed.After(before) {
		t.Fatal("precondition failed: plain git status did not refresh the index, so this test cannot guard the optional-lock path")
	}

	// The guarded property: with GIT_OPTIONAL_LOCKS=0 the same read succeeds
	// while the lock is held and never rewrites the index.
	setStale(staleB)
	if _, err := os.Create(filepath.Join(workdir, ".git", "index.lock")); err != nil {
		t.Fatalf("hold index.lock: %v", err)
	}
	t.Cleanup(func() { _ = os.Remove(filepath.Join(workdir, ".git", "index.lock")) })

	before = indexMtime()
	if out, err := run([]string{"GIT_OPTIONAL_LOCKS=0"}, "status", "--porcelain", "-uall"); err != nil {
		t.Fatalf("git status with GIT_OPTIONAL_LOCKS=0 failed while index.lock held: %v\n%s", err, out)
	}
	if refreshed := indexMtime(); !refreshed.Equal(before) {
		t.Fatalf("git status rewrote the index under GIT_OPTIONAL_LOCKS=0: %v -> %v", before, refreshed)
	}
}
