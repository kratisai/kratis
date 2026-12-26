package rpc

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"kratis-connector/runner"
)

// ExecuteRegisterGitIdentity persists the git author identity in the container's
// global git config ($HOME/.gitconfig). Git reads that file natively, so the
// identity applies to every git invocation in the sandbox and survives connector
// restarts without any process state.
func (c *Client) ExecuteRegisterGitIdentity(params RegisterGitIdentityParams, reqID interface{}) {
	log.Printf("Registering Git identity: user=%s email=%s", params.UserName, params.UserEmail)

	home, err := os.UserHomeDir()
	if err != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to resolve HOME for git identity", err.Error())
		}
		return
	}
	// --file instead of --global: GIT_CONFIG_GLOBAL (set when credentials are
	// registered) would redirect --global to the generated credential config.
	homeConfig := filepath.Join(home, ".gitconfig")
	for _, setting := range [][2]string{
		{"user.name", params.UserName},
		{"user.email", params.UserEmail},
	} {
		cmd := exec.Command("git", "config", "--file", homeConfig, setting[0], setting[1]) //nolint:gosec // G204: identity values come from the control-plane request
		if out, err := cmd.CombinedOutput(); err != nil {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to persist git identity", fmt.Sprintf("%v, output: %s", err, string(out)))
			}
			return
		}
	}

	if reqID != nil {
		c.sendSuccessResponse(reqID, RegisterGitIdentityResult{Status: GitAuthStatusSuccess})
	}
}

// ExecuteRegisterGitAuth deploys git credential material (token helper or
// ssh-agent) process-wide. The author identity is registered separately via
// env.registerGitIdentity and picked up through the generated config's include.
func (c *Client) ExecuteRegisterGitAuth(params RegisterGitAuthParams, reqID interface{}) {
	log.Printf("Registering Git credentials: credType=%s", params.CredentialType)

	// Clean up previous agent, helper script, generated gitconfig, and process-wide env
	c.cleanupCredentials()
	_ = os.Unsetenv("SSH_AUTH_SOCK")
	_ = os.Unsetenv("GIT_SSH_COMMAND")
	_ = os.Unsetenv("GIT_CONFIG_GLOBAL")

	var err error

	switch params.CredentialType {
	case CredentialTypeSSHKey:
		if params.PrivateKey == "" {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "SSH_KEY credentials require a privateKey", "")
			}
			return
		}
		_, err = c.setupSSHKey(params.PrivateKey)
		if err != nil {
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, err.Error(), "")
			}
			return
		}
		c.mu.Lock()
		sshAuthSock := c.sshAuthSock
		c.mu.Unlock()
		_ = os.Setenv("SSH_AUTH_SOCK", sshAuthSock)
		_ = os.Setenv("GIT_SSH_COMMAND", "ssh -o StrictHostKeyChecking=no")
	case CredentialTypePAT, CredentialTypeGitHubApp, "GIT_PAT", "GITHUB":
		c.setupTokenHelper()
	default:
		if reqID != nil {
			c.sendErrorResponse(reqID, -32602, "invalid params", "unsupported credentialType: "+string(params.CredentialType))
		}
		return
	}

	if reqID != nil {
		c.sendSuccessResponse(reqID, RegisterGitAuthResult{Status: GitAuthStatusSuccess})
	}
}

// credentialHelperScript returns the stable path of the token credential helper.
func (c *Client) credentialHelperScript() string {
	return c.statePath("git-credentials-helper.sh")
}

// writeCredentialHelper writes the nc-based credential helper that forwards git
// credential prompts to this process's private credential server socket. The
// socket path is fixed for the process lifetime, so rewriting the helper on
// re-registration keeps pointing git at the same live listener.
func (c *Client) writeCredentialHelper() string {
	helperScript := c.credentialHelperScript()
	c.mu.Lock()
	socketPath := c.credentialSocket
	c.mu.Unlock()
	if socketPath == "" {
		log.Printf("credential helper: no process socket bound, skipping helper write")
		return helperScript
	}
	scriptContent := fmt.Sprintf(
		"#!/bin/sh\nif [ \"$1\" = \"get\" ]; then\n  if ! command -v nc >/dev/null 2>&1; then\n    echo \"kratis credential helper: 'nc' not found in PATH; the sandbox image must install netcat-openbsd to reach the Kratis credential socket\" >&2\n    exit 1\n  fi\n  exec nc -U %s\nfi\n",
		socketPath)
	// 0700: git executes the helper directly, so it must be owner-executable;
	// owner-only keeps the embedded socket path private.
	_ = os.WriteFile(helperScript, []byte(scriptContent), 0700) //nolint:gosec // G306: executable credential helper
	return helperScript
}

// reassertCredentialConfig rewrites the generated credential gitconfig (and the
// token helper) captured at registerGitAuth time, so external deletion of
// /kratis/gitconfig can never break a later publish.
func (c *Client) reassertCredentialConfig() {
	c.mu.Lock()
	helperScript := c.gitHelperScript
	c.mu.Unlock()

	if helperScript == "" {
		return
	}
	c.writeCredentialHelper()
	c.writeGlobalGitConfig(helperScript)
}

func (c *Client) setupSSHKey(privateKey string) (string, error) {
	sshAuthSock, agentPID, err := runner.StartSSHAgent()
	if err != nil {
		return "", fmt.Errorf("failed to start ssh-agent: %w", err)
	}
	c.mu.Lock()
	c.sshAgentPID = agentPID
	c.sshAuthSock = sshAuthSock
	c.mu.Unlock()

	if err := runner.AddSSHKey(sshAuthSock, privateKey); err != nil {
		return "", fmt.Errorf("failed to add SSH key to agent: %w", err)
	}
	return sshAuthSock, nil
}

func (c *Client) setupTokenHelper() {
	// Persistent, stable paths: credentials must survive the whole sandbox
	// lifetime, so they cannot live under /tmp (ephemeral) or use the connector
	// PID (which changes if the sidecar restarts).
	c.mu.Lock()
	helperScript := c.credentialHelperScript()
	c.gitHelperScript = helperScript
	c.mu.Unlock()

	c.writeCredentialHelper()
	c.writeGlobalGitConfig(helperScript)
}

// writeGlobalGitConfig persists the credential gitconfig exported via
// GIT_CONFIG_GLOBAL. GIT_CONFIG_GLOBAL replaces the default global config, so
// the generated file includes ~/.gitconfig to keep the registered identity
// visible while credentials are active.
func (c *Client) writeGlobalGitConfig(helperScript string) {
	c.mu.Lock()
	gitConfigGlobal := c.statePath("gitconfig")
	c.gitConfigGlobal = gitConfigGlobal
	c.mu.Unlock()

	var content strings.Builder
	content.WriteString("[include]\n\tpath = ~/.gitconfig\n")
	if helperScript != "" {
		_, _ = fmt.Fprintf(&content, "[credential]\n\thelper = %s\n", helperScript)
	}
	_ = os.WriteFile(gitConfigGlobal, []byte(content.String()), 0600)
	_ = os.Setenv("GIT_CONFIG_GLOBAL", gitConfigGlobal)
}

// ExecuteCheckout handles git checkout/clone operations. Auth is a prerequisite.
func (c *Client) ExecuteCheckout(params CheckoutParams, _ interface{}) {
	log.Printf("Executing repository checkout: url=%s, branch=%s, executionId=%s", params.URL, params.Branch, params.ExecutionID)
	c.mu.Lock()
	if params.ExecutionID != "" {
		c.currentExecutionID = params.ExecutionID
	}
	// Record the checked-out branch as the diff base for later workspace
	// change notifications. Persist it so a restarted connector keeps the base.
	c.baseBranch = strings.TrimSpace(params.Branch)
	checkedOutBranch := c.baseBranch
	c.mu.Unlock()
	c.persistBaseBranch(checkedOutBranch)

	cmdEnv := os.Environ()

	// Merge caller-provided environment variables (e.g. GIT_TERMINAL_PROMPT, SSH_ASKPASS)
	for k, v := range params.Env {
		cmdEnv = append(cmdEnv, k+"="+v)
	}

	// Prepare workspace directory
	workspace := c.resolveWorkspace()

	isGitRepo := false
	if _, err := os.Stat(filepath.Join(workspace, ".git")); err == nil {
		isGitRepo = true
	}

	if isGitRepo {
		// Check for uncommitted changes (ignore untracked files)
		statusCmd := exec.Command("git", "status", "--porcelain", "--untracked-files=no")
		statusCmd.Dir = workspace
		statusCmd.Env = cmdEnv
		statusOut, err := statusCmd.CombinedOutput()
		if err != nil {
			c.sendCheckoutComplete("failed", fmt.Sprintf("failed to check git status: %v, output: %s", err, string(statusOut)), "")
			return
		}
		if len(strings.TrimSpace(string(statusOut))) > 0 {
			c.sendCheckoutComplete("failed", fmt.Sprintf("workspace has uncommitted changes, aborting checkout: %s", string(statusOut)), "")
			return
		}

		// Check if remote origin URL matches
		originCmd := exec.Command("git", "remote", "get-url", "origin")
		originCmd.Dir = workspace
		originCmd.Env = cmdEnv
		originOut, err := originCmd.CombinedOutput()
		if err != nil {
			c.sendCheckoutComplete("failed", fmt.Sprintf("failed to get remote origin URL: %v, output: %s", err, string(originOut)), "")
			return
		}
		currentOrigin := strings.TrimSpace(string(originOut))
		if !urlsMatch(currentOrigin, params.URL) {
			c.sendCheckoutComplete("failed", fmt.Sprintf("workspace remote origin URL '%s' does not match target URL '%s', aborting", currentOrigin, params.URL), "")
			return
		}

		log.Printf("Workspace %s is already a git repository and matches target URL. Fetching and checking out branch %s...", workspace, params.Branch)

		// Fetch origin
		fetchCmd := exec.Command("git", "fetch", "origin")
		fetchCmd.Dir = workspace
		fetchCmd.Env = cmdEnv
		if out, err := fetchCmd.CombinedOutput(); err != nil {
			c.sendCheckoutComplete("failed", fmt.Sprintf("git fetch failed: %v, output: %s", err, string(out)), "")
			return
		}

		// Checkout branch
		branch := params.Branch
		if branch == "" {
			branch = "main"
		}
		headCmd := exec.Command("git", "rev-parse", "--verify", "-q", "HEAD")
		headCmd.Dir = workspace
		headCmd.Env = cmdEnv
		headOut, headErr := headCmd.Output()
		if headErr != nil {
			log.Printf("git rev-parse HEAD skipped (%v) during checkout safety check", headErr)
		} else if headCommit := strings.TrimSpace(string(headOut)); headCommit != "" &&
			hasUnpushedCommits(workspace, branch, "", headCommit) {
			c.sendCheckoutComplete("failed", "workspace has unpushed local commits, aborting checkout", "")
			return
		}
		checkoutCmd := exec.Command("git", "checkout", branch) //nolint:gosec // G204: branch comes from the control-plane checkout request
		checkoutCmd.Dir = workspace
		checkoutCmd.Env = cmdEnv
		if out, err := checkoutCmd.CombinedOutput(); err != nil {
			c.sendCheckoutComplete("failed", fmt.Sprintf("git checkout failed: %v, output: %s", err, string(out)), "")
			return
		}

		// Reset hard
		resetCmd := exec.Command("git", "reset", "--hard", "origin/"+branch) //nolint:gosec // G204: branch comes from the control-plane checkout request
		resetCmd.Dir = workspace
		resetCmd.Env = cmdEnv
		if out, err := resetCmd.CombinedOutput(); err != nil {
			log.Printf("git reset warning: %v, output: %s", err, string(out))
		}
	} else {
		stagedPlatformDir := ""
		if _, err := os.Stat(workspace); err == nil {
			empty, err := isDirEmptyExcept(workspace, ".kratis")
			if err != nil {
				c.sendCheckoutComplete("failed", fmt.Sprintf("failed to check if workspace is empty: %v", err), "")
				return
			}
			if !empty {
				c.sendCheckoutComplete("failed", fmt.Sprintf("workspace directory %s already exists, is populated, and is not a git repository", workspace), "")
				return
			}
			platformDir := filepath.Join(workspace, ".kratis")
			if _, err := os.Stat(platformDir); err == nil {
				staged, stageErr := stagePlatformDir(workspace)
				if stageErr != nil {
					c.sendCheckoutComplete("failed", fmt.Sprintf("failed to stage platform state: %v", stageErr), "")
					return
				}
				stagedPlatformDir = staged
				defer func() { _ = restorePlatformDir(workspace, stagedPlatformDir) }()
			}
		} else {
			//nolint:gosec // G204: creating the agent workspace directory
			_ = exec.Command("mkdir", "-p", workspace).Run()
		}

		// Build git clone command
		gitArgs := []string{"clone"}
		if params.Branch != "" {
			gitArgs = append(gitArgs, "--branch", params.Branch)
		}
		gitArgs = append(gitArgs, params.URL, workspace)

		cmd := exec.Command("git", gitArgs...)
		cmd.Dir = "/"
		cmd.Env = cmdEnv

		out, err := cmd.CombinedOutput()
		if err != nil {
			c.sendCheckoutComplete("failed", fmt.Sprintf("git clone failed: %v, output: %s", err, string(out)), "")
			return
		}
	}

	// Get the commit hash of the cloned repository
	revCmd := exec.Command("git", "rev-parse", "HEAD")
	revCmd.Dir = workspace
	commitHashBytes, err := revCmd.Output()
	commitHash := strings.TrimSpace(string(commitHashBytes))
	if err != nil {
		commitHash = "unknown"
	}

	// Success!
	c.sendCheckoutComplete("success", "", commitHash)
}

func (c *Client) sendCheckoutComplete(status, errMsg, commitHash string) {
	c.mu.Lock()
	execID := c.currentExecutionID
	c.mu.Unlock()
	_ = c.sendNotification("env.checkout_complete", CheckoutCompleteParams{
		Status:      CheckoutStatus(status),
		Error:       errMsg,
		CommitHash:  commitHash,
		ExecutionID: execID,
	})
}

func stagePlatformDir(workspace string) (string, error) {
	staged, err := os.MkdirTemp("", "kratis-platform-*")
	if err != nil {
		return "", err
	}
	//nolint:gosec // G204: relocating the sidecar-managed platform state directory
	if out, err := exec.Command("mv", filepath.Join(workspace, ".kratis"), staged).CombinedOutput(); err != nil {
		_ = os.RemoveAll(staged)
		return "", fmt.Errorf("move .kratis aside: %w, output: %s", err, string(out))
	}
	return staged, nil
}

func restorePlatformDir(workspace, staged string) error {
	target := filepath.Join(workspace, ".kratis")
	if _, err := os.Stat(target); os.IsNotExist(err) {
		//nolint:gosec // G204: restoring the sidecar-managed platform state directory
		if out, err := exec.Command("mv", filepath.Join(staged, ".kratis"), target).CombinedOutput(); err != nil {
			return fmt.Errorf("restore .kratis: %w, output: %s", err, string(out))
		}
		_ = os.RemoveAll(staged)
		return nil
	}
	entries, err := os.ReadDir(filepath.Join(staged, ".kratis"))
	if err != nil {
		return err
	}
	for _, entry := range entries {
		src := filepath.Join(staged, ".kratis", entry.Name())
		dst := filepath.Join(target, entry.Name())
		if _, err := os.Stat(dst); os.IsNotExist(err) {
			//nolint:gosec // G204: restoring a sidecar-managed platform state file
			if out, err := exec.Command("mv", src, dst).CombinedOutput(); err != nil {
				_ = os.RemoveAll(staged)
				return fmt.Errorf("restore .kratis/%s: %w, output: %s", entry.Name(), err, string(out))
			}
		}
	}
	_ = os.RemoveAll(staged)
	return nil
}

func isDirEmptyExcept(name string, ignore ...string) (bool, error) {
	f, err := os.Open(name) //nolint:gosec // G304: helper opens the workspace directory passed by the caller
	if err != nil {
		return false, err
	}
	defer func() { _ = f.Close() }()

	for {
		names, err := f.Readdirnames(100)
		if len(names) > 0 {
			for _, entry := range names {
				ignored := false
				for _, candidate := range ignore {
					if entry == candidate {
						ignored = true
						break
					}
				}
				if !ignored {
					return false, nil
				}
			}
		}
		if errors.Is(err, io.EOF) {
			return true, nil
		}
		if err != nil {
			return false, err
		}
	}
}

func cleanGitURL(u string) string {
	u = strings.TrimSpace(u)
	if idx := strings.Index(u, "://"); idx != -1 {
		u = u[idx+3:]
	}
	if idx := strings.Index(u, "@"); idx != -1 {
		if strings.HasPrefix(u, "git@") {
			u = u[4:]
		} else {
			u = u[idx+1:]
		}
	}
	u = strings.ReplaceAll(u, ":", "/")
	u = strings.TrimSuffix(u, "/")
	u = strings.TrimSuffix(u, ".git")
	u = strings.TrimSuffix(u, "/")
	return u
}

func urlsMatch(urlA, urlB string) bool {
	return cleanGitURL(urlA) == cleanGitURL(urlB)
}

func (c *Client) resolveWorkspace() string {
	if c.workspace == "" {
		panic("rpc: Client has no workspace; construct it with an explicit workspace")
	}
	return c.workspace
}

// mergeBaseWithHead resolves the merge-base of ref and HEAD. Diffing against
// the merge-base (three-dot semantics) shows the consolidated branch changes
// without including (or reversing) changes that were merged into the base
// branch after this branch diverged.
func mergeBaseWithHead(workspace string, ref string) (string, error) {
	cmd := exec.Command("git", "merge-base", ref, "HEAD") //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return "", fmt.Errorf("unable to compute merge-base of %s and HEAD: %w", ref, err)
	}
	sha := strings.TrimSpace(string(out))
	if sha == "" {
		return "", fmt.Errorf("merge-base of %s and HEAD resolved to an empty value", ref)
	}
	return sha, nil
}

// resolveDiffBase uses the merge-base of origin/<branch> and HEAD, or the root commit
// when the origin remote is absent so unpublished commits stay in the diff.
func resolveDiffBase(workspace, baseBranch string) (string, error) {
	if !hasOriginRemote(workspace) {
		return rootCommit(workspace)
	}
	branch := strings.TrimSpace(baseBranch)
	if branch == "" {
		branch = originDefaultBranch(workspace)
		if branch == "" {
			return rootCommit(workspace)
		}
	}
	ref := "origin/" + branch
	checkRemote := exec.Command("git", "rev-parse", "--verify", ref) //nolint:gosec
	checkRemote.Dir = workspace
	if checkRemote.Run() == nil {
		return mergeBaseWithHead(workspace, ref)
	}
	return rootCommit(workspace)
}

// originDefaultBranch returns the branch that git's remote-tracking origin/HEAD
// points at (for example "main"), or "" when the symref is not set.
func originDefaultBranch(workspace string) string {
	cmd := exec.Command("git", "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD") //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return ""
	}
	return strings.TrimPrefix(strings.TrimSpace(string(out)), "origin/")
}

func hasOriginRemote(workspace string) bool {
	cmd := exec.Command("git", "remote", "get-url", "origin") //nolint:gosec
	cmd.Dir = workspace
	return cmd.Run() == nil
}

func isKratisPlatformPath(path string) bool {
	return path == ".kratis" || strings.HasPrefix(path, ".kratis/")
}

// rootCommit returns the provisioning base of a new repository: the empty
// "Initial commit".
func rootCommit(workspace string) (string, error) {
	cmd := exec.Command("git", "rev-list", "--max-parents=0", "HEAD") //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return "", fmt.Errorf("unable to resolve the repository root commit: %w", err)
	}
	sha := strings.TrimSpace(string(out))
	if idx := strings.IndexByte(sha, '\n'); idx != -1 {
		sha = strings.TrimSpace(sha[:idx])
	}
	if sha == "" {
		return "", fmt.Errorf("repository has no root commit")
	}
	return sha, nil
}

var imageMimeTypes = map[string]string{
	".png":  "image/png",
	".apng": "image/apng",
	".jpg":  "image/jpeg",
	".jpeg": "image/jpeg",
	".jpe":  "image/jpeg",
	".webp": "image/webp",
	".svg":  "image/svg+xml",
	".gif":  "image/gif",
	".avif": "image/avif",
	".ico":  "image/x-icon",
	".cur":  "image/x-icon",
	".bmp":  "image/bmp",
}

// isImageFile reports whether the path has a browser-renderable image extension.
func isImageFile(path string) bool {
	_, ok := imageMimeType(path)
	return ok
}

func imageMimeType(path string) (string, bool) {
	mime, ok := imageMimeTypes[strings.ToLower(filepath.Ext(path))]
	return mime, ok
}

func isGeneratedOrLarge(path string, additions, deletions int) bool {
	if additions+deletions > 1000 {
		return true
	}
	if isImageFile(path) {
		return true
	}
	base := filepath.Base(path)
	switch base {
	case "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "go.sum", "Cargo.lock", "composer.lock", "Gemfile.lock":
		return true
	}
	ext := strings.ToLower(filepath.Ext(path))
	switch ext {
	case ".min.js", ".min.css", ".map", ".wasm", ".pdf":
		return true
	}
	normalized := filepath.ToSlash(path)
	for _, segment := range []string{"/dist/", "/build/", "/.next/", "/target/", "/vendor/", "/node_modules/"} {
		if strings.Contains(normalized, segment) {
			return true
		}
	}
	return false
}

// buildGitDiffSummary produces a high-level summary manifest of all modified/added/deleted files.
func (c *Client) buildGitDiffSummary(baseBranch string) (GitDiffSummaryResult, error) {
	workspace := c.resolveWorkspace()

	if _, err := os.Stat(filepath.Join(workspace, ".git")); err != nil {
		return GitDiffSummaryResult{
			BaseCommit:     "",
			HeadCommit:     "",
			TotalAdditions: 0,
			TotalDeletions: 0,
			Files:          []GitDiffSummaryFile{},
		}, nil
	}

	headCmd := exec.Command("git", "rev-parse", "HEAD") //nolint:gosec
	headCmd.Dir = workspace
	headBytes, _ := headCmd.Output()
	headCommit := strings.TrimSpace(string(headBytes))

	baseCommit, err := resolveDiffBase(workspace, baseBranch)
	if err != nil {
		return GitDiffSummaryResult{}, err
	}

	statusMap := make(map[string]GitDiffStatus)
	nameStatusCmd := exec.Command("git", "diff", "--no-renames", "--name-status", baseCommit) //nolint:gosec
	nameStatusCmd.Dir = workspace
	if nsOut, err := nameStatusCmd.Output(); err == nil {
		for _, line := range strings.Split(string(nsOut), "\n") {
			line = strings.TrimSpace(line)
			if line == "" {
				continue
			}
			parts := strings.Fields(line)
			if len(parts) >= 2 {
				statusChar := parts[0]
				filePath := parts[len(parts)-1]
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
	}

	filesMap := make(map[string]GitDiffSummaryFile)
	totalAdds := 0
	totalDels := 0

	numstatCmd := exec.Command("git", "diff", "--no-renames", "--numstat", baseCommit) //nolint:gosec
	numstatCmd.Dir = workspace
	if numOut, err := numstatCmd.Output(); err == nil {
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

				status := statusMap[filePath]
				if status == "" {
					status = GitDiffModified
				}

				mimeType, isImage := imageMimeType(filePath)
				filesMap[filePath] = GitDiffSummaryFile{
					Path:                 filePath,
					Status:               status,
					Additions:            adds,
					Deletions:            dels,
					IsCollapsedByDefault: isGeneratedOrLarge(filePath, adds, dels),
					IsImage:              isImage,
					MimeType:             mimeType,
				}
				totalAdds += adds
				totalDels += dels
			}
		}
	}

	porcelainCmd := exec.Command("git", "status", "--porcelain", "-uall") //nolint:gosec
	porcelainCmd.Dir = workspace
	if pOut, err := porcelainCmd.Output(); err == nil {
		for _, line := range strings.Split(string(pOut), "\n") {
			if len(line) < 4 {
				continue
			}
			statusCode := line[:2]
			filePath := strings.TrimSpace(line[3:])
			if isKratisPlatformPath(filePath) {
				continue
			}
			if statusCode == "??" {
				if _, exists := filesMap[filePath]; !exists {
					mimeType, isImage := imageMimeType(filePath)
					lineCount := 0
					oversized := false
					if !isImage {
						fullPath := filepath.Join(workspace, filePath)
						info, statErr := os.Stat(fullPath)
						if statErr == nil && info.Mode().IsRegular() {
							if info.Size() > maxDiffTextBytes {
								oversized = true
							} else if content, err := os.ReadFile(fullPath); err == nil { //nolint:gosec
								if len(content) > maxDiffTextBytes {
									oversized = true
								} else {
									lineCount = countFileLines(content)
								}
							}
						}
					}
					filesMap[filePath] = GitDiffSummaryFile{
						Path:                 filePath,
						Status:               GitDiffAdded,
						Additions:            lineCount,
						Deletions:            0,
						IsCollapsedByDefault: oversized || isGeneratedOrLarge(filePath, lineCount, 0),
						IsImage:              isImage,
						MimeType:             mimeType,
					}
					totalAdds += lineCount
				}
			}
		}
	}

	fileList := make([]GitDiffSummaryFile, 0, len(filesMap))
	for _, f := range filesMap {
		fileList = append(fileList, f)
	}

	return GitDiffSummaryResult{
		BaseCommit:     baseCommit,
		HeadCommit:     headCommit,
		TotalAdditions: totalAdds,
		TotalDeletions: totalDels,
		Files:          fileList,
	}, nil
}

// TriggerDiffCheck inspects workspace git status and pushes the diff manifest if changed.
func (c *Client) TriggerDiffCheck() {
	workspace := c.resolveWorkspace()
	if _, err := os.Stat(filepath.Join(workspace, ".git")); err != nil {
		return
	}

	hashStr, err := c.workspaceStatusHash(workspace)
	if err != nil {
		log.Printf("[DIFF] git status check failed in %s: %v", workspace, err)
		return
	}

	c.diffMu.Lock()
	defer c.diffMu.Unlock()

	if hashStr == c.lastDiffHash {
		return
	}
	c.lastDiffHash = hashStr
	log.Printf("[DIFF] workspace changed, scheduling emit for execution %s", c.currentExecutionID)

	debouncePeriod := c.Timeouts.DiffDebouncePeriod
	if debouncePeriod <= 0 {
		go c.pushDiffManifest()
		return
	}

	if c.diffDebounceTimer != nil {
		c.diffDebounceTimer.Stop()
	}
	c.diffDebounceTimer = time.AfterFunc(debouncePeriod, func() {
		c.diffMu.Lock()
		c.diffDebounceTimer = nil
		c.diffMu.Unlock()
		c.pushDiffManifest()
	})
}

// workspaceStatusHash hashes the working tree status, HEAD, and local
// origin remote-tracking refs so diff triggers fire on clean-tree commits,
// rebases, fetches, and agent pushes in addition to working-tree edits.
func (c *Client) workspaceStatusHash(workspace string) (string, error) {
	statusCmd := exec.Command("git", "status", "--porcelain", "-uall") //nolint:gosec
	statusCmd.Dir = workspace
	statusOut, err := statusCmd.Output()
	if err != nil {
		return "", err
	}
	headCmd := exec.Command("git", "rev-parse", "--verify", "HEAD") //nolint:gosec
	headCmd.Dir = workspace
	headOut, _ := headCmd.Output()
	refsCmd := exec.Command("git", "for-each-ref", "--format=%(refname)=%(objectname)", "refs/remotes/origin") //nolint:gosec
	refsCmd.Dir = workspace
	refsOut, _ := refsCmd.Output()

	h := sha256.New()
	h.Write(statusOut)
	h.Write([]byte{'\x00'})
	h.Write(headOut)
	h.Write([]byte{'\x00'})
	h.Write(refsOut)
	return hex.EncodeToString(h.Sum(nil)), nil
}

// computeHasUnpushedChanges reports whether the workspace has work that is not
// already on origin/<current-branch> (or not yet in origin/<target> when no remote
// branch exists). Reads only local git state; never queries the network.
func computeHasUnpushedChanges(workspace, baseBranch, baseCommit, headCommit string) bool {
	if _, err := os.Stat(filepath.Join(workspace, ".git")); err != nil {
		return false
	}
	if hasDirtyWorkspaceChanges(workspace) {
		return true
	}
	return hasUnpushedCommits(workspace, baseBranch, baseCommit, headCommit)
}

func hasUnpushedCommits(workspace, baseBranch, baseCommit, headCommit string) bool {
	if headCommit == "" {
		return false
	}
	if !hasOriginRemote(workspace) {
		return baseCommit != "" && baseCommit != headCommit
	}
	if currentBranch := currentGitBranch(workspace); currentBranch != "" {
		remoteRef := "refs/remotes/origin/" + currentBranch
		checkCmd := exec.Command("git", "rev-parse", "--verify", "--quiet", remoteRef) //nolint:gosec
		checkCmd.Dir = workspace
		if checkCmd.Run() == nil {
			return !gitIsAncestor(workspace, os.Environ(), headCommit, remoteRef)
		}
	}
	target := strings.TrimSpace(baseBranch)
	if target == "" || target == "HEAD" {
		target = originDefaultBranch(workspace)
	}
	if target == "" {
		return baseCommit != "" && baseCommit != headCommit
	}
	targetRef := "refs/remotes/origin/" + target
	checkTarget := exec.Command("git", "rev-parse", "--verify", "--quiet", targetRef) //nolint:gosec
	checkTarget.Dir = workspace
	if checkTarget.Run() != nil {
		return baseCommit != "" && baseCommit != headCommit
	}
	if gitIsAncestor(workspace, os.Environ(), headCommit, targetRef) {
		return false
	}
	return hasUnmergedCommits(workspace, targetRef, headCommit)
}

func currentGitBranch(workspace string) string {
	cmd := exec.Command("git", "symbolic-ref", "--quiet", "--short", "HEAD") //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

func hasDirtyWorkspaceChanges(workspace string) bool {
	cmd := exec.Command("git", "status", "--porcelain", "-uall") //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return false
	}
	for _, line := range strings.Split(string(out), "\n") {
		if len(line) < 4 {
			continue
		}
		filePath := strings.TrimSpace(line[3:])
		if idx := strings.LastIndex(filePath, " -> "); idx != -1 {
			filePath = strings.TrimSpace(filePath[idx+4:])
		}
		if filePath == "" || isKratisPlatformPath(filePath) {
			continue
		}
		return true
	}
	return false
}

func hasUnmergedCommits(workspace, targetRef, headCommit string) bool {
	cmd := exec.Command("git", "cherry", targetRef, headCommit) //nolint:gosec
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil {
		return true
	}
	for _, line := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(line, "+ ") {
			return true
		}
	}
	return false
}

// flushDiffCheck synchronously pushes the diff manifest when the workspace
// changed since the last check or a debounced emit is still pending. Called
// from SendComplete so the persisted diff snapshot reflects the terminal
// workspace state regardless of which mid-run trigger fired last.
func (c *Client) flushDiffCheck() {
	workspace := c.resolveWorkspace()
	if _, err := os.Stat(filepath.Join(workspace, ".git")); err != nil {
		return
	}

	hashStr, err := c.workspaceStatusHash(workspace)
	if err != nil {
		return
	}

	c.diffMu.Lock()
	shouldEmit := hashStr != c.lastDiffHash || c.diffDebounceTimer != nil
	if hashStr != c.lastDiffHash {
		c.lastDiffHash = hashStr
	}
	if c.diffDebounceTimer != nil {
		c.diffDebounceTimer.Stop()
		c.diffDebounceTimer = nil
	}
	c.diffMu.Unlock()

	if shouldEmit {
		c.pushDiffManifestSync()
	}
}

// pushDiffManifest computes the diff summary, sections and manifest, and enqueues the sync.
func (c *Client) pushDiffManifest() {
	c.mu.Lock()
	execID := c.currentExecutionID
	c.mu.Unlock()
	if execID == "" {
		return
	}
	baseBranch := c.diffBaseBranch()

	summary, manifest, sections, err := c.buildDiffSections(baseBranch)
	if err != nil {
		log.Printf("[DIFF] Unable to compute diff sections for execution %s: %v", execID, err)
		return
	}
	manifest.ExecutionID = execID
	log.Printf(
		"[DIFF] enqueued env.diff_manifest for execution %s: baseBranch=%q baseCommit=%s files=%d manifestDigest=%s",
		execID,
		baseBranch,
		summary.BaseCommit,
		len(summary.Files),
		manifest.ManifestDigest)

	c.queueDiffPush(manifest, sections)
}

// flushDiffOnRegister re-pushes the current diff state after a (re)registration.
func (c *Client) flushDiffOnRegister() {
	c.diffMu.Lock()
	if c.diffDebounceTimer != nil {
		c.diffDebounceTimer.Stop()
		c.diffDebounceTimer = nil
	}
	c.diffMu.Unlock()
	c.pushDiffManifest()
}

func diffSectionEncodings(manifest DiffManifestParams) map[string]string {
	encodings := make(map[string]string)
	for _, file := range manifest.Files {
		if !file.IsImage {
			continue
		}
		if file.OldImageSha != "" {
			encodings[file.OldImageSha] = "base64"
		}
		if file.NewImageSha != "" {
			encodings[file.NewImageSha] = "base64"
		}
	}
	return encodings
}

func hashBytes(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

const maxDiffImageBytes = maxReadFileBytesBytes

const (
	maxDiffTextBytes        = maxReadFileBytesBytes
	maxDiffTextSectionBytes = 16 * 1024 * 1024
)

func countFileLines(content []byte) int {
	rawContent := bytes.TrimSuffix(content, []byte("\r\n"))
	rawContent = bytes.TrimSuffix(rawContent, []byte("\n"))
	if len(rawContent) == 0 {
		return 0
	}
	return bytes.Count(rawContent, []byte("\n")) + 1
}

func addImageSection(sections map[string]string, data []byte) string {
	if len(data) > maxDiffImageBytes {
		return ""
	}
	sha := hashBytes(data)
	sections[sha] = base64.StdEncoding.EncodeToString(data)
	return sha
}

func gitBlobBytes(workspace, rev, path string) ([]byte, bool) {
	if rev == "" {
		return nil, false
	}
	sizeCmd := exec.Command("git", "cat-file", "-s", rev+":"+path) //nolint:gosec // G204: revision and path come from the workspace diff
	sizeCmd.Dir = workspace
	sizeOut, err := sizeCmd.Output()
	if err != nil {
		return nil, false
	}
	size, err := strconv.ParseInt(strings.TrimSpace(string(sizeOut)), 10, 64)
	if err != nil || size > maxDiffImageBytes {
		return nil, false
	}
	cmd := exec.Command("git", "cat-file", "-p", rev+":"+path) //nolint:gosec // G204: revision and path come from the workspace diff
	cmd.Dir = workspace
	out, err := cmd.Output()
	if err != nil || len(out) > maxDiffImageBytes {
		return nil, false
	}
	return out, true
}

func readDiffBaseImage(workspace, baseCommit, path string, status GitDiffStatus) ([]byte, bool) {
	if status == GitDiffAdded {
		return nil, false
	}
	return gitBlobBytes(workspace, baseCommit, path)
}

func readDiffHeadImage(workspace, path string, status GitDiffStatus) ([]byte, bool) {
	if status == GitDiffDeleted {
		return nil, false
	}
	fullPath := filepath.Join(workspace, filepath.FromSlash(path))
	info, statErr := os.Stat(fullPath)
	if statErr == nil {
		if !info.Mode().IsRegular() || info.Size() > maxDiffImageBytes {
			return nil, false
		}
		if data, err := os.ReadFile(fullPath); err == nil { //nolint:gosec // G304: path comes from git status in the workspace
			if len(data) > maxDiffImageBytes {
				return nil, false
			}
			return data, true
		}
	}
	return gitBlobBytes(workspace, "HEAD", path)
}

// buildDiffSections splits the git diff across files, produces individual file sections,
// computes their sha256 digests, and generates the manifest digest.
func (c *Client) buildDiffSections(baseBranch string) (GitDiffSummaryResult, DiffManifestParams, map[string]string, error) {
	summary, err := c.buildGitDiffSummary(baseBranch)
	if err != nil {
		return GitDiffSummaryResult{}, DiffManifestParams{}, nil, err
	}

	workspace := c.resolveWorkspace()
	sections := make(map[string]string) // filePath -> diff section text

	if summary.BaseCommit != "" {
		diffCmd := exec.Command("git", "diff", "--no-renames", "-U3", summary.BaseCommit) //nolint:gosec
		diffCmd.Dir = workspace
		if out, err := diffCmd.Output(); err == nil && len(out) > 0 {
			// Split diff output on "diff --git "
			raw := string(out)
			chunks := strings.Split(raw, "diff --git ")
			for _, chunk := range chunks {
				if strings.TrimSpace(chunk) == "" {
					continue
				}
				sectionText := "diff --git " + chunk
				if !strings.HasSuffix(sectionText, "\n") {
					sectionText += "\n"
				}
				// extract file path from header: "a/<path> b/<path>"
				lines := strings.SplitN(sectionText, "\n", 2)
				fields := strings.Fields(lines[0])
				if len(fields) >= 4 {
					dstPath := strings.TrimPrefix(fields[3], "b/")
					sections[dstPath] = sectionText
				}
			}
		}
	}

	porcelainCmd := exec.Command("git", "status", "--porcelain", "-uall") //nolint:gosec
	porcelainCmd.Dir = workspace
	if pOut, err := porcelainCmd.Output(); err == nil {
		for _, line := range strings.Split(string(pOut), "\n") {
			if strings.HasPrefix(line, "??") {
				filePath := strings.TrimSpace(line[2:])
				if filePath == "" || isKratisPlatformPath(filePath) {
					continue
				}
				fullPath := filepath.Join(workspace, filePath)
				var content []byte
				oversized := false
				if !isImageFile(filePath) {
					info, statErr := os.Stat(fullPath)
					if statErr != nil || !info.Mode().IsRegular() {
						continue
					}
					if info.Size() > maxDiffTextBytes {
						oversized = true
					} else {
						var err error
						content, err = os.ReadFile(fullPath) //nolint:gosec
						if err != nil {
							continue
						}
						if len(content) > maxDiffTextBytes {
							oversized = true
						}
					}
				}
				var sb strings.Builder
				fmt.Fprintf(&sb, "diff --git a/%s b/%s\n", filePath, filePath)
				sb.WriteString("new file mode 100644\n")
				sb.WriteString("--- /dev/null\n")
				fmt.Fprintf(&sb, "+++ b/%s\n", filePath)
				if isImageFile(filePath) || oversized {
					fmt.Fprintf(&sb, "Binary files /dev/null and b/%s differ\n", filePath)
				} else {
					patch := syntheticNewFilePatch(content)
					if sb.Len()+len(patch) > maxDiffTextSectionBytes {
						fmt.Fprintf(&sb, "Binary files /dev/null and b/%s differ\n", filePath)
					} else {
						sb.WriteString(patch)
					}
				}
				if !strings.HasSuffix(sb.String(), "\n") {
					sb.WriteString("\n")
				}
				sections[filePath] = sb.String()
			}
		}
	}

	manifestFiles := []GitDiffManifestFile{}
	shaToSection := make(map[string]string)

	for _, file := range summary.Files {
		secText := sections[file.Path]
		secBytes := []byte(secText)
		h := sha256.Sum256(secBytes)
		secSha := hex.EncodeToString(h[:])
		shaToSection[secSha] = secText

		oldImageSha := ""
		newImageSha := ""
		if file.IsImage {
			if oldBytes, ok := readDiffBaseImage(workspace, summary.BaseCommit, file.Path, file.Status); ok {
				oldImageSha = addImageSection(shaToSection, oldBytes)
			}
			if newBytes, ok := readDiffHeadImage(workspace, file.Path, file.Status); ok {
				newImageSha = addImageSection(shaToSection, newBytes)
			}
		}

		manifestFiles = append(manifestFiles, GitDiffManifestFile{
			Path:                 file.Path,
			Status:               file.Status,
			Additions:            file.Additions,
			Deletions:            file.Deletions,
			IsCollapsedByDefault: file.IsCollapsedByDefault,
			Sha:                  secSha,
			Size:                 len(secBytes),
			IsImage:              file.IsImage,
			MimeType:             file.MimeType,
			OldImageSha:          oldImageSha,
			NewImageSha:          newImageSha,
		})
	}

	// Sort manifestFiles by Path for stable manifestDigest calculation
	sort.Slice(manifestFiles, func(i, j int) bool {
		return manifestFiles[i].Path < manifestFiles[j].Path
	})

	var mdBuilder strings.Builder
	mdBuilder.WriteString(summary.BaseCommit)
	mdBuilder.WriteString("\n")
	for _, f := range manifestFiles {
		mdBuilder.WriteString(f.Path)
		mdBuilder.WriteString("\x00")
		mdBuilder.WriteString(string(f.Status))
		mdBuilder.WriteString("\x00")
		mdBuilder.WriteString(f.Sha)
		mdBuilder.WriteString("\x00")
		mdBuilder.WriteString(f.OldImageSha)
		mdBuilder.WriteString("\x00")
		mdBuilder.WriteString(f.NewImageSha)
		mdBuilder.WriteString("\n")
	}
	mHash := sha256.Sum256([]byte(mdBuilder.String()))
	manifestDigest := hex.EncodeToString(mHash[:])

	manifestParams := DiffManifestParams{
		BaseCommit:         summary.BaseCommit,
		HeadCommit:         summary.HeadCommit,
		TotalAdditions:     summary.TotalAdditions,
		TotalDeletions:     summary.TotalDeletions,
		ManifestDigest:     manifestDigest,
		HasUnpushedChanges: computeHasUnpushedChanges(workspace, baseBranch, summary.BaseCommit, summary.HeadCommit),
		Files:              manifestFiles,
	}

	return summary, manifestParams, shaToSection, nil
}

type diffPushState struct {
	manifest DiffManifestParams
	sections map[string]string // sha -> section data
	seq      uint64
}

// queueDiffPush serializes diff pushes so the latest full workspace state is
// always the one being sent.
func (c *Client) queueDiffPush(manifest DiffManifestParams, sections map[string]string) {
	c.diffMu.Lock()
	c.diffSeq++
	c.pendingDiff = &diffPushState{manifest: manifest, sections: sections, seq: c.diffSeq}
	if !c.pushingDiff {
		c.pushingDiff = true
		go c.diffPushLoop()
	}
	c.diffMu.Unlock()
}

// syncDiffSections performs the incremental manifest-driven diff upload.
func (c *Client) syncDiffSections(manifest DiffManifestParams, sections map[string]string) error {
	resp, err := c.sendRequest("env.diff_manifest", manifest)
	if err != nil {
		return err
	}
	if resp.Error != nil {
		return fmt.Errorf("control plane rejected diff_manifest: code=%d message=%q", resp.Error.Code, resp.Error.Message)
	}

	var mResult DiffManifestResult
	if err := json.Unmarshal(resp.Result, &mResult); err != nil {
		return fmt.Errorf("unmarshal diff_manifest result: %w", err)
	}

	if mResult.Status == DiffManifestStatusCommitted {
		return nil
	}

	// Send missing sections in chunks
	encodings := diffSectionEncodings(manifest)
	var partsToSend []DiffSectionPart
	for _, sha := range mResult.Missing {
		data, ok := sections[sha]
		if !ok {
			continue
		}
		chunks := chunkString(data, maxOutputChunkBytes)
		for idx, chunk := range chunks {
			partsToSend = append(partsToSend, DiffSectionPart{
				Sha:       sha,
				PartIndex: idx,
				PartCount: len(chunks),
				Data:      chunk,
				Encoding:  encodings[sha],
			})
		}
	}

	// Batch parts so no single frame exceeds 4MB
	batchBytes := 0
	var currentBatch []DiffSectionPart
	for _, part := range partsToSend {
		partLen := len(part.Data)
		if len(currentBatch) > 0 && batchBytes+partLen > maxOutputChunkBytes {
			pResp, pErr := c.sendRequest("env.diff_sections", DiffSectionsParams{
				ExecutionID:    manifest.ExecutionID,
				ManifestDigest: manifest.ManifestDigest,
				Parts:          currentBatch,
			})
			if pErr != nil {
				return pErr
			}
			if pResp.Error != nil {
				return fmt.Errorf("diff_sections rejected: %d %s", pResp.Error.Code, pResp.Error.Message)
			}
			currentBatch = nil
			batchBytes = 0
		}
		currentBatch = append(currentBatch, part)
		batchBytes += partLen
	}
	if len(currentBatch) > 0 {
		pResp, pErr := c.sendRequest("env.diff_sections", DiffSectionsParams{
			ExecutionID:    manifest.ExecutionID,
			ManifestDigest: manifest.ManifestDigest,
			Parts:          currentBatch,
		})
		if pErr != nil {
			return pErr
		}
		if pResp.Error != nil {
			return fmt.Errorf("diff_sections rejected: %d %s", pResp.Error.Code, pResp.Error.Message)
		}
	}

	// Re-check manifest to commit
	finalResp, finalErr := c.sendRequest("env.diff_manifest", manifest)
	if finalErr != nil {
		return finalErr
	}
	if finalResp.Error != nil {
		return fmt.Errorf("control plane rejected second diff_manifest: code=%d message=%q", finalResp.Error.Code, finalResp.Error.Message)
	}
	return nil
}

// diffPushLoop drains the pending diff slot, retrying with backoff until the
// latest full state is acknowledged. Terminal failures (frames over the byte
// limit) drop the push; the control plane keeps its previous copy and the next
// trigger or (re)registration delivers a fresh state.
func (c *Client) diffPushLoop() {
	defer func() {
		c.diffMu.Lock()
		c.pushingDiff = false
		c.diffMu.Unlock()
	}()
	backoff := c.Timeouts.DiffRetryInitialDelay
	for {
		c.diffMu.Lock()
		state := c.pendingDiff
		c.pendingDiff = nil
		c.diffMu.Unlock()
		if state == nil {
			return
		}

		err := c.syncDiffSections(state.manifest, state.sections)
		if err != nil {
			var fte *frameTooLargeError
			if errors.As(err, &fte) {
				log.Printf("[DIFF] dropped env.diff_manifest push: %v", err)
				continue
			}
			log.Printf("[DIFF] diff push failed, will retry: %v", err)
			c.diffMu.Lock()
			// Only put the failed state back if nothing newer was queued while
			// it was in flight; a newer full-state emit supersedes it.
			if c.pendingDiff == nil && state.seq == c.diffSeq {
				c.pendingDiff = state
			}
			c.diffMu.Unlock()

			time.Sleep(backoff)
			if backoff < c.Timeouts.DiffRetryMaxDelay {
				backoff *= 2
				if backoff > c.Timeouts.DiffRetryMaxDelay {
					backoff = c.Timeouts.DiffRetryMaxDelay
				}
			}
			continue
		}
		backoff = c.Timeouts.DiffRetryInitialDelay
	}
}

// pushDiffManifestSync computes and synchronously pushes the current diff state,
// blocking until the control plane commits the manifest. Called from
// SendComplete so the terminal diff lands before env.complete. On failure the
// state is queued for background retries so the copy still converges.
func (c *Client) pushDiffManifestSync() {
	c.mu.Lock()
	execID := c.currentExecutionID
	c.mu.Unlock()
	if execID == "" {
		return
	}
	baseBranch := c.diffBaseBranch()

	_, manifest, sections, err := c.buildDiffSections(baseBranch)
	if err != nil {
		log.Printf("[DIFF] Unable to compute terminal diff manifest for execution %s: %v", execID, err)
		return
	}
	manifest.ExecutionID = execID

	if syncErr := c.syncDiffSections(manifest, sections); syncErr != nil {
		log.Printf("[DIFF] terminal diff push failed, queued for retry: %v", syncErr)
		c.queueDiffPush(manifest, sections)
	}
}

// syntheticNewFilePatch renders an untracked file as a full-file addition hunk
// so it can be displayed even though it has no base version to diff against.
func syntheticNewFilePatch(content []byte) string {
	rawContent := strings.TrimSuffix(string(content), "\r\n")
	rawContent = strings.TrimSuffix(rawContent, "\n")
	var b strings.Builder
	lineCount := 0
	if len(rawContent) > 0 {
		lineCount = strings.Count(rawContent, "\n") + 1
	}
	_, _ = fmt.Fprintf(&b, "@@ -0,0 +1,%d @@\n", lineCount)
	if lineCount == 0 {
		return b.String()
	}
	start := 0
	for {
		idx := strings.IndexByte(rawContent[start:], '\n')
		if idx < 0 {
			b.WriteString("+" + strings.TrimSuffix(rawContent[start:], "\r") + "\n")
			break
		}
		line := rawContent[start : start+idx]
		b.WriteString("+" + strings.TrimSuffix(line, "\r") + "\n")
		start += idx + 1
	}
	return b.String()
}

// ExecuteReadFileSlice reads a line range from a workspace file.
func (c *Client) ExecuteReadFileSlice(params ReadFileSliceParams, reqID interface{}) {
	workspace := c.resolveWorkspace()
	cleanRelPath := filepath.Clean(params.Path)
	if strings.HasPrefix(cleanRelPath, "..") || filepath.IsAbs(params.Path) {
		c.sendErrorResponse(reqID, -32602, "Invalid path: outside workspace", params.Path)
		return
	}
	fullPath := filepath.Join(workspace, cleanRelPath)
	content, err := os.ReadFile(fullPath) //nolint:gosec
	if err != nil {
		c.sendErrorResponse(reqID, -32000, "File not found or unreadable", err.Error())
		return
	}

	lines := strings.Split(string(content), "\n")
	totalLines := len(lines)
	if totalLines > 0 && lines[totalLines-1] == "" && strings.HasSuffix(string(content), "\n") {
		totalLines--
	}

	start := params.StartLine
	end := params.EndLine

	if start < 1 {
		start = 1
	}
	if end > totalLines {
		end = totalLines
	}
	if start > end || totalLines == 0 {
		c.sendSuccessResponse(reqID, ReadFileSliceResult{
			Path:      params.Path,
			StartLine: start,
			Lines:     []string{},
		})
		return
	}

	cleanLines := lines[:totalLines]
	slice := cleanLines[start-1 : end]
	c.sendSuccessResponse(reqID, ReadFileSliceResult{
		Path:      params.Path,
		StartLine: start,
		Lines:     slice,
	})
}

// ExecuteGitPush creates the delta commit, rebases onto the remote feature and
// target branches when they moved, and pushes to remote origin using the git
// environment and credentials established during sandbox initialization.
//
// The delta commit is created BEFORE any rebase so that:
//   - first publish: the whole change set is squashed onto the target branch;
//   - republish: only the changes since the last pushed tip are folded into one
//     commit (previous pushed commits stay in the branch history).
//
// Rebases replay the delta commit as a regular commit. On conflict the rebase
// is aborted, the branch is left at its pre-rebase state, and a REBASE_CONFLICT
// error is sent so the control plane can escalate to the agent.
// ExecuteGitPush forwards to ExecuteGitPublish for the updated publish flow.
func (c *Client) ExecuteGitPush(params GitPushParams, reqID interface{}) {
	c.ExecuteGitPublish(params, reqID)
}

// ExecuteGitSetRemote attaches a newly created remote repository as origin and
// seeds its default branch from the repository root commit.
//
// Provisioning initialises a new repository with an empty "Initial commit", so
// that commit is the only local content before the agent starts. Pushing it to
// the remote default branch gives git_push a resolvable origin/<defaultBranch>
// base without importing any agent work into the default branch.
func (c *Client) ExecuteGitSetRemote(params GitSetRemoteParams, reqID interface{}) {
	remoteURL := strings.TrimSpace(params.RemoteURL)
	if remoteURL == "" {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32602, "Invalid parameters", "remoteUrl is required")
		}
		return
	}

	defaultBranch := strings.TrimSpace(params.DefaultBranch)
	if defaultBranch == "" {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32602, "Invalid parameters", "defaultBranch is required")
		}
		return
	}

	cmdEnv := append(os.Environ(), "GIT_TERMINAL_PROMPT=0")
	workspace := c.resolveWorkspace()

	c.reassertCredentialConfig()

	// Replace any stale origin left by a previous attempt so the push below
	// cannot target the wrong host.
	removeCmd := exec.Command("git", "remote", "remove", "origin") //nolint:gosec
	removeCmd.Dir = workspace
	removeCmd.Env = cmdEnv
	_ = removeCmd.Run()

	addCmd := exec.Command("git", "remote", "add", "origin", remoteURL) //nolint:gosec
	addCmd.Dir = workspace
	addCmd.Env = cmdEnv
	if out, err := addCmd.CombinedOutput(); err != nil {
		log.Printf("git remote add origin failed: %v, output: %s", err, string(out))
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to configure remote origin", string(out))
		}
		return
	}

	rootCmd := exec.Command("git", "rev-list", "--max-parents=0", "HEAD") //nolint:gosec
	rootCmd.Dir = workspace
	rootCmd.Env = cmdEnv
	rootOut, rootErr := rootCmd.Output()
	if rootErr != nil {
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Unable to resolve the repository root commit", rootErr.Error())
		}
		return
	}
	seedCommit := strings.TrimSpace(string(rootOut))
	if idx := strings.IndexByte(seedCommit, '\n'); idx != -1 {
		seedCommit = strings.TrimSpace(seedCommit[:idx])
	}

	// The remote was created empty, so seeding the default branch needs no force.
	pushCmd := exec.Command("git", "push", "origin", seedCommit+":refs/heads/"+defaultBranch) //nolint:gosec
	pushCmd.Dir = workspace
	pushCmd.Env = cmdEnv
	if out, err := pushCmd.CombinedOutput(); err != nil {
		log.Printf("git push seed to %s failed: %v, output: %s", defaultBranch, err, string(out))
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to seed the remote default branch", string(out))
		}
		return
	}

	fetchCmd := exec.Command("git", "fetch", "origin") //nolint:gosec
	fetchCmd.Dir = workspace
	fetchCmd.Env = cmdEnv
	if out, err := fetchCmd.CombinedOutput(); err != nil {
		log.Printf("git fetch origin after set_remote failed (continuing): %v, output: %s", err, string(out))
	}

	if reqID != nil {
		c.sendSuccessResponse(reqID, GitSetRemoteResult{
			Status:        "success",
			DefaultBranch: defaultBranch,
			SeedCommit:    seedCommit,
		})
	}
}

func (c *Client) stageAll(workspace string, cmdEnv []string, reqID interface{}) bool {
	addCmd := exec.Command("git", "add", "-A") //nolint:gosec
	addCmd.Dir = workspace
	addCmd.Env = cmdEnv
	if out, err := addCmd.CombinedOutput(); err != nil {
		log.Printf("git add -A failed: %v, output: %s", err, string(out))
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to stage changes", string(out))
		}
		return false
	}
	resetCmd := exec.Command("git", "reset", "-q", "--", ".kratis") //nolint:gosec
	resetCmd.Dir = workspace
	resetCmd.Env = cmdEnv
	if out, err := resetCmd.CombinedOutput(); err != nil {
		log.Printf("git reset .kratis failed: %v, output: %s", err, string(out))
		if reqID != nil {
			c.sendErrorResponse(reqID, -32000, "Failed to exclude platform state", string(out))
		}
		return false
	}
	return true
}

// hasStagedChanges reports whether the index differs from HEAD.
func (c *Client) hasStagedChanges(workspace string, cmdEnv []string) bool {
	diffCached := exec.Command("git", "diff", "--cached", "--quiet") //nolint:gosec
	diffCached.Dir = workspace
	diffCached.Env = cmdEnv
	return diffCached.Run() != nil
}

// commitWithMessage commits the staged changes, ignoring the git "nothing to
// commit" noise when the staging area matches HEAD.
func (c *Client) commitWithMessage(workspace string, cmdEnv []string, commitMessage string, reqID interface{}) bool {
	commitCmd := exec.Command("git", "commit", "-m", commitMessage) //nolint:gosec
	commitCmd.Dir = workspace
	commitCmd.Env = cmdEnv
	if out, err := commitCmd.CombinedOutput(); err != nil {
		if !strings.Contains(string(out), "nothing to commit") {
			log.Printf("git commit failed: %v, output: %s", err, string(out))
			if reqID != nil {
				c.sendErrorResponse(reqID, -32000, "Failed to commit changes", string(out))
			}
			return false
		}
	}
	return true
}

// rebaseOnto replays the current branch onto ref, skipping when ref is already
// an ancestor. On conflict the rebase is aborted (restoring the pre-rebase
// branch state) and a REBASE_CONFLICT error is sent so the control plane can
// escalate to the agent for a rebase & retest cycle.
func (c *Client) rebaseOnto(workspace string, cmdEnv []string, ref string, reqID interface{}) bool {
	isAncestor := exec.Command("git", "merge-base", "--is-ancestor", ref, "HEAD") //nolint:gosec
	isAncestor.Dir = workspace
	isAncestor.Env = cmdEnv
	if err := isAncestor.Run(); err == nil {
		return true
	}

	rebaseCmd := exec.Command("git", "rebase", ref) //nolint:gosec
	rebaseCmd.Dir = workspace
	rebaseCmd.Env = cmdEnv
	if out, err := rebaseCmd.CombinedOutput(); err != nil {
		log.Printf("git rebase %s failed: %v, output: %s", ref, err, string(out))
		abortCmd := exec.Command("git", "rebase", "--abort") //nolint:gosec
		abortCmd.Dir = workspace
		abortCmd.Env = cmdEnv
		if abortOut, abortErr := abortCmd.CombinedOutput(); abortErr != nil {
			log.Printf("git rebase --abort failed: %v, output: %s", abortErr, string(abortOut))
		}
		if reqID != nil {
			c.sendErrorResponse(reqID, -32001, "REBASE_CONFLICT: "+ref, string(out))
		}
		return false
	}
	return true
}
