package rpc

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/gorilla/websocket"
)

func TestImageFileDetectionAndMimeTypes(t *testing.T) {
	cases := map[string]string{
		"a.png":      "image/png",
		"a.PNG":      "image/png",
		"a.apng":     "image/apng",
		"a.jpg":      "image/jpeg",
		"a.jpeg":     "image/jpeg",
		"a.jpe":      "image/jpeg",
		"a.webp":     "image/webp",
		"a.svg":      "image/svg+xml",
		"a.gif":      "image/gif",
		"a.avif":     "image/avif",
		"a.ico":      "image/x-icon",
		"a.cur":      "image/x-icon",
		"a.bmp":      "image/bmp",
		"dir/a.JPEG": "image/jpeg",
	}
	for path, want := range cases {
		if !isImageFile(path) {
			t.Errorf("isImageFile(%q) = false, want true", path)
		}
		got, ok := imageMimeType(path)
		if !ok || got != want {
			t.Errorf("imageMimeType(%q) = %q, %v; want %q, true", path, got, ok, want)
		}
	}
	for _, path := range []string{"a.txt", "a.ts", "png", "a.png.bak", "a.tiff", "a.heic", "a.jxl"} {
		if isImageFile(path) {
			t.Errorf("isImageFile(%q) = true, want false", path)
		}
	}
}

func setupImageDiffRepo(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	runGit := func(args ...string) {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = dir
		cmd.Env = append(os.Environ(),
			"GIT_AUTHOR_NAME=Test",
			"GIT_AUTHOR_EMAIL=test@kratis.ai",
			"GIT_COMMITTER_NAME=Test",
			"GIT_COMMITTER_EMAIL=test@kratis.ai",
		)
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v failed: %v, out: %s", args, err, string(out))
		}
	}
	runGit("init")
	runGit("config", "user.name", "Test")
	runGit("config", "user.email", "test@kratis.ai")
	write := func(path string, data []byte) {
		t.Helper()
		full := filepath.Join(dir, filepath.FromSlash(path))
		if err := os.MkdirAll(filepath.Dir(full), 0o750); err != nil {
			t.Fatalf("mkdir %s: %v", path, err)
		}
		if err := os.WriteFile(full, data, 0o600); err != nil {
			t.Fatalf("write %s: %v", path, err)
		}
	}
	write("README.md", []byte("# repo\n"))
	write("assets/logo.png", []byte("old-png-bytes"))
	write("assets/icon.jpg", []byte("jpeg-bytes-initial"))
	write("assets/old.gif", []byte("gif-bytes-initial"))
	write("assets/vector.svg", []byte("<svg viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\"/></svg>"))
	runGit("add", ".")
	runGit("commit", "-m", "initial images")
	return dir
}

func TestBuildDiffSections_ExtractsImageBlobsAndMetadata(t *testing.T) {
	dir := setupImageDiffRepo(t)
	client := newTestClient(t, dir)

	// Modify a tracked PNG, modify SVG, delete GIF, add untracked WebP and ICO.
	if err := os.WriteFile(filepath.Join(dir, "assets/logo.png"), []byte("new-png-bytes-longer"), 0o600); err != nil {
		t.Fatalf("write png: %v", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "assets/vector.svg"), []byte("<svg viewBox=\"0 0 20 20\"><circle r=\"5\"/></svg>"), 0o600); err != nil {
		t.Fatalf("write svg: %v", err)
	}
	if err := os.Remove(filepath.Join(dir, "assets/old.gif")); err != nil {
		t.Fatalf("remove gif: %v", err)
	}
	webp := []byte("RIFF....WEBP-new-image")
	if err := os.WriteFile(filepath.Join(dir, "assets/photo.webp"), webp, 0o600); err != nil {
		t.Fatalf("write webp: %v", err)
	}
	ico := []byte{0, 0, 1, 0, 1, 0, 16, 16}
	if err := os.WriteFile(filepath.Join(dir, "assets/favicon.ico"), ico, 0o600); err != nil {
		t.Fatalf("write ico: %v", err)
	}

	_, manifest, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	files := map[string]GitDiffManifestFile{}
	for _, f := range manifest.Files {
		files[f.Path] = f
	}
	if len(files) != 5 {
		t.Fatalf("expected 5 changed image files, got %d: %+v", len(files), manifest.Files)
	}

	sha := func(data []byte) string {
		sum := sha256.Sum256(data)
		return hex.EncodeToString(sum[:])
	}
	decodeSection := func(sectionSha string) []byte {
		t.Helper()
		encoded, ok := sections[sectionSha]
		if !ok {
			t.Fatalf("section %s missing", sectionSha)
		}
		raw, err := base64.StdEncoding.DecodeString(encoded)
		if err != nil {
			t.Fatalf("section %s is not base64: %v", sectionSha, err)
		}
		return raw
	}

	logo := files["assets/logo.png"]
	if !logo.IsImage || logo.MimeType != "image/png" {
		t.Fatalf("logo metadata = %+v", logo)
	}
	if logo.OldImageSha != sha([]byte("old-png-bytes")) || logo.NewImageSha != sha([]byte("new-png-bytes-longer")) {
		t.Fatalf("logo image shas = old %s new %s", logo.OldImageSha, logo.NewImageSha)
	}
	if string(decodeSection(logo.OldImageSha)) != "old-png-bytes" {
		t.Errorf("old logo bytes mismatch")
	}
	if string(decodeSection(logo.NewImageSha)) != "new-png-bytes-longer" {
		t.Errorf("new logo bytes mismatch")
	}

	svg := files["assets/vector.svg"]
	if !svg.IsImage || svg.MimeType != "image/svg+xml" {
		t.Fatalf("svg metadata = %+v", svg)
	}
	if svg.OldImageSha == "" || svg.NewImageSha == "" || svg.OldImageSha == svg.NewImageSha {
		t.Fatalf("svg shas = %+v", svg)
	}
	if _, ok := sections[svg.Sha]; !ok {
		t.Errorf("svg text diff section missing")
	}
	if string(decodeSection(svg.NewImageSha)) != `<svg viewBox="0 0 20 20"><circle r="5"/></svg>` {
		t.Errorf("svg new bytes mismatch")
	}

	gif := files["assets/old.gif"]
	if !gif.IsImage || gif.MimeType != "image/gif" {
		t.Fatalf("gif metadata = %+v", gif)
	}
	if gif.OldImageSha != sha([]byte("gif-bytes-initial")) || gif.NewImageSha != "" {
		t.Fatalf("gif shas = %+v", gif)
	}
	if string(decodeSection(gif.OldImageSha)) != "gif-bytes-initial" {
		t.Errorf("gif old bytes mismatch")
	}

	webpFile := files["assets/photo.webp"]
	if !webpFile.IsImage || webpFile.MimeType != "image/webp" {
		t.Fatalf("webp metadata = %+v", webpFile)
	}
	if webpFile.OldImageSha != "" || webpFile.NewImageSha != sha(webp) {
		t.Fatalf("webp shas = %+v", webpFile)
	}
	if string(decodeSection(webpFile.NewImageSha)) != string(webp) {
		t.Errorf("webp new bytes mismatch")
	}
	webpText := sections[webpFile.Sha]
	if !containsAll(webpText, "Binary files /dev/null", "assets/photo.webp") {
		t.Errorf("untracked image text section should be binary notice, got %q", webpText)
	}
	if containsAll(webpText, "+") {
		// Binary notice contains no synthetic full-file chunk; '+' only appears in header if any.
		if len(webpText) > 0 && containsAll(webpText, "+RIFF") {
			t.Errorf("untracked image must not be synthetic text patch: %q", webpText)
		}
	}

	icoFile := files["assets/favicon.ico"]
	if !icoFile.IsImage || icoFile.MimeType != "image/x-icon" {
		t.Fatalf("ico metadata = %+v", icoFile)
	}
	if icoFile.NewImageSha != sha(ico) {
		t.Errorf("ico new sha mismatch")
	}

	// Changing image bytes must change the manifest digest.
	if err := os.WriteFile(filepath.Join(dir, "assets/photo.webp"), []byte("RIFF....WEBP-changed"), 0o600); err != nil {
		t.Fatalf("rewrite webp: %v", err)
	}
	_, manifest2, _, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections 2: %v", err)
	}
	if manifest.ManifestDigest == manifest2.ManifestDigest {
		t.Errorf("manifest digest must change when image bytes change")
	}
}

func TestBuildDiffSections_RenamedImageProducesDeletedAndAddedEntries(t *testing.T) {
	dir := setupImageDiffRepo(t)
	if err := os.Rename(filepath.Join(dir, "assets/logo.png"), filepath.Join(dir, "assets/renamed-logo.png")); err != nil {
		t.Fatalf("rename logo: %v", err)
	}
	if err := os.WriteFile(filepath.Join(dir, "assets/renamed-logo.png"), []byte("renamed-new-bytes"), 0o600); err != nil {
		t.Fatalf("write renamed logo: %v", err)
	}
	addCmd := exec.Command("git", "add", "-A")
	addCmd.Dir = dir
	if out, err := addCmd.CombinedOutput(); err != nil {
		t.Fatalf("git add -A failed: %v, out: %s", err, string(out))
	}

	client := newTestClient(t, dir)
	_, manifest, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}

	files := map[string]GitDiffManifestFile{}
	for _, f := range manifest.Files {
		if containsAll(f.Path, "=>") {
			t.Fatalf("manifest contains mangled rename path: %q", f.Path)
		}
		files[f.Path] = f
	}
	oldSHA := sha256Hex([]byte("old-png-bytes"))
	newSHA := sha256Hex([]byte("renamed-new-bytes"))
	deleted := files["assets/logo.png"]
	if deleted.Status != GitDiffDeleted || deleted.OldImageSha != oldSHA || deleted.NewImageSha != "" {
		t.Fatalf("deleted rename source = %+v", deleted)
	}
	added := files["assets/renamed-logo.png"]
	if added.Status != GitDiffAdded || added.NewImageSha != newSHA || added.OldImageSha != "" {
		t.Fatalf("added rename destination = %+v", added)
	}
	oldRaw, err := base64.StdEncoding.DecodeString(sections[deleted.OldImageSha])
	if err != nil || string(oldRaw) != "old-png-bytes" {
		t.Fatalf("deleted source image bytes = %q, err=%v", oldRaw, err)
	}
	newRaw, err := base64.StdEncoding.DecodeString(sections[added.NewImageSha])
	if err != nil || string(newRaw) != "renamed-new-bytes" {
		t.Fatalf("added destination image bytes = %q, err=%v", newRaw, err)
	}
}

func TestBuildDiffSections_CapsOversizedImageSections(t *testing.T) {
	dir := setupImageDiffRepo(t)
	oversized := make([]byte, maxDiffImageBytes+1)
	if err := os.WriteFile(filepath.Join(dir, "assets/huge.png"), oversized, 0o600); err != nil {
		t.Fatalf("write oversized image: %v", err)
	}

	client := newTestClient(t, dir)
	_, manifest, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	var huge GitDiffManifestFile
	for _, f := range manifest.Files {
		if f.Path == "assets/huge.png" {
			huge = f
		}
	}
	if !huge.IsImage || huge.OldImageSha != "" || huge.NewImageSha != "" {
		t.Fatalf("oversized image metadata = %+v", huge)
	}
	if len(sections) != 1 {
		t.Fatalf("expected only the binary-notice text section, got %d sections", len(sections))
	}
	if sha := addImageSection(map[string]string{}, oversized); sha != "" {
		t.Fatalf("addImageSection accepted oversized image: %s", sha)
	}
}

func TestBuildDiffSections_CapsOversizedUntrackedText(t *testing.T) {
	dir := setupTestGitRepo(t)
	defer func() { _ = os.RemoveAll(dir) }()

	if err := os.MkdirAll(filepath.Join(dir, "assets"), 0o755); err != nil {
		t.Fatalf("create assets dir: %v", err)
	}
	oversized := bytes.Repeat([]byte("a"), maxDiffTextBytes+1)
	if err := os.WriteFile(filepath.Join(dir, "assets/huge.txt"), oversized, 0o600); err != nil {
		t.Fatalf("write oversized text: %v", err)
	}
	client := newTestClient(t, dir)
	summary, manifest, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	var summaryFile GitDiffSummaryFile
	for _, f := range summary.Files {
		if f.Path == "assets/huge.txt" {
			summaryFile = f
		}
	}
	if summaryFile.Path != "assets/huge.txt" || summaryFile.Additions != 0 || !summaryFile.IsCollapsedByDefault {
		t.Fatalf("oversized untracked text summary = %+v", summaryFile)
	}
	var manifestFile GitDiffManifestFile
	for _, f := range manifest.Files {
		if f.Path == "assets/huge.txt" {
			manifestFile = f
		}
	}
	patch := sections[manifestFile.Sha]
	if strings.Contains(patch, strings.Repeat("a", 1024)) {
		t.Fatalf("oversized untracked text content leaked into patch: %d bytes", len(patch))
	}
	if !strings.Contains(patch, "Binary files /dev/null and b/assets/huge.txt differ") {
		t.Fatalf("expected binary-notice placeholder for oversized text, got %q", patch)
	}
}

func TestBuildDiffSections_CapsSyntheticUntrackedTextSectionSize(t *testing.T) {
	dir := setupTestGitRepo(t)
	defer func() { _ = os.RemoveAll(dir) }()

	if err := os.MkdirAll(filepath.Join(dir, "assets"), 0o755); err != nil {
		t.Fatalf("create assets dir: %v", err)
	}
	content := bytes.Repeat([]byte("\n"), maxDiffTextBytes)
	if err := os.WriteFile(filepath.Join(dir, "assets/newlines.txt"), content, 0o600); err != nil {
		t.Fatalf("write newline text: %v", err)
	}
	client := newTestClient(t, dir)
	_, manifest, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	var manifestFile GitDiffManifestFile
	for _, f := range manifest.Files {
		if f.Path == "assets/newlines.txt" {
			manifestFile = f
		}
	}
	patch := sections[manifestFile.Sha]
	if len(patch) > maxDiffTextSectionBytes {
		t.Fatalf("synthetic text section exceeds cap: %d", len(patch))
	}
	if !strings.Contains(patch, "Binary files /dev/null and b/assets/newlines.txt differ") {
		t.Fatalf("expected binary-notice placeholder for oversized synthetic patch, got %q", patch[:min(len(patch), 200)])
	}
}

func sha256Hex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func containsAll(haystack string, needles ...string) bool {
	for _, needle := range needles {
		found := false
		for i := 0; i+len(needle) <= len(haystack); i++ {
			if haystack[i:i+len(needle)] == needle {
				found = true
				break
			}
		}
		if !found {
			return false
		}
	}
	return true
}

func TestIncrementalDiffSync_ImageSectionsUseBase64Encoding(t *testing.T) {
	dir := setupImageDiffRepo(t)
	if err := os.WriteFile(filepath.Join(dir, "assets/logo.png"), []byte("updated-logo"), 0o600); err != nil {
		t.Fatalf("write png: %v", err)
	}

	var mu sync.Mutex
	stored := map[string][]DiffSectionPart{}
	manifestRequests := 0

	srv := newTestServer(t, func(conn *websocket.Conn) {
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
			case "env.diff_manifest":
				paramsBytes, _ := json.Marshal(req.Params)
				var params DiffManifestParams
				_ = json.Unmarshal(paramsBytes, &params)
				mu.Lock()
				manifestRequests++
				var missing []string
				for _, f := range params.Files {
					if _, ok := stored[f.Sha]; !ok {
						missing = append(missing, f.Sha)
					}
					if f.OldImageSha != "" {
						if _, ok := stored[f.OldImageSha]; !ok {
							missing = append(missing, f.OldImageSha)
						}
					}
					if f.NewImageSha != "" {
						if _, ok := stored[f.NewImageSha]; !ok {
							missing = append(missing, f.NewImageSha)
						}
					}
				}
				mu.Unlock()
				status := DiffManifestStatusCommitted
				if len(missing) > 0 {
					status = DiffManifestStatusIncomplete
				}
				raw, _ := json.Marshal(DiffManifestResult{
					Type:    DiffManifestResultTypeEnvDiffManifest,
					Status:  status,
					Missing: missing,
				})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: raw, ID: req.ID})
			case "env.diff_sections":
				paramsBytes, _ := json.Marshal(req.Params)
				var params DiffSectionsParams
				_ = json.Unmarshal(paramsBytes, &params)
				mu.Lock()
				for _, p := range params.Parts {
					stored[p.Sha] = append(stored[p.Sha], p)
				}
				mu.Unlock()
				raw, _ := json.Marshal(DiffSectionsResult{
					Type:    DiffSectionsResultTypeEnvDiffSections,
					Status:  DiffSectionsStatusStored,
					Missing: []string{},
				})
				_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: raw, ID: req.ID})
			}
		}
	})
	defer srv.Close()

	client := connectClient(t, wsURL(srv), "token")
	defer client.Close()
	client.workspace = dir
	client.stateDir = filepath.Dir(dir)
	client.currentExecutionID = "exec-image-sync"
	client.baseBranch = "HEAD"
	errChan := make(chan error, 1)
	go client.readLoop(errChan)

	localSummary, manifest, _, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	var logo GitDiffManifestFile
	for _, f := range manifest.Files {
		if f.Path == "assets/logo.png" {
			logo = f
		}
	}
	if logo.NewImageSha == "" {
		t.Fatalf("logo missing new image sha in manifest: %+v", manifest.Files)
	}
	_ = localSummary

	if err := client.syncDiffSections(manifest, mustSections(t, client)); err != nil {
		t.Fatalf("syncDiffSections: %v", err)
	}

	mu.Lock()
	defer mu.Unlock()
	if manifestRequests < 2 {
		t.Errorf("expected manifest checked before and after upload, got %d", manifestRequests)
	}
	parts := stored[logo.NewImageSha]
	if len(parts) == 0 {
		t.Fatalf("image blob section %s was not uploaded; stored keys=%v", logo.NewImageSha, stored)
	}
	for _, p := range parts {
		if p.Encoding != "base64" {
			t.Errorf("image part encoding = %q, want base64", p.Encoding)
		}
	}
	encoded := ""
	for _, p := range parts {
		encoded += p.Data
	}
	raw, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil {
		t.Fatalf("decode image part: %v", err)
	}
	if string(raw) != "updated-logo" {
		t.Errorf("uploaded image bytes = %q", raw)
	}
	textParts := stored[logo.Sha]
	if len(textParts) == 0 {
		t.Fatalf("text diff section %s was not uploaded", logo.Sha)
	}
	if textParts[0].Encoding != "" {
		t.Errorf("text part encoding = %q, want empty", textParts[0].Encoding)
	}
}

func mustSections(t *testing.T, client *Client) map[string]string {
	t.Helper()
	_, _, sections, err := client.buildDiffSections("HEAD")
	if err != nil {
		t.Fatalf("buildDiffSections: %v", err)
	}
	return sections
}

func TestExecuteReadFileBytes_ReadsWorkspaceRelativePath(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	root := t.TempDir()
	workspace := filepath.Join(root, "workspace")
	if err := os.MkdirAll(filepath.Join(workspace, "assets"), 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	content := []byte("image-bytes")
	if err := os.WriteFile(filepath.Join(workspace, "assets", "logo.png"), content, 0o600); err != nil {
		t.Fatalf("write: %v", err)
	}
	c.workspace = workspace
	c.stateDir = root

	go c.ExecuteReadFileBytes(ReadFileBytesParams{
		Path:        "assets/logo.png",
		MaxBytes:    1024,
		ExecutionID: "exec-1",
	}, uint64(9101))
	frame := captureNextResponse(t, received)
	resultRaw, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr != nil {
		t.Fatalf("unexpected error: %+v", rpcErr)
	}
	var result ReadFileBytesResult
	if err := json.Unmarshal(resultRaw, &result); err != nil {
		t.Fatalf("decode: %v", err)
	}
	decoded, err := base64.StdEncoding.DecodeString(result.Data)
	if err != nil || string(decoded) != string(content) {
		t.Fatalf("decoded = %q, err=%v", decoded, err)
	}

	// Relative paths without an execution id and traversal paths are rejected.
	for _, params := range []ReadFileBytesParams{
		{Path: "assets/logo.png", MaxBytes: 1024},
		{Path: "../secret.txt", MaxBytes: 1024, ExecutionID: "exec-1"},
	} {
		go c.ExecuteReadFileBytes(params, uint64(9102))
		frame := captureNextResponse(t, received)
		_, rpcErr := decodeResponseFrame(t, frame)
		if rpcErr == nil || rpcErr.Code != -32602 {
			t.Errorf("params %+v: expected invalid params error, got %+v", params, rpcErr)
		}
	}
}
