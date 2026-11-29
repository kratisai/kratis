package rpc

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func TestIncrementalDiffSync_ManifestAndSectionsFlow(t *testing.T) {
	dir := setupTestGitRepo(t)
	defer func() { _ = os.RemoveAll(dir) }()

	var mu sync.Mutex
	manifestReceived := 0
	sectionsReceived := 0
	storedBlobs := make(map[string]bool)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			t.Errorf("upgrade error: %v", err)
			return
		}
		defer func() { _ = conn.Close() }()

		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if err := json.Unmarshal(msg, &req); err != nil {
				continue
			}

			switch req.Method {
			case "env.register":
				res, _ := json.Marshal(RegisterResult{Type: "env_register", Status: "registered", EnvironmentID: "env-1"})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: res, ID: req.ID})
			case "env.diff_manifest":
				paramsBytes, _ := json.Marshal(req.Params)
				var params DiffManifestParams
				_ = json.Unmarshal(paramsBytes, &params)
				mu.Lock()
				manifestReceived++
				var missing []string
				for _, f := range params.Files {
					if !storedBlobs[f.Sha] {
						missing = append(missing, f.Sha)
					}
				}
				status := DiffManifestStatusCommitted
				if len(missing) > 0 {
					status = DiffManifestStatusIncomplete
				}
				mu.Unlock()

				res, _ := json.Marshal(DiffManifestResult{
					Type:    DiffManifestResultTypeEnvDiffManifest,
					Status:  status,
					Missing: missing,
				})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: res, ID: req.ID})
			case "env.diff_sections":
				paramsBytes, _ := json.Marshal(req.Params)
				var params DiffSectionsParams
				_ = json.Unmarshal(paramsBytes, &params)
				mu.Lock()
				sectionsReceived++
				for _, p := range params.Parts {
					storedBlobs[p.Sha] = true
				}
				mu.Unlock()

				res, _ := json.Marshal(DiffSectionsResult{
					Type:    DiffSectionsResultTypeEnvDiffSections,
					Status:  DiffSectionsStatusStored,
					Missing: []string{},
				})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: res, ID: req.ID})
			}
		}
	}))
	defer srv.Close()

	client := connectClient(t, wsURL(srv), "token")
	defer client.Close()
	setTestClientTimeouts(client)
	client.workspace = dir
	client.currentExecutionID = "exec-sync"
	client.baseBranch = "HEAD"
	errChan := make(chan error, 1)
	go client.readLoop(errChan)

	if err := os.WriteFile(filepath.Join(dir, "change.txt"), []byte("diff content\n"), 0600); err != nil {
		t.Fatalf("write file: %v", err)
	}

	client.pushDiffManifestSync()

	time.Sleep(100 * time.Millisecond)

	mu.Lock()
	mCount := manifestReceived
	sCount := sectionsReceived
	mu.Unlock()

	if mCount < 2 {
		t.Errorf("expected at least 2 manifest requests (initial check + final commit), got %d", mCount)
	}
	if sCount < 1 {
		t.Errorf("expected at least 1 sections request, got %d", sCount)
	}
}

func TestManifestDigestChangesOnContentEdit(t *testing.T) {
	dir := setupTestGitRepo(t)
	defer func() { _ = os.RemoveAll(dir) }()

	client := newTestClient(t, dir)

	filePath := filepath.Join(dir, "README.md")
	if err := os.WriteFile(filePath, []byte("# Edit 1\n"), 0600); err != nil {
		t.Fatalf("write edit 1: %v", err)
	}

	_, m1, _, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("build 1: %v", err)
	}

	if err := os.WriteFile(filePath, []byte("# Edit 2\n"), 0600); err != nil {
		t.Fatalf("write edit 2: %v", err)
	}

	_, m2, _, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("build 2: %v", err)
	}

	if m1.ManifestDigest == m2.ManifestDigest {
		t.Errorf("manifestDigest must change when file content changes, got same: %s", m1.ManifestDigest)
	}
}

func TestBuildDiffSections_HasUnpushedChangesTracksLocalAndRemoteState(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	client := newTestClient(t, workDir)
	client.baseBranch = "main"

	// Clean checkout on main: nothing unpushed.
	_, cleanManifest, _, err := client.buildDiffSections("main")
	if err != nil {
		t.Fatalf("clean buildDiffSections: %v", err)
	}
	if cleanManifest.HasUnpushedChanges {
		t.Fatalf("expected HasUnpushedChanges=false on clean main")
	}

	// Branch and commit locally without pushing: unpushed.
	runGitCmd(t, workDir, "checkout", "-b", "feat/direct-push")
	if err := os.WriteFile(filepath.Join(workDir, "feature.txt"), []byte("hello\n"), 0600); err != nil {
		t.Fatalf("write feature.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "feature.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: local commit")

	_, localManifest, _, err := client.buildDiffSections("main")
	if err != nil {
		t.Fatalf("local commit buildDiffSections: %v", err)
	}
	if !localManifest.HasUnpushedChanges {
		t.Fatalf("expected HasUnpushedChanges=true for unpushed local commit")
	}

	// Direct agent push updates origin/feat/direct-push locally: no longer unpushed,
	// while the diff manifest itself still shows the feature work against main.
	runGitCmd(t, workDir, "push", "origin", "feat/direct-push")
	_, pushedManifest, _, err := client.buildDiffSections("main")
	if err != nil {
		t.Fatalf("pushed buildDiffSections: %v", err)
	}
	if pushedManifest.HasUnpushedChanges {
		t.Fatalf("expected HasUnpushedChanges=false after direct git push")
	}
	if len(pushedManifest.Files) != 1 || pushedManifest.Files[0].Path != "feature.txt" {
		t.Fatalf("expected feature.txt to remain in diff files, got %+v", pushedManifest.Files)
	}
	if pushedManifest.ManifestDigest != localManifest.ManifestDigest {
		t.Fatalf("expected manifestDigest to remain stable across git push")
	}

	// Rebase-merge the commit onto main from another clone and prune origin/feat/direct-push:
	// merge-base stays behind, but git cherry sees the commit is already in origin/main.
	upstreamDir := t.TempDir()
	runGitCmd(t, upstreamDir, "clone", bareDir, ".")
	runGitCmd(t, upstreamDir, "config", "user.name", "Upstream")
	runGitCmd(t, upstreamDir, "config", "user.email", "upstream@kratis.ai")
	if err := os.WriteFile(filepath.Join(upstreamDir, "other.txt"), []byte("other\n"), 0600); err != nil {
		t.Fatalf("write other.txt: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "other.txt")
	runGitCmd(t, upstreamDir, "commit", "-m", "chore: unrelated upstream")
	if err := os.WriteFile(filepath.Join(upstreamDir, "feature.txt"), []byte("hello\n"), 0600); err != nil {
		t.Fatalf("write rebased feature.txt: %v", err)
	}
	runGitCmd(t, upstreamDir, "add", "feature.txt")
	runGitCmd(t, upstreamDir, "commit", "-m", "feat: local commit")
	runGitCmd(t, upstreamDir, "push", "origin", "main")
	runGitCmd(t, upstreamDir, "push", "origin", ":feat/direct-push")

	runGitCmd(t, workDir, "fetch", "--prune", "origin")
	_, mergedManifest, _, err := client.buildDiffSections("main")
	if err != nil {
		t.Fatalf("merged buildDiffSections: %v", err)
	}
	if mergedManifest.HasUnpushedChanges {
		t.Fatalf("expected HasUnpushedChanges=false when commit is already rebase-merged into origin/main")
	}

	// Subsequent new edit after merge flips HasUnpushedChanges back to true.
	if err := os.WriteFile(filepath.Join(workDir, "followup.txt"), []byte("next\n"), 0600); err != nil {
		t.Fatalf("write followup.txt: %v", err)
	}
	_, followupManifest, _, err := client.buildDiffSections("main")
	if err != nil {
		t.Fatalf("followup buildDiffSections: %v", err)
	}
	if !followupManifest.HasUnpushedChanges {
		t.Fatalf("expected HasUnpushedChanges=true when new local edits exist after merge")
	}
}

func TestTriggerDiffCheck_EmitsOnCleanTreeGitPush(t *testing.T) {
	bareDir, workDir := setupTestGitRepoWithRemote(t)
	defer func() {
		_ = os.RemoveAll(bareDir)
		_ = os.RemoveAll(workDir)
	}()

	runGitCmd(t, workDir, "checkout", "-b", "feat/trigger-on-push")
	if err := os.WriteFile(filepath.Join(workDir, "a.txt"), []byte("a\n"), 0600); err != nil {
		t.Fatalf("write a.txt: %v", err)
	}
	runGitCmd(t, workDir, "add", "a.txt")
	runGitCmd(t, workDir, "commit", "-m", "feat: commit")

	client, received := connectedGitClient(t, workDir)
	client.currentExecutionID = "exec-trigger-push"
	client.Timeouts.DiffDebouncePeriod = 10 * time.Millisecond
	client.baseBranch = "main"

	client.TriggerDiffCheck()
	first := captureDiffManifest(t, received)
	if !first.HasUnpushedChanges {
		t.Fatalf("expected initial TriggerDiffCheck to report HasUnpushedChanges=true")
	}

	// Clean working tree before and after push: TriggerDiffCheck must still emit
	// because refs/remotes/origin/feat/trigger-on-push changed.
	runGitCmd(t, workDir, "push", "origin", "feat/trigger-on-push")
	client.TriggerDiffCheck()
	second := captureDiffManifest(t, received)
	if second.HasUnpushedChanges {
		t.Fatalf("expected post-push TriggerDiffCheck to report HasUnpushedChanges=false")
	}
}
