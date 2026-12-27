package rpc

import (
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestGitObservePublish_CleanAndRebase(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	client := newTestClient(t, workDir)

	// 1. Initial checkout state: base SHA should be recorded
	// Make an uncommitted file
	featureFile := filepath.Join(workDir, "feature.txt")
	if err := os.WriteFile(featureFile, []byte("feature work line 1\nline 2\n"), 0600); err != nil {
		t.Fatalf("Failed to write feature file: %v", err)
	}

	// Also make a file in .kratis that should be ignored
	kratisDir := filepath.Join(workDir, ".kratis")
	_ = os.MkdirAll(kratisDir, 0750)
	_ = os.WriteFile(filepath.Join(kratisDir, "internal.json"), []byte("{}"), 0600)

	// Connect test server
	received := make(chan []byte, 10)
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			received <- msg
		}
	})
	defer srv.Close()

	client.serverURL = wsURL(srv)
	conn, _, err := websocket.DefaultDialer.Dial(wsURL(srv), nil)
	if err != nil {
		t.Fatalf("Dial error: %v", err)
	}
	defer func() { _ = conn.Close() }()
	client.wsConn = conn

	// 2. Observe publish
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-test-1",
		HeadBranch:  "kratis/test-branch",
	}, "req-obs-1")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse observe response: %v, raw: %s", err, string(data))
		}
		res := resp.Result
		if res.DefaultBranch != "main" {
			t.Errorf("Expected defaultBranch=main, got %s", res.DefaultBranch)
		}
		if !res.DefaultIsAncestorOfHead {
			t.Errorf("Expected defaultIsAncestorOfHead=true")
		}
		if res.IncomingCommitCount != 0 {
			t.Errorf("Expected incomingCommitCount=0, got %d", res.IncomingCommitCount)
		}
		if !res.HasUncommittedChanges {
			t.Errorf("Expected hasUncommittedChanges=true")
		}
		if res.ChangeSet.Additions != 2 {
			t.Errorf("Expected 2 additions, got %d", res.ChangeSet.Additions)
		}
		// Ensure .kratis is not in files
		for _, f := range res.ChangeSet.Files {
			if strings.HasPrefix(f.Path, ".kratis") {
				t.Errorf(".kratis file leaked into changeset: %s", f.Path)
			}
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for observe response")
	}

	// 3. Advance origin/main with another commit to simulate upstream change
	otherWorkDir, _ := os.MkdirTemp("", "kratis-git-upstream-*")
	defer func() { _ = os.RemoveAll(otherWorkDir) }()
	cloneCmd := exec.Command("git", "clone", bareDir, otherWorkDir)
	_ = cloneCmd.Run()
	_ = exec.Command("git", "-C", otherWorkDir, "config", "user.name", "Upstream").Run()
	_ = exec.Command("git", "-C", otherWorkDir, "config", "user.email", "upstream@kratis.ai").Run()
	_ = os.WriteFile(filepath.Join(otherWorkDir, "upstream.txt"), []byte("upstream change\n"), 0600)
	_ = exec.Command("git", "-C", otherWorkDir, "add", ".").Run()
	_ = exec.Command("git", "-C", otherWorkDir, "commit", "-m", "upstream commit").Run()
	_ = exec.Command("git", "-C", otherWorkDir, "push", "origin", "main").Run()

	// Observe again: should show incomingCommitCount = 1
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-test-1",
	}, "req-obs-2")

	var newDefaultSha string
	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		_ = json.Unmarshal(data, &resp)
		if resp.Result.IncomingCommitCount != 1 {
			t.Errorf("Expected incomingCommitCount=1, got %d", resp.Result.IncomingCommitCount)
		}
		newDefaultSha = resp.Result.DefaultSha
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for second observe response")
	}

	// 4. Rebase onto origin/main
	client.ExecuteGitRebase(GitRebaseParams{
		DefaultBranch: "main",
	}, "req-reb-1")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitRebaseResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse rebase response: %v, raw: %s", err, string(data))
		}
		if resp.Result.NewBaseSha != newDefaultSha {
			t.Errorf("Expected newBaseSha=%s, got %s", newDefaultSha, resp.Result.NewBaseSha)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for rebase response")
	}

	// Verify uncommitted file survived rebase
	content, err := os.ReadFile(featureFile)
	if err != nil || !strings.Contains(string(content), "feature work line 1") {
		t.Fatalf("Uncommitted changes were lost during rebase: %v", err)
	}

	// 6. Publish with squash=true succeeds
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    "kratis/test-branch",
		DefaultBranch: "main",
		CommitMessage: "feat: squashed feature",
		CreateBranch:  true,
		Squash:        true,
	}, "req-pub-2")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitPushResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse publish response: %v, raw: %s", err, string(data))
		}
		if resp.Result.Status != "success" {
			t.Errorf("Expected status=success, got %s", resp.Result.Status)
		}
		if resp.Result.CommitSha == "" {
			t.Errorf("Expected non-empty commitSha")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for publish success")
	}

	// 7. After publish, the target branch has no delta to push
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-test-1",
		HeadBranch:  "kratis/test-branch",
	}, "req-obs-3")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse post-publish observe response: %v, raw: %s", err, string(data))
		}
		if resp.Result.CommitCount != 0 {
			t.Errorf("Expected no unpushed commits, got %d", resp.Result.CommitCount)
		}
		if resp.Result.HasUncommittedChanges {
			t.Errorf("Expected hasUncommittedChanges=false after publish")
		}
		if resp.Result.HasUnpushedChanges {
			t.Errorf("Expected hasUnpushedChanges=false after publish")
		}
		if len(resp.Result.ChangeSet.Files) != 1 || resp.Result.ChangeSet.Files[0].Path != "feature.txt" {
			t.Errorf("Expected whole-feature diff with feature.txt after publish, got %v", resp.Result.ChangeSet.Files)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for post-publish observe response")
	}

	// 8. A later uncommitted change flips hasUnpushedChanges=true while keeping the whole-feature diff
	deltaPath := filepath.Join(workDir, "delta.txt")
	if err := os.WriteFile(deltaPath, []byte("delta line\n"), 0600); err != nil {
		t.Fatalf("Failed to write delta file: %v", err)
	}

	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-test-1",
		HeadBranch:  "kratis/test-branch",
	}, "req-obs-4")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse delta observe response: %v, raw: %s", err, string(data))
		}
		if resp.Result.CommitCount != 0 {
			t.Errorf("Expected no unpushed commits, got %d", resp.Result.CommitCount)
		}
		if !resp.Result.HasUncommittedChanges {
			t.Errorf("Expected hasUncommittedChanges=true")
		}
		if !resp.Result.HasUnpushedChanges {
			t.Errorf("Expected hasUnpushedChanges=true")
		}
		if len(resp.Result.ChangeSet.Files) != 2 {
			t.Fatalf("Expected whole-feature diff (feature.txt + delta.txt), got %v", resp.Result.ChangeSet.Files)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for delta observe response")
	}
}

func TestComputeChangeSetStats_InvalidBaseReturnsError(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	client := newTestClient(t, workDir)
	_, err := client.computeChangeSetStats(workDir, os.Environ(), "fc645f37dadbb7812fed2699ea0197126adbb164")
	if err == nil {
		t.Fatal("Expected an error for an invalid base commit, got nil")
	}
}

func TestGitObservePublish_AgentRebaseClearsIncomingWithStalePersistedBase(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/agent-rebased"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "work.txt"), []byte("agent work\n"), 0600); err != nil {
		t.Fatalf("Failed to write work.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "work.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: agent work")

	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	if err := os.WriteFile(filepath.Join(upstreamDir, "upstream.txt"), []byte("upstream\n"), 0600); err != nil {
		t.Fatalf("Failed to write upstream.txt: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "upstream.txt")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: upstream change")
	runGitCmd(t, upstreamDir, "push", "origin", "main")

	runGitCmd(t, workDir, "fetch", "origin")
	runGitCmd(t, workDir, "rebase", "origin/main")

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-agent-rebased",
		HeadBranch:  branch,
	}, "req-agent-rebased")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("Failed to parse observe response: %v, raw: %s", err, string(data))
		}
		if resp.Result.IncomingCommitCount != 0 {
			t.Errorf("Expected incomingCommitCount=0 after agent rebase onto origin/main, got %d", resp.Result.IncomingCommitCount)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for observe response")
	}
}

func TestExecuteGitPublish_AgentRebaseWithStalePersistedBasePublishes(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/agent-publish"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "work.txt"), []byte("agent work\n"), 0600); err != nil {
		t.Fatalf("Failed to write work.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "work.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: agent work")

	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	if err := os.WriteFile(filepath.Join(upstreamDir, "upstream.txt"), []byte("upstream\n"), 0600); err != nil {
		t.Fatalf("Failed to write upstream.txt: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "upstream.txt")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: upstream change")
	runGitCmd(t, upstreamDir, "push", "origin", "main")

	runGitCmd(t, workDir, "fetch", "origin")
	runGitCmd(t, workDir, "rebase", "origin/main")
	if err := os.WriteFile(filepath.Join(workDir, "local.txt"), []byte("local delta\n"), 0600); err != nil {
		t.Fatalf("Failed to write local.txt: %v", err)
	}

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    branch,
		CommitMessage: "feat: publish after rebase",
		Squash:        true,
		DefaultBranch: "main",
		CreateBranch:  true,
		ExecutionID:   "exec-agent-publish",
	}, "req-agent-publish")

	result := awaitGitPushResult(t, received)
	if result.BranchName != branch {
		t.Errorf("Expected publish to branch %q, got %q", branch, result.BranchName)
	}
	files := gitOutput(t, bareDir, "diff", "--name-only", "main.."+branch)
	for _, expected := range []string{"work.txt", "local.txt"} {
		if !strings.Contains(files, expected) {
			t.Errorf("Expected %s on the published branch, got %q", expected, files)
		}
	}
	if strings.Contains(files, "upstream.txt") {
		t.Errorf("Upstream change must not be part of the published delta, got %q", files)
	}
}

func TestDeriveNewBranchName_FailsWhenRemoteListingFails(t *testing.T) {
	workDir := t.TempDir()
	client := newTestClient(t, workDir)

	name, err := client.deriveNewBranchName(workDir, os.Environ(), "exec-no-remote", "feat/x")
	if err == nil {
		t.Fatalf("Expected an error when origin cannot be listed, got branch %q", name)
	}
	if name != "" {
		t.Errorf("Expected no branch name on failure, got %q", name)
	}
	if !strings.Contains(err.Error(), "output:") || !strings.Contains(err.Error(), "fatal:") {
		t.Errorf("Expected git's stderr diagnostic in the error, got %q", err.Error())
	}
}

func TestExecuteGitPublish_RebasedBranchReplacesStaleRemoteTipWithoutUnrebasing(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	// Seed an upstream file that a later main commit will delete, plus a shared file.
	if err := os.WriteFile(filepath.Join(workDir, "obsolete.md"), []byte("to delete on main\n"), 0600); err != nil {
		t.Fatalf("write obsolete.md: %v", err)
	}
	runGitCmd(t, workDir, "add", "obsolete.md")
	runGitCmd(t, workDir, "commit", "-m", "chore: seed obsolete.md")
	runGitCmd(t, workDir, "push", "origin", "main")

	const branch = "feat/rebased-pr"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "feature.txt"), []byte("feature v1\n"), 0600); err != nil {
		t.Fatalf("write feature.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "feature.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: initial PR")
	runGitCmd(t, workDir, "push", "-u", "origin", branch)

	// Advance main from another clone (deleting obsolete.md and editing README.md).
	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	runGitCmd(t, upstreamDir, "rm", "obsolete.md")
	if err := os.WriteFile(filepath.Join(upstreamDir, "README.md"), []byte("upstream readme\n"), 0600); err != nil {
		t.Fatalf("write upstream README.md: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "README.md")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: upstream delete and edit")
	runGitCmd(t, upstreamDir, "push", "origin", "main")
	newMainSha := gitOutput(t, upstreamDir, "rev-parse", "main")

	// Agent rebases locally onto origin/main without touching origin/<branch>.
	runGitCmd(t, workDir, "fetch", "origin")
	runGitCmd(t, workDir, "rebase", "origin/main")
	rebasedHead := gitOutput(t, workDir, "rev-parse", "HEAD")

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID: "exec-rebased-pr",
		HeadBranch:  branch,
	}, "req-obs-rebased")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("parse observe: %v", err)
		}
		if resp.Result.IncomingCommitCount != 0 {
			t.Errorf("Expected incomingCommitCount=0, got %d", resp.Result.IncomingCommitCount)
		}
		if !resp.Result.HasUnpushedChanges {
			t.Errorf("Expected hasUnpushedChanges=true after rebase")
		}
		if resp.Result.CommitCount != 1 {
			t.Errorf("Expected commitCount=1, got %d", resp.Result.CommitCount)
		}
		if len(resp.Result.ChangeSet.Files) != 1 || resp.Result.ChangeSet.Files[0].Path != "feature.txt" {
			t.Errorf("Expected only feature.txt in observe changeSet, got %+v", resp.Result.ChangeSet.Files)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for observe response")
	}

	// Publish with squash=true must keep the branch on top of newMainSha and never un-rebase.
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    branch,
		CommitMessage: "feat: initial PR",
		Squash:        true,
		DefaultBranch: "main",
		Force:         true,
		ExecutionID:   "exec-rebased-pr",
	}, "req-pub-rebased")

	result := awaitGitPushResult(t, received)
	if result.CommitSha == "" {
		t.Fatal("Expected non-empty commitSha")
	}
	if !gitIsAncestor(workDir, os.Environ(), newMainSha, result.CommitSha) {
		t.Errorf("Expected published commit %s to remain rebased onto %s (rebased HEAD was %s)", result.CommitSha, newMainSha, rebasedHead)
	}
	remoteFiles := gitOutput(t, bareDir, "diff", "--name-only", "main.."+branch)
	if strings.TrimSpace(remoteFiles) != "feature.txt" {
		t.Errorf("Expected only feature.txt on remote branch, got %q", remoteFiles)
	}
}

func TestExecuteGitPublish_SameBaseExternalCommitPreservedWithSquashedLocalCommits(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/external-commit"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "base.txt"), []byte("base\n"), 0600); err != nil {
		t.Fatalf("write base.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "base.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: initial")
	runGitCmd(t, workDir, "push", "-u", "origin", branch)

	// Reviewer pushes an external commit on the same target base.
	reviewerDir := t.TempDir()
	runGitCmd(t, reviewerDir, "clone", "-b", branch, bareDir, ".")
	runGitCmd(t, reviewerDir, "config", "user.name", "Reviewer")
	runGitCmd(t, reviewerDir, "config", "user.email", "reviewer@kratis.ai")
	if err := os.WriteFile(filepath.Join(reviewerDir, "review.txt"), []byte("review fix\n"), 0600); err != nil {
		t.Fatalf("write review.txt: %v", err)
	}
	runGitCmd(t, reviewerDir, "add", "review.txt")
	runGitCmd(t, reviewerDir, "commit", "-m", "fix: reviewer adjustment")
	runGitCmd(t, reviewerDir, "push", "origin", branch)

	// Agent adds two local commits without pulling reviewer's commit first.
	for _, name := range []string{"local1.txt", "local2.txt"} {
		if err := os.WriteFile(filepath.Join(workDir, name), []byte("local "+name+"\n"), 0600); err != nil {
			t.Fatalf("write %s: %v", name, err)
		}
		runGitCmd(t, workDir, "add", name)
		runGitCmd(t, workDir, "commit", "-m", "feat: "+name)
	}

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    branch,
		CommitMessage: "feat: squashed local delta",
		Squash:        true,
		DefaultBranch: "main",
		Force:         true,
		ExecutionID:   "exec-external-commit",
	}, "req-pub-external")

	_ = awaitGitPushResult(t, received)
	subjects := gitOutput(t, bareDir, "log", "--format=%s", "main.."+branch)
	if !strings.Contains(subjects, "fix: reviewer adjustment") {
		t.Errorf("Expected reviewer commit to be preserved, got:\n%s", subjects)
	}
	if !strings.Contains(subjects, "feat: squashed local delta") {
		t.Errorf("Expected squashed local delta commit, got:\n%s", subjects)
	}
	count := gitOutput(t, bareDir, "rev-list", "--count", "main.."+branch)
	if count != "3" {
		t.Errorf("Expected 3 commits (initial + reviewer + squashed local delta), got %s:\n%s", count, subjects)
	}
}

func TestExecuteGitPublish_FailedRebaseRestoresPrePublishHeadAndWorkingTree(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/rollback-check"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "README.md"), []byte("local feature\n"), 0600); err != nil {
		t.Fatalf("write README.md: %v", err)
	}
	runGitCmd(t, workDir, "add", "README.md")
	runGitCmd(t, workDir, "commit", "-m", "feat: local commit")
	prePublishHead := gitOutput(t, workDir, "rev-parse", "HEAD")

	if err := os.WriteFile(filepath.Join(workDir, "uncommitted.txt"), []byte("keep me\n"), 0600); err != nil {
		t.Fatalf("write uncommitted.txt: %v", err)
	}
	advanceMainOnBare(t, bareDir, "# Conflicting upstream change\n")

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    branch,
		CommitMessage: "feat: squashed commit",
		Squash:        true,
		DefaultBranch: "main",
		CreateBranch:  true,
		ExecutionID:   "exec-rollback",
	}, "req-rollback")

	var errEnv jsonRpcErrorEnvelope
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case data := <-received:
			if err := json.Unmarshal(data, &errEnv); err == nil && errEnv.Error.Code == -32001 {
				goto checked
			}
		case <-time.After(50 * time.Millisecond):
		}
	}
	t.Fatal("Expected REBASE_CONFLICT error response")
checked:
	if !strings.Contains(errEnv.Error.Message, "REBASE_CONFLICT") {
		t.Fatalf("Expected REBASE_CONFLICT, got %q", errEnv.Error.Message)
	}
	if gotHead := gitOutput(t, workDir, "rev-parse", "HEAD"); gotHead != prePublishHead {
		t.Errorf("Expected HEAD to be restored to %s after failed publish, got %s", prePublishHead, gotHead)
	}
	content, err := os.ReadFile(filepath.Join(workDir, "uncommitted.txt"))
	if err != nil || string(content) != "keep me\n" {
		t.Errorf("Expected uncommitted working-tree edit to be preserved, got %q (err=%v)", string(content), err)
	}
}

func TestExecuteGitPublish_FailedPushRestoresPrePublishHeadAndBranch(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	// Work on main with one local commit plus an uncommitted file; ask publish to
	// target a feature branch, and reject the push at the remote hook so fetch
	// succeeds but git push fails.
	if err := os.WriteFile(filepath.Join(workDir, "committed.txt"), []byte("committed\n"), 0600); err != nil {
		t.Fatalf("write committed.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "committed.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: committed")
	prePublishHead := gitOutput(t, workDir, "rev-parse", "HEAD")

	if err := os.WriteFile(filepath.Join(workDir, "dirty.txt"), []byte("keep me\n"), 0600); err != nil {
		t.Fatalf("write dirty.txt: %v", err)
	}

	hookPath := filepath.Join(bareDir, "hooks", "pre-receive")
	if err := os.WriteFile(hookPath, []byte("#!/bin/sh\necho 'hook rejected' >&2\nexit 1\n"), 0700); err != nil {
		t.Fatalf("write pre-receive hook: %v", err)
	}

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    "feat/rejected-push",
		CommitMessage: "feat: squashed",
		Squash:        true,
		DefaultBranch: "main",
		CreateBranch:  true,
		ExecutionID:   "exec-failed-push",
	}, "req-failed-push")

	var errEnv jsonRpcErrorEnvelope
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case data := <-received:
			if err := json.Unmarshal(data, &errEnv); err == nil && errEnv.Error.Code == -32000 {
				goto checked
			}
		case <-time.After(50 * time.Millisecond):
		}
	}
	t.Fatal("Expected push failure error response")
checked:
	if !strings.Contains(errEnv.Error.Message, "Failed to push branch to remote") {
		t.Fatalf("Expected push failure message, got %q", errEnv.Error.Message)
	}
	if gotBranch := gitOutput(t, workDir, "branch", "--show-current"); gotBranch != "main" {
		t.Errorf("Expected original branch 'main' to be restored, got %q", gotBranch)
	}
	if gotHead := gitOutput(t, workDir, "rev-parse", "HEAD"); gotHead != prePublishHead {
		t.Errorf("Expected HEAD %s to be restored after failed push, got %s", prePublishHead, gotHead)
	}
	content, err := os.ReadFile(filepath.Join(workDir, "dirty.txt"))
	if err != nil || string(content) != "keep me\n" {
		t.Errorf("Expected uncommitted dirty.txt to remain intact, got %q (err=%v)", string(content), err)
	}
}

func TestGitObservePublish_DeletedBranchWithStaleTrackingRefReportsUnpushedWork(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/closed-without-merge"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "feature.txt"), []byte("feature\n"), 0600); err != nil {
		t.Fatalf("write feature.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "feature.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: unmerged work")
	runGitCmd(t, workDir, "push", "-u", "origin", branch)
	branchHead := gitOutput(t, workDir, "rev-parse", "HEAD")
	runGitCmd(t, workDir, "push", "origin", ":"+branch)
	// Simulate a fetch that did not prune: the branch is gone from origin but
	// refs/remotes/origin/<branch> still points at HEAD.
	runGitCmd(t, workDir, "update-ref", "refs/remotes/origin/"+branch, branchHead)

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID:  "exec-closed-branch",
		HeadBranch:   branch,
		TargetBranch: "main",
	}, "req-closed-branch")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("parse observe: %v", err)
		}
		if resp.Result.CommitCount != 1 {
			t.Errorf("Expected one unpushed commit for a deleted unmerged branch, got %d", resp.Result.CommitCount)
		}
		if !resp.Result.HasUnpushedChanges {
			t.Errorf("Expected hasUnpushedChanges=true for a deleted unmerged branch")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for observe response")
	}
}

func TestGitObservePublish_RebaseMergedBranchReportsNoUnpushedWork(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/rebase-merged"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "feature.txt"), []byte("feature\n"), 0600); err != nil {
		t.Fatalf("write feature.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "feature.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: merged work")
	runGitCmd(t, workDir, "push", "-u", "origin", branch)

	// Rebase-merge the patch onto main from another clone, then delete the branch.
	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	runGitCmd(t, upstreamDir, "cherry-pick", "origin/"+branch)
	// Change the commit identity so the rebase-merge produces a new SHA; otherwise
	// cherry-pick can recreate the identical commit and this is not a rebase.
	runGitCmd(t, upstreamDir, "commit", "--amend", "--no-edit", "-m", "feat: merged work (upstream)")
	runGitCmd(t, upstreamDir, "push", "origin", "main")
	runGitCmd(t, upstreamDir, "push", "origin", ":"+branch)

	runGitCmd(t, workDir, "fetch", "origin")

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitObservePublish(GitObservePublishParams{
		ExecutionID:  "exec-rebase-merged",
		HeadBranch:   branch,
		TargetBranch: "main",
	}, "req-rebase-merged")

	select {
	case data := <-received:
		var resp jsonRpcSuccessEnvelope[GitObservePublishResult]
		if err := json.Unmarshal(data, &resp); err != nil {
			t.Fatalf("parse observe: %v", err)
		}
		if resp.Result.CommitCount != 0 {
			t.Errorf("Expected no unpushed commits after rebase-merge, got %d", resp.Result.CommitCount)
		}
		if resp.Result.HasUnpushedChanges {
			t.Errorf("Expected hasUnpushedChanges=false after rebase-merge")
		}
		if len(resp.Result.ChangeSet.Files) == 0 {
			t.Errorf("Expected the merged feature diff to remain in changeSet: %+v", resp.Result)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("Timeout waiting for observe response")
	}
}

func TestExecuteGitPublish_FailedPushAfterRebaseRestoresPrePublishTree(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	const branch = "feat/restore-after-rebase"
	runGitCmd(t, workDir, "checkout", "-b", branch)
	if err := os.WriteFile(filepath.Join(workDir, "feature.txt"), []byte("feature\n"), 0600); err != nil {
		t.Fatalf("write feature.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "feature.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: local commit")
	prePublishHead := gitOutput(t, workDir, "rev-parse", "HEAD")

	if err := os.WriteFile(filepath.Join(workDir, "dirty.txt"), []byte("keep me\n"), 0600); err != nil {
		t.Fatalf("write dirty.txt: %v", err)
	}

	// Advance origin/main with an unrelated upstream file; publish will rebase
	// onto it successfully before the push is rejected.
	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	if err := os.WriteFile(filepath.Join(upstreamDir, "upstream.txt"), []byte("upstream\n"), 0600); err != nil {
		t.Fatalf("write upstream.txt: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "upstream.txt")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: upstream")
	runGitCmd(t, upstreamDir, "push", "origin", "main")

	hookPath := filepath.Join(bareDir, "hooks", "pre-receive")
	if err := os.WriteFile(hookPath, []byte("#!/bin/sh\necho 'hook rejected' >&2\nexit 1\n"), 0700); err != nil {
		t.Fatalf("write pre-receive hook: %v", err)
	}

	client, received := connectedGitClient(t, workDir)
	client.ExecuteGitPublish(GitPushParams{
		BranchName:    branch,
		CommitMessage: "feat: squashed",
		Squash:        true,
		DefaultBranch: "main",
		CreateBranch:  true,
		ExecutionID:   "exec-restore-after-rebase",
	}, "req-restore-after-rebase")

	var errEnv jsonRpcErrorEnvelope
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case data := <-received:
			if err := json.Unmarshal(data, &errEnv); err == nil && errEnv.Error.Code == -32000 {
				goto checked
			}
		case <-time.After(50 * time.Millisecond):
		}
	}
	t.Fatal("Expected push failure error response")
checked:
	if gotBranch := gitOutput(t, workDir, "branch", "--show-current"); gotBranch != branch {
		t.Errorf("Expected original branch %q to be restored, got %q", branch, gotBranch)
	}
	if gotHead := gitOutput(t, workDir, "rev-parse", "HEAD"); gotHead != prePublishHead {
		t.Errorf("Expected HEAD %s to be restored after failed push, got %s", prePublishHead, gotHead)
	}
	if _, err := os.Stat(filepath.Join(workDir, "upstream.txt")); err == nil {
		t.Errorf("Expected upstream.txt to be removed from the restored working tree")
	}
	content, err := os.ReadFile(filepath.Join(workDir, "dirty.txt"))
	if err != nil || string(content) != "keep me\n" {
		t.Errorf("Expected uncommitted dirty.txt to survive, got %q (err=%v)", string(content), err)
	}
	status := gitOutput(t, workDir, "status", "--porcelain")
	if strings.Contains(status, "upstream.txt") {
		t.Errorf("Upstream deltas leaked into restored status: %s", status)
	}
}

func observePublishResult(
	t *testing.T,
	client *Client,
	received chan []byte,
	params GitObservePublishParams,
	reqID string,
) GitObservePublishResult {
	t.Helper()
	client.ExecuteGitObservePublish(params, reqID)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case data := <-received:
			var response JsonRpcResponse
			if err := json.Unmarshal(data, &response); err != nil {
				continue
			}
			if response.Error != nil {
				t.Fatalf("git_observe_publish failed: [%d] %s: %v", response.Error.Code, response.Error.Message, response.Error.Data)
			}
			var envelope jsonRpcSuccessEnvelope[GitObservePublishResult]
			if err := json.Unmarshal(data, &envelope); err == nil && envelope.Result.DefaultBranch != "" {
				return envelope.Result
			}
		case <-time.After(50 * time.Millisecond):
		}
	}
	t.Fatal("Timed out waiting for git_observe_publish response")
	return GitObservePublishResult{}
}

func pushUpstreamChange(t *testing.T, bareDir string, mutate func(dir string)) {
	t.Helper()
	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	mutate(upstreamDir)
	runGitCmd(t, upstreamDir, "add", "-A")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: upstream change")
	runGitCmd(t, upstreamDir, "push", "origin", "main")
}

func writeWorkspaceFile(t *testing.T, dir, name, content string) {
	t.Helper()
	target := filepath.Join(dir, name)
	if parent := filepath.Dir(target); parent != "." {
		if err := os.MkdirAll(parent, 0750); err != nil {
			t.Fatalf("mkdir for %s: %v", name, err)
		}
	}
	if err := os.WriteFile(target, []byte(content), 0600); err != nil {
		t.Fatalf("write %s: %v", name, err)
	}
}

func commitWorkspaceFile(t *testing.T, dir, name, content, message string) {
	t.Helper()
	writeWorkspaceFile(t, dir, name, content)
	runGitCmd(t, dir, "add", name)
	runGitCmd(t, dir, "commit", "-m", message)
}

func TestRebaseVerdict_NoIncomingCommitsIsNotNeededWithoutSimulation(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	client, received := connectedGitClient(t, workDir)
	client.supportsMergeTreeWriteTree = func(string, []string) bool {
		t.Fatal("merge-tree probe must not run when there are no incoming commits")
		return false
	}

	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-no-incoming",
		HeadBranch:  "feature",
	}, "req-no-incoming")
	if result.RebaseVerdict != RebaseVerdictNotNeeded {
		t.Errorf("Expected verdict NOT_NEEDED, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
	if result.LocalCommitCount != 0 {
		t.Errorf("Expected localCommitCount=0, got %d", result.LocalCommitCount)
	}
}

func TestRebaseVerdict_NonOverlappingUpstreamChangeIsMechanical(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	writeWorkspaceFile(t, workDir, "README.md", "# Local uncommitted\n")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "upstream.txt", "upstream\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-mechanical",
		HeadBranch:  "feature",
	}, "req-mechanical")
	if result.IncomingCommitCount != 1 {
		t.Fatalf("Expected incomingCommitCount=1, got %d", result.IncomingCommitCount)
	}
	if result.RebaseVerdict != RebaseVerdictMechanical {
		t.Errorf("Expected verdict MECHANICAL, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_LocalCommitConflictIsAgent(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	commitWorkspaceFile(t, workDir, "README.md", "# Local change\n", "feat: local")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "README.md", "# Upstream change\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-commit-conflict",
		HeadBranch:  "feature",
	}, "req-commit-conflict")
	if result.IncomingCommitCount != 1 {
		t.Fatalf("Expected incomingCommitCount=1, got %d", result.IncomingCommitCount)
	}
	if result.RebaseVerdict != RebaseVerdictAgent {
		t.Errorf("Expected verdict AGENT, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 1 || result.RebaseConflictPaths[0] != "README.md" {
		t.Errorf("Expected conflict paths [README.md], got %v", result.RebaseConflictPaths)
	}
	if result.LocalCommitCount != 1 {
		t.Errorf("Expected localCommitCount=1, got %d", result.LocalCommitCount)
	}
}

func TestRebaseVerdict_UncommittedConflictIsAgent(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	writeWorkspaceFile(t, workDir, "README.md", "# Local change\n")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "README.md", "# Upstream change\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-worktree-conflict",
		HeadBranch:  "feature",
	}, "req-worktree-conflict")
	if result.RebaseVerdict != RebaseVerdictAgent {
		t.Errorf("Expected verdict AGENT, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 1 || result.RebaseConflictPaths[0] != "README.md" {
		t.Errorf("Expected conflict paths [README.md], got %v", result.RebaseConflictPaths)
	}
	if result.LocalCommitCount != 0 {
		t.Errorf("Expected localCommitCount=0, got %d", result.LocalCommitCount)
	}
}

func TestRebaseVerdict_UntrackedAddAddIsAgent(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	writeWorkspaceFile(t, workDir, "new.txt", "local untracked\n")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "new.txt", "upstream added\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-untracked-conflict",
		HeadBranch:  "feature",
	}, "req-untracked-conflict")
	if result.RebaseVerdict != RebaseVerdictAgent {
		t.Errorf("Expected verdict AGENT, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 1 || result.RebaseConflictPaths[0] != "new.txt" {
		t.Errorf("Expected conflict paths [new.txt], got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_RevertedLocalCommitsReplayCleanly(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	writeWorkspaceFile(t, workDir, "shared.txt", "a\nb\nc\nd\ne\n")
	runGitCmd(t, workDir, "add", "shared.txt")
	runGitCmd(t, workDir, "commit", "-m", "chore: base shared")
	runGitCmd(t, workDir, "push", "origin", "main")

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	commitWorkspaceFile(t, workDir, "README.md", "# Local change\n", "feat: local")
	commitWorkspaceFile(t, workDir, "README.md", "# Initial Readme\n", "revert: local")
	// Keep a final shared-file delta so pre-filter enters the replay path.
	commitWorkspaceFile(t, workDir, "shared.txt", "local a\nb\nc\nd\ne\n", "chore: shared")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "shared.txt", "a\nb\nc\nd\nupstream e\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-reverted-clean",
		HeadBranch:  "feature",
	}, "req-reverted-clean")
	if result.LocalCommitCount != 3 {
		t.Fatalf("Expected localCommitCount=3, got %d", result.LocalCommitCount)
	}
	if result.RebaseVerdict != RebaseVerdictMechanical {
		t.Errorf("Expected verdict MECHANICAL, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_SequentialReplayConflictEvenWhenTipStateMatchesBase(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	commitWorkspaceFile(t, workDir, "README.md", "# Local change\n", "feat: local")
	// Revert README back to base while adding a shared-file delta so pre-filter enters replay.
	commitWorkspaceFile(t, workDir, "README.md", "# Initial Readme\n", "revert: local")
	commitWorkspaceFile(t, workDir, "shared.txt", "local line\n", "chore: shared")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "README.md", "# Upstream change\n")
		writeWorkspaceFile(t, dir, "shared.txt", "upstream line\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-sequential-conflict",
		HeadBranch:  "feature",
	}, "req-sequential-conflict")
	if result.RebaseVerdict != RebaseVerdictAgent {
		t.Errorf("Expected verdict AGENT from sequential replay, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 1 || result.RebaseConflictPaths[0] != "README.md" {
		t.Errorf("Expected conflict paths [README.md], got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_IgnoresKratisPlatformPaths(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	commitWorkspaceFile(t, workDir, ".kratis/config.json", "{\"local\":true}\n", "chore: local kratis")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, ".kratis/config.json", "{\"upstream\":true}\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-kratis-ignored",
		HeadBranch:  "feature",
	}, "req-kratis-ignored")
	if result.RebaseVerdict != RebaseVerdictMechanical {
		t.Errorf("Expected verdict MECHANICAL ignoring .kratis, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_ReplayChainAboveCapIsUnknown(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	for i := 0; i < maxRebaseReplayCommits; i++ {
		runGitCmd(t, workDir, "commit", "--allow-empty", "-m", "empty")
	}
	commitWorkspaceFile(t, workDir, "README.md", "# Local change\n", "feat: local")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "README.md", "# Upstream change\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-replay-cap",
		HeadBranch:  "feature",
	}, "req-replay-cap")
	if result.LocalCommitCount != maxRebaseReplayCommits+1 {
		t.Fatalf("Expected localCommitCount=%d, got %d", maxRebaseReplayCommits+1, result.LocalCommitCount)
	}
	if result.RebaseVerdict != RebaseVerdictUnknown {
		t.Errorf("Expected verdict UNKNOWN above replay cap, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
}

func TestRebaseVerdict_UpstreamRenameConflictIsAgent(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	writeWorkspaceFile(t, workDir, "source.txt", "line1\nline2\nline3\nline4\nline5\n")
	runGitCmd(t, workDir, "add", "source.txt")
	runGitCmd(t, workDir, "commit", "-m", "chore: add source")
	runGitCmd(t, workDir, "push", "origin", "main")

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	writeWorkspaceFile(t, workDir, "source.txt", "line1\nlocal\nline3\nline4\nline5\n")
	runGitCmd(t, workDir, "add", "source.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: edit source")
	pushUpstreamChange(t, bareDir, func(dir string) {
		runGitCmd(t, dir, "mv", "source.txt", "renamed.txt")
		writeWorkspaceFile(t, dir, "renamed.txt", "line1\nupstream\nline3\nline4\nline5\n")
	})

	client, received := connectedGitClient(t, workDir)
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-rename-conflict",
		HeadBranch:  "feature",
	}, "req-rename-conflict")
	if result.IncomingCommitCount != 1 {
		t.Fatalf("Expected incomingCommitCount=1, got %d", result.IncomingCommitCount)
	}
	if result.RebaseVerdict != RebaseVerdictAgent {
		t.Errorf("Expected verdict AGENT for rename conflict, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 1 || result.RebaseConflictPaths[0] != "renamed.txt" {
		t.Errorf("Expected conflict paths [renamed.txt], got %v", result.RebaseConflictPaths)
	}
}

func TestRunGitMergeTree_SeparatesStderrFromStdout(t *testing.T) {
	fakeDir := t.TempDir()
	script := `#!/bin/sh
if [ "$FAKE_CONFLICT" = "1" ]; then
  echo "warning: noisy stderr" >&2
  printf '100644 1111111111111111111111111111111111111111 1\tconflict.txt\n'
  printf '100644 2222222222222222222222222222222222222222 2\tconflict.txt\n'
  printf '100644 3333333333333333333333333333333333333333 3\tconflict.txt\n'
  exit 1
fi
echo "warning: noisy stderr" >&2
echo "0123456789012345678901234567890123456789"
`
	if err := os.WriteFile(filepath.Join(fakeDir, "git"), []byte(script), 0o755); err != nil {
		t.Fatalf("write fake git: %v", err)
	}
	t.Setenv("PATH", fakeDir+string(os.PathListSeparator)+os.Getenv("PATH"))
	workspace := t.TempDir()

	tree, conflicts, conflicted, err := runGitMergeTree(
		workspace, append(os.Environ(), "FAKE_CONFLICT=0"), "base", "ours", "theirs")
	if err != nil {
		t.Fatalf("clean merge-tree failed: %v", err)
	}
	if conflicted {
		t.Fatalf("Expected clean merge-tree, got conflict paths %v", conflicts)
	}
	if tree != "0123456789012345678901234567890123456789" {
		t.Errorf("Expected tree from stdout, got %q", tree)
	}

	_, conflicts, conflicted, err = runGitMergeTree(
		workspace, append(os.Environ(), "FAKE_CONFLICT=1"), "base", "ours", "theirs")
	if err != nil {
		t.Fatalf("conflicting merge-tree failed: %v", err)
	}
	if !conflicted {
		t.Fatal("Expected conflicted merge-tree")
	}
	if len(conflicts) != 1 || conflicts[0] != "conflict.txt" {
		t.Errorf("Expected conflict paths [conflict.txt], got %v", conflicts)
	}
}

func TestRebaseVerdict_MergeTreeUnsupportedIsUnknown(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feature")
	commitWorkspaceFile(t, workDir, "README.md", "# Local change\n", "feat: local")
	pushUpstreamChange(t, bareDir, func(dir string) {
		writeWorkspaceFile(t, dir, "README.md", "# Upstream change\n")
	})

	client, received := connectedGitClient(t, workDir)
	client.supportsMergeTreeWriteTree = func(string, []string) bool { return false }
	result := observePublishResult(t, client, received, GitObservePublishParams{
		ExecutionID: "exec-unsupported",
		HeadBranch:  "feature",
	}, "req-unsupported")
	if result.RebaseVerdict != RebaseVerdictUnknown {
		t.Errorf("Expected verdict UNKNOWN without merge-tree --write-tree, got %q", result.RebaseVerdict)
	}
	if len(result.RebaseConflictPaths) != 0 {
		t.Errorf("Expected no conflict paths, got %v", result.RebaseConflictPaths)
	}
}
