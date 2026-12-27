package rpc

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
)

// remoteBranchHeadSha resolves origin's remote SHA for a given branch name.
// It uses git ls-remote and tri-state logic:
// - sha string (branch present)
// - "" with nil error (exit code 2 or empty output: branch absent)
// - "" with error (any other non-zero exit code: network/auth failure)
func (c *Client) remoteBranchHeadSha(workspace string, cmdEnv []string, branchName string) (string, error) {
	branch := strings.TrimSpace(branchName)
	if branch == "" {
		return "", nil
	}
	cmd := exec.Command("git", "ls-remote", "--exit-code", "--heads", "origin", "refs/heads/"+branch) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, err := cmd.CombinedOutput()
	if err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) && exitErr.ExitCode() == 2 {
			return "", nil
		}
		return "", fmt.Errorf("git ls-remote failed: %w, output: %s", err, string(out))
	}
	for _, line := range strings.Split(string(out), "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 1 && strings.HasPrefix(fields[len(fields)-1], "refs/heads/"+branch) {
			return fields[0], nil
		}
	}
	return "", nil
}

// countUnmergedCommits counts commits in HEAD whose patch is not already on
// targetRef. It is patch-based (git cherry), so commits already rebased or
// cherry-picked onto the target are not reported as unpushed work.
func countUnmergedCommits(workspace string, cmdEnv []string, targetRef, headCommit string) (int, error) {
	cmd := exec.Command("git", "cherry", targetRef, headCommit) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, err := cmd.Output()
	if err != nil {
		return 0, err
	}
	count := 0
	for _, line := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(line, "+ ") {
			count++
		}
	}
	return count, nil
}

// countUnpushedCommits counts local commits that are not yet on origin/<branch>
// (headSha). When the remote branch is absent, commits are compared with the
// target by patch so work already merged upstream is not reported as unpushed.
// When HEAD was rebased onto a newer target branch than headSha, commits since
// publishBase (merge-base with target) are counted so the rebased branch stays
// publishable.
func countUnpushedCommits(workspace string, cmdEnv []string, publishBase, defaultSha, headSha string) (int, error) {
	headSha = strings.TrimSpace(headSha)
	if headSha == "" || !gitCommitExists(workspace, cmdEnv, headSha) {
		if defaultSha != "" && gitCommitExists(workspace, cmdEnv, defaultSha) {
			if count, err := countUnmergedCommits(workspace, cmdEnv, defaultSha, "HEAD"); err == nil {
				return count, nil
			}
		}
		return countCommitsBetween(workspace, cmdEnv, publishBase, "HEAD")
	}
	if gitIsAncestor(workspace, cmdEnv, "HEAD", headSha) {
		return 0, nil
	}
	if gitIsAncestor(workspace, cmdEnv, headSha, "HEAD") {
		return countCommitsBetween(workspace, cmdEnv, headSha, "HEAD")
	}
	if gitIsAncestor(workspace, cmdEnv, defaultSha, "HEAD") &&
		!gitIsAncestor(workspace, cmdEnv, defaultSha, headSha) {
		return countCommitsBetween(workspace, cmdEnv, publishBase, "HEAD")
	}
	if mb, err := mergeBaseWithHead(workspace, headSha); err == nil {
		return countCommitsBetween(workspace, cmdEnv, mb, "HEAD")
	}
	return countCommitsBetween(workspace, cmdEnv, publishBase, "HEAD")
}

// publishDeltaBase is the commit the publish change set is measured from when no remote
// head applies: the merge-base of the default branch and HEAD. It tracks git after any
// rebase, unlike the persisted execution base. fallback is used when no merge-base exists.
func publishDeltaBase(workspace string, defaultRef string, fallback string) string {
	if mergeBase, err := mergeBaseWithHead(workspace, defaultRef); err == nil {
		return mergeBase
	}
	return fallback
}

// gitCommitExists reports whether sha resolves to a commit in the workspace.
func gitCommitExists(workspace string, cmdEnv []string, sha string) bool {
	sha = strings.TrimSpace(sha)
	if sha == "" {
		return false
	}
	cmd := exec.Command("git", "cat-file", "-e", sha+"^{commit}") //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	return cmd.Run() == nil
}

// gitIsAncestor reports whether ancestor is reachable from descendant.
func gitIsAncestor(workspace string, cmdEnv []string, ancestor, descendant string) bool {
	if strings.TrimSpace(ancestor) == "" || strings.TrimSpace(descendant) == "" {
		return false
	}
	cmd := exec.Command("git", "merge-base", "--is-ancestor", ancestor, descendant) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	return cmd.Run() == nil
}

// computeChangeSetStats computes the files modified/added/deleted between baseCommit and the working tree,
// including untracked files and ignoring .kratis.
func (c *Client) computeChangeSetStats(workspace string, cmdEnv []string, baseCommit string) (GitChangeSetStats, error) {
	if strings.TrimSpace(baseCommit) == "" {
		baseCommit = "HEAD"
	}

	// 1. Git diff --name-status baseCommit (tracked committed, staged, unstaged)
	statusMap := make(map[string]GitDiffStatus)
	nameStatusCmd := exec.Command("git", "diff", "--name-status", baseCommit) //nolint:gosec
	nameStatusCmd.Dir = workspace
	nameStatusCmd.Env = cmdEnv
	nsOut, err := nameStatusCmd.Output()
	if err != nil {
		return GitChangeSetStats{}, fmt.Errorf("git diff --name-status %s failed: %w", baseCommit, err)
	}
	for _, line := range strings.Split(string(nsOut), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		parts := strings.Fields(line)
		if len(parts) >= 2 {
			statusChar := parts[0]
			filePath := parts[len(parts)-1]
			if isKratisPlatformPath(filePath) {
				continue
			}
			switch {
			case strings.HasPrefix(statusChar, "A"):
				statusMap[filePath] = GitDiffAdded
			case strings.HasPrefix(statusChar, "D"):
				statusMap[filePath] = GitDiffDeleted
			case strings.HasPrefix(statusChar, "R"):
				statusMap[filePath] = GitDiffRenamed
			default:
				statusMap[filePath] = GitDiffModified
			}
		}
	}

	filesMap := make(map[string]GitChangeSetFile)
	totalAdds := 0
	totalDels := 0

	numstatCmd := exec.Command("git", "diff", "--numstat", baseCommit) //nolint:gosec
	numstatCmd.Dir = workspace
	numstatCmd.Env = cmdEnv
	numOut, err := numstatCmd.Output()
	if err != nil {
		return GitChangeSetStats{}, fmt.Errorf("git diff --numstat %s failed: %w", baseCommit, err)
	}
	for _, line := range strings.Split(string(numOut), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		parts := strings.Split(line, "\t")
		if len(parts) >= 3 {
			adds, _ := strconv.Atoi(parts[0])
			dels, _ := strconv.Atoi(parts[1])
			filePath := parts[2]
			if isKratisPlatformPath(filePath) {
				continue
			}
			status := GitDiffModified
			if s, ok := statusMap[filePath]; ok {
				status = s
			}
			totalAdds += adds
			totalDels += dels
			filesMap[filePath] = GitChangeSetFile{
				Path:      filePath,
				Status:    status,
				Additions: adds,
				Deletions: dels,
			}
		}
	}

	// 2. Untracked files via git ls-files --others --exclude-standard
	untrackedCmd := exec.Command("git", "ls-files", "--others", "--exclude-standard") //nolint:gosec
	untrackedCmd.Dir = workspace
	untrackedCmd.Env = cmdEnv
	uOut, err := untrackedCmd.Output()
	if err != nil {
		return GitChangeSetStats{}, fmt.Errorf("git ls-files --others failed: %w", err)
	}
	for _, line := range strings.Split(string(uOut), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || isKratisPlatformPath(line) {
			continue
		}
		fullPath := filepath.Join(workspace, line)
		lineCount := 0
		//nolint:gosec // G304: reading workspace file discovered via git ls-files
		if data, err := os.ReadFile(fullPath); err == nil {
			trimmed := strings.TrimRight(string(data), "\r\n")
			if trimmed != "" {
				lineCount = len(strings.Split(trimmed, "\n"))
			}
		}
		totalAdds += lineCount
		filesMap[line] = GitChangeSetFile{
			Path:      line,
			Status:    GitDiffAdded,
			Additions: lineCount,
			Deletions: 0,
		}
	}

	files := make([]GitChangeSetFile, 0, len(filesMap))
	for _, f := range filesMap {
		files = append(files, f)
	}
	sort.Slice(files, func(i, j int) bool {
		return files[i].Path < files[j].Path
	})

	hasher := sha256.New()
	for _, f := range files {
		_, _ = fmt.Fprintf(hasher, "%s:%s:%d:%d\n", f.Path, f.Status, f.Additions, f.Deletions)
	}
	digest := hex.EncodeToString(hasher.Sum(nil))

	return GitChangeSetStats{
		Additions: totalAdds,
		Deletions: totalDels,
		Files:     files,
		Digest:    digest,
	}, nil
}

// hasWorkspaceUncommittedChanges checks whether there are staged, unstaged, or untracked changes
// in the workspace (excluding .kratis).
func (c *Client) hasWorkspaceUncommittedChanges(workspace string, cmdEnv []string) bool {
	diffHead := exec.Command("git", "diff", "HEAD", "--quiet", "--", ":!.kratis") //nolint:gosec
	diffHead.Dir = workspace
	diffHead.Env = cmdEnv
	if diffHead.Run() != nil {
		return true
	}
	untrackedCmd := exec.Command("git", "ls-files", "--others", "--exclude-standard") //nolint:gosec
	untrackedCmd.Dir = workspace
	untrackedCmd.Env = cmdEnv
	out, err := untrackedCmd.Output()
	if err == nil {
		for _, line := range strings.Split(string(out), "\n") {
			line = strings.TrimSpace(line)
			if line != "" && !isKratisPlatformPath(line) {
				return true
			}
		}
	}
	return false
}

// countCommitsBetween returns the number of commits in range from..to.
func countCommitsBetween(workspace string, cmdEnv []string, fromCommit, toCommit string) (int, error) {
	if strings.TrimSpace(fromCommit) == "" || strings.TrimSpace(toCommit) == "" {
		return 0, nil
	}
	cmd := exec.Command("git", "rev-list", "--count", fmt.Sprintf("%s..%s", fromCommit, toCommit)) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, err := cmd.Output()
	if err != nil {
		return 0, fmt.Errorf("git rev-list --count %s..%s failed: %w", fromCommit, toCommit, err)
	}
	count, err := strconv.Atoi(strings.TrimSpace(string(out)))
	if err != nil {
		return 0, fmt.Errorf("parse git rev-list count %q: %w", strings.TrimSpace(string(out)), err)
	}
	return count, nil
}

const maxRebaseReplayCommits = 50

// probeMergeTreeWriteTree reports whether git supports merge-tree --write-tree (git >= 2.38).
func (c *Client) probeMergeTreeWriteTree(workspace string, cmdEnv []string) bool {
	if c.supportsMergeTreeWriteTree != nil {
		return c.supportsMergeTreeWriteTree(workspace, cmdEnv)
	}
	cmd := exec.Command("git", "merge-tree", "-h") //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, _ := cmd.CombinedOutput()
	return strings.Contains(string(out), "--write-tree")
}

// runGitMergeTree runs a read-only merge-tree merge and returns (tree, conflictPaths, conflicted, err).
func runGitMergeTree(
	workspace string,
	cmdEnv []string,
	mergeBaseTree string,
	ours string,
	theirs string,
) (string, []string, bool, error) {
	cmd := exec.Command( //nolint:gosec
		"git",
		"merge-tree",
		"--write-tree",
		"--merge-base="+mergeBaseTree,
		ours,
		theirs,
	)
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	err := cmd.Run()
	if err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) {
			if exitErr.ExitCode() == 1 {
				return "", parseMergeTreeConflictPaths(stdout.String()), true, nil
			}
			return "", nil, false, fmt.Errorf("git merge-tree failed: %w: %s", err, strings.TrimSpace(stderr.String()))
		}
		return "", nil, false, err
	}
	lines := strings.Split(stdout.String(), "\n")
	if len(lines) == 0 || strings.TrimSpace(lines[0]) == "" {
		return "", nil, false, fmt.Errorf("git merge-tree produced no tree")
	}
	return strings.TrimSpace(lines[0]), nil, false, nil
}

// parseMergeTreeConflictPaths reads the stage lines from a merge-tree conflict block.
func parseMergeTreeConflictPaths(output string) []string {
	lines := strings.Split(output, "\n")
	paths := make(map[string]bool)
	for _, line := range lines[1:] {
		trimmed := strings.TrimRight(line, "\r")
		if trimmed == "" {
			break
		}
		meta, path, ok := strings.Cut(trimmed, "\t")
		if !ok {
			break
		}
		fields := strings.Fields(meta)
		if len(fields) != 3 || (fields[2] != "1" && fields[2] != "2" && fields[2] != "3") {
			break
		}
		path = strings.TrimSpace(path)
		if path != "" {
			paths[path] = true
		}
	}
	out := make([]string, 0, len(paths))
	for path := range paths {
		out = append(out, path)
	}
	sort.Strings(out)
	return out
}

func gitRevParse(workspace string, cmdEnv []string, rev string) (string, error) {
	cmd := exec.Command("git", "rev-parse", "--verify", rev) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, err := cmd.Output()
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(string(out)), nil
}

func (c *Client) gitChangedPaths(workspace string, cmdEnv []string, args ...string) ([]string, error) {
	cmd := exec.Command("git", args...) //nolint:gosec
	cmd.Dir = workspace
	cmd.Env = cmdEnv
	out, err := cmd.Output()
	if err != nil {
		return nil, err
	}
	paths := make([]string, 0)
	for _, line := range strings.Split(string(out), "\n") {
		path := strings.TrimSpace(line)
		if path != "" {
			paths = append(paths, path)
		}
	}
	return paths, nil
}

// observeRebaseVerdict simulates the rebase without writing refs, index, or working tree.
func (c *Client) observeRebaseVerdict(
	workspace string,
	cmdEnv []string,
	targetSha string,
	mergeBase string,
	incomingCommitCount int,
	localCommitCount int,
	stats GitChangeSetStats,
) (RebaseVerdict, []string) {
	if incomingCommitCount == 0 {
		return RebaseVerdictNotNeeded, []string{}
	}

	// Rename detection hides one side of a rename, so keep both paths in the pre-filter;
	// the merge-tree replay below performs its own rename detection and adjudicates conflicts.
	upstreamRaw, err := c.gitChangedPaths(
		workspace, cmdEnv, "diff", "--name-only", "--no-renames", mergeBase, targetSha)
	if err != nil {
		return RebaseVerdictUnknown, []string{}
	}
	upstream := make(map[string]bool, len(upstreamRaw))
	for _, path := range upstreamRaw {
		if isKratisPlatformPath(path) {
			continue
		}
		upstream[path] = true
	}

	untrackedRaw, err := c.gitChangedPaths(workspace, cmdEnv, "ls-files", "--others", "--exclude-standard")
	if err != nil {
		return RebaseVerdictUnknown, []string{}
	}
	untracked := make([]string, 0, len(untrackedRaw))
	for _, path := range untrackedRaw {
		if !isKratisPlatformPath(path) {
			untracked = append(untracked, path)
		}
	}

	local := make(map[string]bool)
	for _, file := range stats.Files {
		local[file.Path] = true
	}
	for _, path := range untracked {
		local[path] = true
	}
	overlaps := false
	for path := range local {
		if upstream[path] {
			overlaps = true
			break
		}
	}
	if !overlaps {
		return RebaseVerdictMechanical, []string{}
	}
	if localCommitCount > maxRebaseReplayCommits {
		return RebaseVerdictUnknown, []string{}
	}

	if !c.probeMergeTreeWriteTree(workspace, cmdEnv) {
		return RebaseVerdictUnknown, []string{}
	}

	running, err := gitRevParse(workspace, cmdEnv, targetSha+"^{tree}")
	if err != nil {
		return RebaseVerdictUnknown, []string{}
	}

	if localCommitCount > 0 {
		revListCmd := exec.Command("git", "rev-list", "--reverse", mergeBase+"..HEAD") //nolint:gosec
		revListCmd.Dir = workspace
		revListCmd.Env = cmdEnv
		revOut, err := revListCmd.Output()
		if err != nil {
			return RebaseVerdictUnknown, []string{}
		}
		commits := make([]string, 0, localCommitCount)
		for _, line := range strings.Split(strings.TrimSpace(string(revOut)), "\n") {
			if sha := strings.TrimSpace(line); sha != "" {
				commits = append(commits, sha)
			}
		}
		if len(commits) > maxRebaseReplayCommits {
			return RebaseVerdictUnknown, []string{}
		}
		for _, commit := range commits {
			commitTree, err := gitRevParse(workspace, cmdEnv, commit+"^{tree}")
			if err != nil {
				return RebaseVerdictUnknown, []string{}
			}
			parentTree, err := gitRevParse(workspace, cmdEnv, commit+"^^{tree}")
			if err != nil {
				return RebaseVerdictUnknown, []string{}
			}
			tree, conflicts, conflicted, err := runGitMergeTree(workspace, cmdEnv, parentTree, running, commitTree)
			if err != nil {
				return RebaseVerdictUnknown, []string{}
			}
			if conflicted {
				return RebaseVerdictAgent, conflicts
			}
			running = tree
		}
	}

	trackedChanges := false
	diffCmd := exec.Command("git", "diff", "HEAD", "--quiet", "--", ":!.kratis") //nolint:gosec
	diffCmd.Dir = workspace
	diffCmd.Env = cmdEnv
	if diffErr := diffCmd.Run(); diffErr != nil {
		var exitErr *exec.ExitError
		if !errors.As(diffErr, &exitErr) || exitErr.ExitCode() != 1 {
			return RebaseVerdictUnknown, []string{}
		}
		trackedChanges = true
	}
	if trackedChanges {
		stashCmd := exec.Command("git", "stash", "create") //nolint:gosec
		stashCmd.Dir = workspace
		stashCmd.Env = cmdEnv
		stashOut, stashErr := stashCmd.Output()
		if stashErr != nil {
			return RebaseVerdictUnknown, []string{}
		}
		stashCommit := strings.TrimSpace(string(stashOut))
		if stashCommit != "" {
			headTree, err := gitRevParse(workspace, cmdEnv, "HEAD^{tree}")
			if err != nil {
				return RebaseVerdictUnknown, []string{}
			}
			_, conflicts, conflicted, err := runGitMergeTree(workspace, cmdEnv, headTree, running, stashCommit)
			if err != nil {
				return RebaseVerdictUnknown, []string{}
			}
			if conflicted {
				return RebaseVerdictAgent, conflicts
			}
		}
	}

	untrackedConflicts := make([]string, 0)
	for _, path := range untracked {
		if upstream[path] {
			untrackedConflicts = append(untrackedConflicts, path)
		}
	}
	if len(untrackedConflicts) > 0 {
		sort.Strings(untrackedConflicts)
		return RebaseVerdictAgent, untrackedConflicts
	}

	return RebaseVerdictMechanical, []string{}
}

// ExecuteGitObservePublish inspects origin and local git state.
func (c *Client) ExecuteGitObservePublish(params GitObservePublishParams, reqID interface{}) {
	workspace := c.resolveWorkspace()
	cmdEnv := append(os.Environ(), "GIT_TERMINAL_PROMPT=0")

	c.reassertCredentialConfig()

	// 1. Fetch origin, pruning deleted branches so stale remote-tracking refs
	// cannot mask work that is no longer on its branch.
	fetchCmd := exec.Command("git", "fetch", "--prune", "origin") //nolint:gosec
	fetchCmd.Dir = workspace
	fetchCmd.Env = cmdEnv
	if out, err := fetchCmd.CombinedOutput(); err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "git fetch origin failed", string(out))
		}
		return
	}

	// 2. Resolve the publish target branch, falling back to origin's default.
	defaultBranch := strings.TrimSpace(params.TargetBranch)
	if defaultBranch == "" {
		defaultBranch = originDefaultBranch(workspace)
	}
	if defaultBranch == "" {
		defaultBranch = "main"
	}
	defaultRef := "origin/" + defaultBranch
	defaultShaCmd := exec.Command("git", "rev-parse", "--verify", defaultRef) //nolint:gosec
	defaultShaCmd.Dir = workspace
	defaultShaCmd.Env = cmdEnv
	defaultShaBytes, err := defaultShaCmd.Output()
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, fmt.Sprintf("unable to resolve default branch ref %s", defaultRef), err.Error())
		}
		return
	}
	defaultSha := strings.TrimSpace(string(defaultShaBytes))

	// 3. Default is ancestor of HEAD
	ancCmd := exec.Command("git", "merge-base", "--is-ancestor", defaultSha, "HEAD") //nolint:gosec
	ancCmd.Dir = workspace
	ancCmd.Env = cmdEnv
	defaultIsAncestorOfHead := ancCmd.Run() == nil

	// 4. Incoming commits on the default branch that HEAD does not contain.
	incomingCommitCount, err := countCommitsBetween(workspace, cmdEnv, "HEAD", defaultSha)
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to count incoming commits", err.Error())
		}
		return
	}

	// 5. Head branch SHA on remote
	headSha, headErr := c.remoteBranchHeadSha(workspace, cmdEnv, params.HeadBranch)
	if headErr != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to inspect remote head branch", headErr.Error())
		}
		return
	}

	// 6. Feature diff is measured from merge-base(origin/<target>, HEAD) to the
	// working tree so it matches the PR diff and the Changes tab, while
	// commitCount and hasUnpushedChanges track what still needs pushing.
	publishBase := publishDeltaBase(workspace, defaultRef, defaultSha)
	commitCount, err := countUnpushedCommits(workspace, cmdEnv, publishBase, defaultSha, headSha)
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to count workspace commits", err.Error())
		}
		return
	}
	hasUncommittedChanges := c.hasWorkspaceUncommittedChanges(workspace, cmdEnv)
	hasUnpushedChanges := hasUncommittedChanges || commitCount > 0
	stats, statsErr := c.computeChangeSetStats(workspace, cmdEnv, publishBase)
	if statsErr != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to compute changeset stats", statsErr.Error())
		}
		return
	}

	localCommitCount, localCountErr := countCommitsBetween(workspace, cmdEnv, publishBase, "HEAD")
	if localCountErr != nil {
		localCommitCount = 0
	}
	rebaseVerdict, rebaseConflictPaths := c.observeRebaseVerdict(
		workspace,
		cmdEnv,
		defaultSha,
		publishBase,
		incomingCommitCount,
		localCommitCount,
		stats,
	)
	if localCountErr != nil && incomingCommitCount > 0 {
		rebaseVerdict = RebaseVerdictUnknown
		rebaseConflictPaths = []string{}
	}

	if reqID != nil {
		c.sendSuccessResponse(reqID, GitObservePublishResult{
			DefaultBranch:           defaultBranch,
			DefaultSha:              defaultSha,
			DefaultIsAncestorOfHead: defaultIsAncestorOfHead,
			IncomingCommitCount:     incomingCommitCount,
			CommitCount:             commitCount,
			HasUncommittedChanges:   hasUncommittedChanges,
			HasUnpushedChanges:      hasUnpushedChanges,
			ChangeSet:               stats,
			RebaseVerdict:           rebaseVerdict,
			RebaseConflictPaths:     rebaseConflictPaths,
			LocalCommitCount:        localCommitCount,
		})
	}
}

// ExecuteGitRebase replays the workspace history onto origin/<defaultBranch>.
func (c *Client) ExecuteGitRebase(params GitRebaseParams, reqID interface{}) {
	c.publishingMu.Lock()
	defer c.publishingMu.Unlock()

	workspace := c.resolveWorkspace()
	cmdEnv := append(os.Environ(), "GIT_TERMINAL_PROMPT=0")
	c.reassertCredentialConfig()

	// 1. Fetch origin
	fetchCmd := exec.Command("git", "fetch", "origin") //nolint:gosec
	fetchCmd.Dir = workspace
	fetchCmd.Env = cmdEnv
	if out, err := fetchCmd.CombinedOutput(); err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "git fetch origin failed", string(out))
		}
		return
	}

	defaultBranch := strings.TrimSpace(params.DefaultBranch)
	if defaultBranch == "" {
		defaultBranch = originDefaultBranch(workspace)
		if defaultBranch == "" {
			defaultBranch = "main"
		}
	}
	defaultRef := "origin/" + defaultBranch
	defShaCmd := exec.Command("git", "rev-parse", "--verify", defaultRef) //nolint:gosec
	defShaCmd.Dir = workspace
	defShaCmd.Env = cmdEnv
	defShaBytes, err := defShaCmd.Output()
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Unable to resolve default branch ref", err.Error())
		}
		return
	}
	actualDefaultSha := strings.TrimSpace(string(defShaBytes))

	// 2. Stage platform dir aside so .kratis is never touched by git stash or rebase
	stagedPlatformDir := ""
	platformDir := filepath.Join(workspace, ".kratis")
	if _, err := os.Stat(platformDir); err == nil {
		staged, stageErr := stagePlatformDir(workspace)
		if stageErr != nil {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to stage platform state", stageErr.Error())
			}
			return
		}
		stagedPlatformDir = staged
		defer func() { _ = restorePlatformDir(workspace, stagedPlatformDir) }()
	}

	// 3. Stash any uncommitted & untracked changes
	stashPushed := false
	stashCmd := exec.Command("git", "stash", "push", "--include-untracked", "-m", "kratis-rebase-stash") //nolint:gosec
	stashCmd.Dir = workspace
	stashCmd.Env = cmdEnv
	stashOut, stashErr := stashCmd.CombinedOutput()
	if stashErr == nil && !strings.Contains(string(stashOut), "No local changes to save") {
		stashPushed = true
	}

	// 4. Rebase onto defaultRef
	rebaseCmd := exec.Command("git", "rebase", defaultRef) //nolint:gosec
	rebaseCmd.Dir = workspace
	rebaseCmd.Env = cmdEnv
	if rebaseOut, err := rebaseCmd.CombinedOutput(); err != nil {
		log.Printf("git rebase %s failed: %v, out: %s", defaultRef, err, string(rebaseOut))
		abortCmd := exec.Command("git", "rebase", "--abort")
		abortCmd.Dir = workspace
		abortCmd.Env = cmdEnv
		_ = abortCmd.Run()
		if stashPushed {
			popCmd := exec.Command("git", "stash", "pop")
			popCmd.Dir = workspace
			popCmd.Env = cmdEnv
			_ = popCmd.Run()
		}
		if reqID != nil {
			c.sendErrorResponse(reqID, -32001, "REBASE_CONFLICT: "+defaultRef, string(rebaseOut))
		}
		return
	}

	// 5. Restore stash if we saved one
	if stashPushed {
		popCmd := exec.Command("git", "stash", "pop") //nolint:gosec
		popCmd.Dir = workspace
		popCmd.Env = cmdEnv
		if popOut, err := popCmd.CombinedOutput(); err != nil {
			log.Printf("git stash pop failed: %v, out: %s", err, string(popOut))
			if reqID != nil {
				c.sendErrorResponse(reqID, -32001, "STASH_CONFLICT", string(popOut))
			}
			return
		}
	}

	c.pushDiffManifestSync()

	// 6. Compute updated stats
	stats, statsErr := c.computeChangeSetStats(workspace, cmdEnv, actualDefaultSha)
	if statsErr != nil {
		log.Printf("failed to compute changeset stats after rebase: %v", statsErr)
		stats = GitChangeSetStats{Files: []GitChangeSetFile{}}
	}

	if reqID != nil {
		c.sendSuccessResponse(reqID, GitRebaseResult{
			NewBaseSha: actualDefaultSha,
			ChangeSet:  stats,
		})
	}
}

// deriveNewBranchName picks the next free iteration branch. It prefers
// kratis/<executionId>-<n> so successive publishes stay grouped, and falls back
// to <requestedBranch>-<n> when no execution id is available.
func (c *Client) deriveNewBranchName(workspace string, cmdEnv []string, executionID, requestedBranch string) (string, error) {
	prefix := "kratis/" + strings.TrimSpace(executionID)
	if strings.TrimSpace(executionID) == "" {
		prefix = strings.TrimSpace(requestedBranch)
		if prefix == "" {
			prefix = "kratis/feature"
		}
	}

	used := map[string]bool{}
	listCmd := exec.Command("git", "ls-remote", "--heads", "origin", "refs/heads/"+prefix+"-*") //nolint:gosec
	listCmd.Dir = workspace
	listCmd.Env = cmdEnv
	out, err := listCmd.CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("unable to list remote branches for %s: %w, output: %s", prefix, err, string(out))
	}
	for _, line := range strings.Split(string(out), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		used[strings.TrimPrefix(fields[1], "refs/heads/")] = true
	}

	for iteration := 2; ; iteration++ {
		candidate := fmt.Sprintf("%s-%d", prefix, iteration)
		if !used[candidate] {
			return candidate, nil
		}
	}
}

// ExecuteGitPublish commits, squashes (if requested), and pushes to the target branch.
func (c *Client) ExecuteGitPublish(params GitPushParams, reqID interface{}) {
	if !c.publishingMu.TryLock() {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32002, "PUBLISH_IN_PROGRESS", "A publish operation is already running")
		}
		return
	}
	defer c.publishingMu.Unlock()

	branchName := strings.TrimSpace(params.BranchName)
	if branchName == "" {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32602, "Invalid parameters", "branchName is required")
		}
		return
	}

	commitMessage := strings.TrimSpace(params.CommitMessage)
	if commitMessage == "" {
		commitMessage = "Kratis execution updates"
	}

	workspace := c.resolveWorkspace()
	cmdEnv := append(os.Environ(), "GIT_TERMINAL_PROMPT=0")
	c.reassertCredentialConfig()

	// 1. Fetch origin
	fetchCmd := exec.Command("git", "fetch", "origin") //nolint:gosec
	fetchCmd.Dir = workspace
	fetchCmd.Env = cmdEnv
	if out, err := fetchCmd.CombinedOutput(); err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "git fetch origin failed", string(out))
		}
		return
	}

	// 2. Verify default branch
	defaultBranch := strings.TrimSpace(params.DefaultBranch)
	if defaultBranch == "" {
		defaultBranch = strings.TrimSpace(params.TargetBranch)
	}
	if defaultBranch == "" {
		defaultBranch = originDefaultBranch(workspace)
		if defaultBranch == "" {
			defaultBranch = "main"
		}
	}
	defaultRef := "origin/" + defaultBranch
	defShaCmd := exec.Command("git", "rev-parse", "--verify", defaultRef) //nolint:gosec
	defShaCmd.Dir = workspace
	defShaCmd.Env = cmdEnv
	defShaBytes, err := defShaCmd.Output()
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Unable to resolve default branch ref", err.Error())
		}
		return
	}
	actualDefaultSha := strings.TrimSpace(string(defShaBytes))

	// 3. Resolve the remote state of the requested branch. The remote is
	// authoritative: an agent may have pushed the branch directly, and a
	// previous publish may have created it. Reusing it under a lease turns a
	// rejected non-fast-forward into an update of the existing branch.
	requestedBranch := branchName
	remoteHeadSha, headErr := c.remoteBranchHeadSha(workspace, cmdEnv, branchName)
	if headErr != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to inspect remote head branch", headErr.Error())
		}
		return
	}

	previousBranchMerged := remoteHeadSha != "" && gitIsAncestor(workspace, cmdEnv, remoteHeadSha, actualDefaultSha)
	branchCreated := false
	if previousBranchMerged {
		// A merged branch cannot carry a new pull request: derive a fresh branch
		// and leave the merged history untouched.
		derivedBranch, deriveErr := c.deriveNewBranchName(workspace, cmdEnv, params.ExecutionID, branchName)
		if deriveErr != nil {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to derive a fresh publish branch", deriveErr.Error())
			}
			return
		}
		branchName = derivedBranch
		branchCreated = true
		remoteHeadSha = ""
	}
	republished := remoteHeadSha != ""

	if !params.CreateBranch {
		if params.ExpectedHeadSha != "" && remoteHeadSha != params.ExpectedHeadSha {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32001, "HEAD_MOVED", fmt.Sprintf("expected %s, found %s", params.ExpectedHeadSha, remoteHeadSha))
			}
			return
		}
	}

	// 4. Verify changeset digest if supplied
	if params.ExpectedChangeSetDigest != "" {
		baseForStats := publishDeltaBase(workspace, defaultRef, actualDefaultSha)
		stats, statsErr := c.computeChangeSetStats(workspace, cmdEnv, baseForStats)
		if statsErr != nil {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to compute changeset digest", statsErr.Error())
			}
			return
		}
		if stats.Digest != params.ExpectedChangeSetDigest {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32001, "CHANGESET_CHANGED", fmt.Sprintf("expected digest %s, found %s", params.ExpectedChangeSetDigest, stats.Digest))
			}
			return
		}
	}

	// Capture pre-publish HEAD/branch so any conflict or push rejection restores the
	// workspace atomically instead of stranding it on an un-rebased squashed commit.
	origBranch := currentGitBranch(workspace)
	origHeadCmd := exec.Command("git", "rev-parse", "--verify", "HEAD") //nolint:gosec
	origHeadCmd.Dir = workspace
	origHeadCmd.Env = cmdEnv
	origHeadBytes, origHeadErr := origHeadCmd.Output()
	origHeadSha := ""
	if origHeadErr == nil {
		origHeadSha = strings.TrimSpace(string(origHeadBytes))
	}
	prePublishTree := ""
	restoreOnFailure := func() {
		if origHeadSha == "" {
			return
		}
		restoreHeadCmd := exec.Command("git", "rev-parse", "--verify", "HEAD") //nolint:gosec
		restoreHeadCmd.Dir = workspace
		restoreHeadCmd.Env = cmdEnv
		restoreHeadOut, restoreHeadErr := restoreHeadCmd.Output()
		restoreHeadSha := ""
		if restoreHeadErr == nil {
			restoreHeadSha = strings.TrimSpace(string(restoreHeadOut))
		}
		if origBranch != "" {
			if origBranch != branchName {
				coCmd := exec.Command("git", "checkout", "-f", origBranch) //nolint:gosec
				coCmd.Dir = workspace
				coCmd.Env = cmdEnv
				if out, err := coCmd.CombinedOutput(); err != nil {
					log.Printf("[GIT] Failed to restore branch %s: %v, output: %s", origBranch, err, string(out))
				}
			}
		} else {
			coCmd := exec.Command("git", "checkout", "-f", "--detach", origHeadSha) //nolint:gosec
			coCmd.Dir = workspace
			coCmd.Env = cmdEnv
			if out, err := coCmd.CombinedOutput(); err != nil {
				log.Printf("[GIT] Failed to detach at %s: %v, output: %s", origHeadSha, err, string(out))
			}
		}

		resetCmd := exec.Command("git", "reset", "--mixed", origHeadSha) //nolint:gosec
		resetCmd.Dir = workspace
		resetCmd.Env = cmdEnv
		if out, err := resetCmd.CombinedOutput(); err != nil {
			log.Printf("[GIT] Failed to restore HEAD to %s: %v, output: %s", origHeadSha, err, string(out))
		}

		if prePublishTree != "" {
			// Remove files the rebase pulled in from upstream that were not part of
			// the pre-publish working tree; leaving them behind pollutes the next
			// publish with phantom uncommitted changes.
			if restoreHeadSha != "" {
				addedCmd := exec.Command("git", "diff", "--name-only", "--diff-filter=A", "--no-renames", prePublishTree, restoreHeadSha) //nolint:gosec
				addedCmd.Dir = workspace
				addedCmd.Env = cmdEnv
				if addedOut, addedErr := addedCmd.Output(); addedErr == nil {
					for _, relPath := range strings.Split(strings.TrimSpace(string(addedOut)), "\n") {
						relPath = strings.TrimSpace(relPath)
						if relPath == "" {
							continue
						}
						if removeErr := os.Remove(filepath.Join(workspace, relPath)); removeErr != nil && !os.IsNotExist(removeErr) {
							log.Printf("[GIT] Failed to remove rebase-added file %s: %v", relPath, removeErr)
						}
					}
				}
			}

			treeCmd := exec.Command("git", "checkout", "-f", prePublishTree, "--", ".") //nolint:gosec
			treeCmd.Dir = workspace
			treeCmd.Env = cmdEnv
			if out, err := treeCmd.CombinedOutput(); err != nil {
				log.Printf("[GIT] Failed to restore working tree %s: %v, output: %s", prePublishTree, err, string(out))
			}
			unstageCmd := exec.Command("git", "reset", "--mixed", origHeadSha) //nolint:gosec
			unstageCmd.Dir = workspace
			unstageCmd.Env = cmdEnv
			_ = unstageCmd.Run()
		}
	}

	// If HEAD was already rebased onto a newer default branch than remoteHeadSha,
	// remoteHeadSha is obsolete pre-rebase history. Squashing against it or rebasing
	// onto it would undo the rebase; --force-with-lease replaces it instead.
	rebasedOntoNewerDefault := republished &&
		gitCommitExists(workspace, cmdEnv, remoteHeadSha) &&
		gitIsAncestor(workspace, cmdEnv, actualDefaultSha, "HEAD") &&
		!gitIsAncestor(workspace, cmdEnv, actualDefaultSha, remoteHeadSha)

	// 5. Stage changes and switch to the publish branch before rewriting history,
	// so a squash never moves the branch the agent was working on.
	if !c.stageAll(workspace, cmdEnv, reqID) {
		return
	}
	treeCmd := exec.Command("git", "write-tree") //nolint:gosec
	treeCmd.Dir = workspace
	treeCmd.Env = cmdEnv
	treeOut, treeErr := treeCmd.CombinedOutput()
	if treeErr != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to snapshot the working tree", string(treeOut))
		}
		return
	}
	prePublishTree = strings.TrimSpace(string(treeOut))

	checkoutCmd := exec.Command("git", "checkout", "-B", branchName) //nolint:gosec
	checkoutCmd.Dir = workspace
	checkoutCmd.Env = cmdEnv
	if out, err := checkoutCmd.CombinedOutput(); err != nil {
		restoreOnFailure()
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to create/switch branch", string(out))
		}
		return
	}

	// 6. Create the delta commit. On a same-base republish, squash only the local
	// commits not yet on origin/<branch> so external commits on the branch stay in
	// its history; when already rebased onto a newer target, squash onto the target's
	// merge-base.
	if params.Squash {
		candidateBase := defaultRef
		if republished && !rebasedOntoNewerDefault {
			candidateBase = remoteHeadSha
		}
		squashBase, mbErr := mergeBaseWithHead(workspace, candidateBase)
		if mbErr != nil {
			restoreOnFailure()
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to squash changes", mbErr.Error())
			}
			return
		}
		resetCmd := exec.Command("git", "reset", "--soft", squashBase) //nolint:gosec
		resetCmd.Dir = workspace
		resetCmd.Env = cmdEnv
		if out, err := resetCmd.CombinedOutput(); err != nil {
			restoreOnFailure()
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to squash changes", string(out))
			}
			return
		}
		if !c.commitWithMessage(workspace, cmdEnv, commitMessage, reqID) {
			restoreOnFailure()
			return
		}
	} else if c.hasStagedChanges(workspace, cmdEnv) {
		if !c.commitWithMessage(workspace, cmdEnv, commitMessage, reqID) {
			restoreOnFailure()
			return
		}
	}

	// 7. Replay new local delta on top of origin/<branch> when sharing the same target base.
	if republished && !rebasedOntoNewerDefault && !c.rebaseOnto(workspace, cmdEnv, remoteHeadSha, reqID) {
		restoreOnFailure()
		return
	}

	// 8. Replay onto the target branch when it is not an ancestor.
	if !c.rebaseOnto(workspace, cmdEnv, actualDefaultSha, reqID) {
		restoreOnFailure()
		return
	}

	// 9. Push to remote origin. An existing branch is updated under a lease on
	// the tip observed by this request, so a concurrent external push is never
	// overwritten silently.
	pushArgs := []string{"push", "-u", "origin", branchName}
	switch {
	case republished:
		pushArgs = append(pushArgs, fmt.Sprintf("--force-with-lease=refs/heads/%s:%s", branchName, remoteHeadSha))
	case params.Force:
		pushArgs = append(pushArgs, "--force-with-lease")
	case !params.CreateBranch && params.ExpectedHeadSha != "":
		pushArgs = append(pushArgs, fmt.Sprintf("--force-with-lease=refs/heads/%s:%s", branchName, params.ExpectedHeadSha))
	case !params.CreateBranch:
		pushArgs = append(pushArgs, "--force-with-lease")
	}
	pushCmd := exec.Command("git", pushArgs...) //nolint:gosec
	pushCmd.Dir = workspace
	pushCmd.Env = cmdEnv
	if pushOut, pushErr := pushCmd.CombinedOutput(); pushErr != nil {
		restoreOnFailure()
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to push branch to remote", string(pushOut))
		}
		return
	}

	// 10. Resolve new HEAD commit SHA
	revCmd := exec.Command("git", "rev-parse", "HEAD") //nolint:gosec
	revCmd.Dir = workspace
	revCmd.Env = cmdEnv
	revOut, revErr := revCmd.Output()
	commitSha := ""
	if revErr == nil {
		commitSha = strings.TrimSpace(string(revOut))
	}

	c.pushDiffManifestSync()

	remoteRef := fmt.Sprintf("refs/heads/%s", branchName)
	if reqID != nil {
		c.sendSuccessResponse(reqID, GitPushResult{
			CommitSha:            commitSha,
			BranchName:           branchName,
			RemoteRef:            remoteRef,
			Status:               "success",
			RequestedBranch:      requestedBranch,
			BranchCreated:        branchCreated,
			PreviousBranchMerged: previousBranchMerged,
		})
	}
}
