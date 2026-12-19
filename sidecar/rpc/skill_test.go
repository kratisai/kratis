package rpc

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const testSkillFrontmatter = `---
name: test-skill
description: Write commit subjects in the conventional commits format
---

# Test skill

Do the thing.
`

func writeSkillStagingDir(t *testing.T, description string) string {
	t.Helper()
	dir := t.TempDir()
	content := fmt.Sprintf(`---
name: test-skill
description: %s
---

# Test skill

Do the thing.
`, description)
	if err := os.WriteFile(filepath.Join(dir, "SKILL.md"), []byte(content), 0o600); err != nil {
		t.Fatalf("write SKILL.md: %v", err)
	}
	refs := filepath.Join(dir, "references")
	if err := os.MkdirAll(refs, 0o755); err != nil {
		t.Fatalf("mkdir references: %v", err)
	}
	if err := os.WriteFile(filepath.Join(refs, "notes.md"), []byte("deep dive\n"), 0o600); err != nil {
		t.Fatalf("write references/notes.md: %v", err)
	}
	scripts := filepath.Join(dir, "scripts")
	if err := os.MkdirAll(scripts, 0o755); err != nil {
		t.Fatalf("mkdir scripts: %v", err)
	}
	if err := os.WriteFile(filepath.Join(scripts, "helper.sh"), []byte("#!/bin/sh\necho hi\n"), 0o755); err != nil {
		t.Fatalf("write scripts/helper.sh: %v", err)
	}
	return dir
}

func TestParseSkillFrontmatter(t *testing.T) {
	name, description, err := parseSkillFrontmatter(testSkillFrontmatter)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if name != "test-skill" {
		t.Errorf("name = %q, want test-skill", name)
	}
	if description == "" {
		t.Error("description must not be empty")
	}

	cases := []struct {
		label   string
		content string
	}{
		{"missing frontmatter", "# No frontmatter\n"},
		{"unterminated frontmatter", "---\nname: test-skill\ndescription: x\n"},
		{"bad name", "---\nname: Test_Skill\ndescription: x\n---\nbody\n"},
		{"name too long", "---\nname: " + strings.Repeat("a", 65) + "\ndescription: x\n---\nbody\n"},
		{"missing description", "---\nname: test-skill\n---\nbody\n"},
		{"description too long", "---\nname: test-skill\ndescription: " + strings.Repeat("d", 256) + "\n---\nbody\n"},
		{"invalid yaml", "---\nname: [test-skill\ndescription: x\n---\nbody\n"},
	}
	for _, tc := range cases {
		t.Run(tc.label, func(t *testing.T) {
			if _, _, err := parseSkillFrontmatter(tc.content); err == nil {
				t.Errorf("expected error for %s", tc.label)
			}
		})
	}

	crlf := strings.ReplaceAll(testSkillFrontmatter, "\n", "\r\n")
	if name, _, err := parseSkillFrontmatter(crlf); err != nil || name != "test-skill" {
		t.Errorf("crlf frontmatter: name=%q err=%v", name, err)
	}
}

func readTarGzEntries(t *testing.T, archive []byte) map[string]int64 {
	t.Helper()
	gz, err := gzip.NewReader(bytes.NewReader(archive))
	if err != nil {
		t.Fatalf("gzip: %v", err)
	}
	defer func() { _ = gz.Close() }()
	tr := tar.NewReader(gz)
	entries := map[string]int64{}
	for {
		hdr, err := tr.Next()
		if err != nil {
			break
		}
		if hdr.Typeflag == tar.TypeReg {
			entries[hdr.Name] = hdr.Mode
		}
	}
	return entries
}

func readTarGzFiles(t *testing.T, archive []byte) map[string][]byte {
	t.Helper()
	gz, err := gzip.NewReader(bytes.NewReader(archive))
	if err != nil {
		t.Fatalf("gzip: %v", err)
	}
	defer func() { _ = gz.Close() }()
	tr := tar.NewReader(gz)
	files := map[string][]byte{}
	for {
		hdr, err := tr.Next()
		if err != nil {
			break
		}
		if hdr.Typeflag != tar.TypeReg {
			continue
		}
		content, err := io.ReadAll(tr)
		if err != nil {
			t.Fatalf("read %s: %v", hdr.Name, err)
		}
		files[hdr.Name] = content
	}
	return files
}

func TestSkillStageDirectoryPacksArchive(t *testing.T) {
	dir := writeSkillStagingDir(t, "Write commit subjects in the conventional commits format")

	stage, err := stageSkill(dir, "")
	if err != nil {
		t.Fatalf("stageSkill: %v", err)
	}
	if stage.name != "test-skill" {
		t.Errorf("name = %q, want test-skill", stage.name)
	}
	entries := readTarGzEntries(t, stage.archive)
	for _, want := range []string{"test-skill/SKILL.md", "test-skill/references/notes.md", "test-skill/scripts/helper.sh"} {
		if _, ok := entries[want]; !ok {
			t.Errorf("archive is missing entry %s (has: %v)", want, sortedKeys(entries))
		}
	}
	if entries["test-skill/scripts/helper.sh"]&0o100 == 0 {
		t.Errorf("helper.sh lost its executable bit: mode %o", entries["test-skill/scripts/helper.sh"])
	}
}

func sortedKeys(m map[string]int64) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	return out
}

func TestSkillStageSingleFilePacksArchive(t *testing.T) {
	dir := t.TempDir()
	skillFile := filepath.Join(dir, "SKILL.md")
	if err := os.WriteFile(skillFile, []byte(testSkillFrontmatter), 0o600); err != nil {
		t.Fatalf("write SKILL.md: %v", err)
	}
	stage, err := stageSkill("", skillFile)
	if err != nil {
		t.Fatalf("stageSkill: %v", err)
	}
	entries := readTarGzEntries(t, stage.archive)
	if _, ok := entries["test-skill/SKILL.md"]; !ok {
		t.Errorf("archive is missing test-skill/SKILL.md (has: %v)", sortedKeys(entries))
	}
}

func TestSkillStageRejectsMissingSkillFile(t *testing.T) {
	dir := t.TempDir()
	if _, err := stageSkill(dir, ""); err == nil {
		t.Fatal("expected error for directory without SKILL.md")
	}
}

type skillFrame struct {
	Method string
	Params json.RawMessage
	ID     interface{}
}

type skillFrameCollector struct {
	mu     sync.Mutex
	frames []skillFrame
}

func (f *skillFrameCollector) add(frame skillFrame) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.frames = append(f.frames, frame)
}

func (f *skillFrameCollector) snapshot() []skillFrame {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]skillFrame(nil), f.frames...)
}

// startSkillTestServer answers env.team_skill_list and env.team_skill_show and
// records every frame it receives, so tests can assert exactly which RPCs the
// connector sent. env.hitl_activity and env.read_file_bytes are wire-level
// protocol concerns, not consumed by the acknowledgement tests here.
func startSkillTestServer(t *testing.T) (*httptest.Server, *skillFrameCollector) {
	t.Helper()
	frames := &skillFrameCollector{}
	srv := newTestServer(t, func(conn *websocket.Conn) {
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if err := json.Unmarshal(msg, &req); err != nil || req.ID == nil {
				continue
			}
			var rawParams json.RawMessage
			if req.Params != nil {
				if b, err := json.Marshal(req.Params); err == nil {
					rawParams = b
				}
			}
			frames.add(skillFrame{Method: req.Method, Params: rawParams, ID: req.ID})
			var result json.RawMessage
			switch req.Method {
			case "env.team_skill_list":
				result = json.RawMessage(`{"type":"env_team_skill_list","skills":[` +
					`{"name":"test-skill","description":"Write commit subjects in the conventional commits format","enabled":true,"updatedAt":"2026-12-01T10:30:00Z"}` +
					`]}`)
			case "env.team_skill_show":
				result = json.RawMessage(`{"type":"env_team_skill_show","name":"test-skill",` +
					`"description":"Write commit subjects in the conventional commits format","enabled":true,` +
					`"checksumSha256":"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",` +
					`"createdAt":"2026-11-20T09:00:00Z","updatedAt":"2026-12-01T10:30:00Z"}`)
			default:
				continue
			}
			_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: result, ID: req.ID})
		}
	})
	return srv, frames
}

func startSkillClient(t *testing.T, srv *httptest.Server) *Client {
	t.Helper()
	c := connectClient(t, wsURL(srv), "tok")
	t.Cleanup(c.Close)
	c.mu.Lock()
	c.currentExecutionID = "exec-skill-test"
	c.mu.Unlock()
	errChan := make(chan error, 1)
	go c.readLoop(errChan)
	return c
}

func TestSkillCLI_WriteStagesArchiveAndRequestsApproval(t *testing.T) {
	srv, frames := startSkillTestServer(t)
	c := startSkillClient(t, srv)
	dir := writeSkillStagingDir(t, "Write commit subjects in the conventional commits format")

	var stdout, stderr bytes.Buffer
	code := RunSkillCLI([]string{"write", "--dir", dir, "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("first write exit code = %d, stderr = %s", code, stderr.String())
	}
	if !strings.HasPrefix(stdout.String(), "approval requested for test-skill (action ") {
		t.Errorf("first write stdout = %q, want 'approval requested for test-skill ...'", stdout.String())
	}

	skillFile := filepath.Join(dir, "SKILL.md")
	updated := `---
name: test-skill
description: Write conventional commits with a scope and a body
---

# Test skill

Do the thing.
`
	if err := os.WriteFile(skillFile, []byte(updated), 0o600); err != nil {
		t.Fatalf("update SKILL.md: %v", err)
	}

	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"write", "--dir", dir, "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("second write exit code = %d, stderr = %s", code, stderr.String())
	}
	if !strings.HasPrefix(stdout.String(), "approval requested for test-skill (action ") {
		t.Errorf("second write stdout = %q, want 'approval requested for test-skill ...'", stdout.String())
	}

	wantDescriptions := []string{
		"Write commit subjects in the conventional commits format",
		"Write conventional commits with a scope and a body",
	}
	// The frame recorder runs in the test server's read loop, which is
	// asynchronous with the CLI returning; wait for both approvals to land.
	var hitlFrames []skillFrame
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		hitlFrames = hitlFrames[:0]
		for _, frame := range frames.snapshot() {
			if frame.Method == "env.hitl_activity" {
				hitlFrames = append(hitlFrames, frame)
			}
		}
		if len(hitlFrames) == 2 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	for _, frame := range frames.snapshot() {
		if frame.Method == "env.team_skill_write" {
			t.Fatalf("env.team_skill_write must never be sent")
		}
	}
	if len(hitlFrames) != 2 {
		t.Fatalf("expected 2 env.hitl_activity frames (one approval per write), got %+v", frames.snapshot())
	}
	skillPendingDir := filepath.Join(c.stateRoot(), "skill_pending")
	for i, frame := range hitlFrames {
		var params HitlActivityParams
		if err := json.Unmarshal(frame.Params, &params); err != nil {
			t.Fatalf("decode params of frame %d: %v", i, err)
		}
		if params.ExecutionID != "exec-skill-test" {
			t.Errorf("frame %d executionId = %q, want exec-skill-test", i, params.ExecutionID)
		}
		if params.Kind != HitlApproval || params.ToolKind != "execute" {
			t.Errorf("frame %d kind=%q toolKind=%q, want approval/execute", i, params.Kind, params.ToolKind)
		}
		if params.Command != "kratis-skill write test-skill" {
			t.Errorf("frame %d command = %q, want %q", i, params.Command, "kratis-skill write test-skill")
		}
		if params.SkillWrite == nil {
			t.Fatalf("frame %d carries no skillWrite snapshot", i)
		}
		sw := params.SkillWrite
		if sw.Name != "test-skill" {
			t.Errorf("frame %d skillWrite.name = %q, want test-skill", i, sw.Name)
		}
		if sw.Description != wantDescriptions[i] {
			t.Errorf("frame %d skillWrite.description = %q, want %q", i, sw.Description, wantDescriptions[i])
		}
		if dir, err := filepath.Abs(filepath.Dir(sw.Path)); err != nil || dir != skillPendingDir {
			t.Errorf("frame %d skillWrite.path = %q, want inside %q", i, sw.Path, skillPendingDir)
		}
		if filepath.Base(sw.Path) != params.ActionID+".tar.gz" {
			t.Errorf("frame %d skillWrite.path = %q, want file name %q", i, sw.Path, params.ActionID+".tar.gz")
		}
		staged, err := os.ReadFile(sw.Path) //nolint:gosec // test-controlled staging path
		if err != nil {
			t.Fatalf("frame %d staged archive unreadable: %v", i, err)
		}
		sum := sha256.Sum256(staged)
		if got := fmt.Sprintf("%x", sum); got != sw.Sha256 {
			t.Errorf("frame %d staged archive checksum = %s, want %s", i, got, sw.Sha256)
		}
		if len(staged) != sw.SizeBytes {
			t.Errorf("frame %d staged archive size = %d, want %d", i, len(staged), sw.SizeBytes)
		}
		info, err := os.Stat(sw.Path)
		if err != nil {
			t.Fatalf("frame %d stat staged archive: %v", i, err)
		}
		if info.Mode().Perm() != 0o600 {
			t.Errorf("frame %d staged archive mode = %o, want 0600", i, info.Mode().Perm())
		}
		files := readTarGzFiles(t, staged)
		skillMD, ok := files["test-skill/SKILL.md"]
		if !ok {
			t.Errorf("frame %d archive is missing test-skill/SKILL.md", i)
			continue
		}
		if !strings.Contains(string(skillMD), wantDescriptions[i]) {
			t.Errorf("frame %d SKILL.md = %q, want description %q", i, string(skillMD), wantDescriptions[i])
		}
	}
}

func TestPruneStagedSkillArchives_RemovesAbandonedArchivesOnly(t *testing.T) {
	srv, _ := startSkillTestServer(t)
	c := startSkillClient(t, srv)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	stale := filepath.Join(pending, "stale.tar.gz")
	fresh := filepath.Join(pending, "fresh.tar.gz")
	for _, path := range []string{stale, fresh} {
		if err := os.WriteFile(path, []byte("bytes"), 0o600); err != nil {
			t.Fatalf("write staged file: %v", err)
		}
	}
	aged := time.Now().Add(-2 * stagedSkillArchiveTTL)
	if err := os.Chtimes(stale, aged, aged); err != nil {
		t.Fatalf("age staged file: %v", err)
	}

	c.pruneStagedSkillArchives()

	if _, err := os.Stat(stale); !os.IsNotExist(err) {
		t.Errorf("abandoned staged archive must be pruned, stat err = %v", err)
	}
	if _, err := os.Stat(fresh); err != nil {
		t.Errorf("staged archive inside the approval window must survive: %v", err)
	}
}

func TestSkillCLI_AskSocketIsOptionalForValidate(t *testing.T) {
	dir := writeSkillStagingDir(t, "Write commit subjects in the conventional commits format")

	var stdout, stderr bytes.Buffer
	// Validate must work offline even with no socket configured anywhere.
	t.Setenv(SkillSocketEnvVar, "")
	t.Setenv(CliSocketEnvVar, "")
	code := RunSkillCLI([]string{"validate", "--dir", dir}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("validate exit code = %d, stderr = %s", code, stderr.String())
	}
	if strings.TrimSpace(stdout.String()) != "valid: test-skill" {
		t.Errorf("validate stdout = %q, want 'valid: test-skill'", stdout.String())
	}

	// The kratis-skill shim prefixes every invocation with `skill --socket <path>`;
	// validate must accept and ignore that injected flag.
	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"--socket", "/tmp/nonexistent-skill.sock", "validate", "--dir", dir}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("shim-style validate exit code = %d, stderr = %s", code, stderr.String())
	}
	if strings.TrimSpace(stdout.String()) != "valid: test-skill" {
		t.Errorf("shim-style validate stdout = %q, want 'valid: test-skill'", stdout.String())
	}

	badDir := t.TempDir()
	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"validate", "--dir", badDir}, &stdout, &stderr)
	if code != 1 {
		t.Fatalf("validate of empty dir exit code = %d, want 1", code)
	}
}

func TestSkillCLI_WriteAndValidateRejectCombinedDirAndFile(t *testing.T) {
	dir := writeSkillStagingDir(t, "Write commit subjects in the conventional commits format")
	skillFile := filepath.Join(dir, "SKILL.md")

	for _, subcmd := range []string{"write", "validate"} {
		t.Run(subcmd, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			code := RunSkillCLI(
				[]string{subcmd, "--dir", dir, "--file", skillFile, "--socket", "/tmp/unused.sock"},
				&stdout, &stderr)
			if code != 2 {
				t.Fatalf("%s exit code = %d, want 2 (stderr = %s)", subcmd, code, stderr.String())
			}
			if !strings.Contains(stderr.String(), "--dir and --file must not be combined") {
				t.Errorf("%s stderr = %q, want combination error", subcmd, stderr.String())
			}
		})
	}
}

func TestSkillCLI_ListAndShow(t *testing.T) {
	srv, _ := startSkillTestServer(t)
	c := startSkillClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunSkillCLI([]string{"list", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("list exit code = %d, stderr = %s", code, stderr.String())
	}
	if !strings.Contains(stdout.String(), "test-skill\tWrite commit subjects") {
		t.Errorf("list stdout = %q", stdout.String())
	}

	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"list", "--json", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("list --json exit code = %d, stderr = %s", code, stderr.String())
	}
	var listed TeamSkillListResult
	if err := json.Unmarshal(stdout.Bytes(), &listed); err != nil {
		t.Fatalf("list --json output is not valid JSON: %v", err)
	}
	if len(listed.Skills) != 1 || listed.Skills[0].Name != "test-skill" {
		t.Errorf("list --json skills = %+v", listed.Skills)
	}

	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"show", "test-skill", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("show exit code = %d, stderr = %s", code, stderr.String())
	}
	for _, want := range []string{"name: test-skill", "enabled: true", "checksumSha256:"} {
		if !strings.Contains(stdout.String(), want) {
			t.Errorf("show stdout = %q, missing %q", stdout.String(), want)
		}
	}

	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"show", "test-skill", "--json", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("show --json exit code = %d, stderr = %s", code, stderr.String())
	}
	var shown TeamSkillShowResult
	if err := json.Unmarshal(stdout.Bytes(), &shown); err != nil {
		t.Fatalf("show --json output is not valid JSON: %v", err)
	}
	if shown.Name != "test-skill" || !shown.Enabled {
		t.Errorf("show --json result = %+v", shown)
	}

	stdout.Reset()
	stderr.Reset()
	code = RunSkillCLI([]string{"show", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 2 {
		t.Fatalf("show without name exit code = %d, want 2", code)
	}
}

func TestSkillCLI_HandleSkillRequestWriteEndToEnd(t *testing.T) {
	srv, frames := startSkillTestServer(t)
	c := startSkillClient(t, srv)

	archive, err := packSkillArchiveFromDir(writeSkillStagingDir(t, "Write commit subjects in the conventional commits format"), "test-skill")
	if err != nil {
		t.Fatalf("pack archive: %v", err)
	}
	resp := c.handleSkillRequest(SkillRequest{
		Action:        "write",
		ArchiveBase64: base64.StdEncoding.EncodeToString(archive),
	})
	if !resp.OK {
		t.Fatalf("handleSkillRequest write failed: %s", resp.Error)
	}
	var result skillWritePendingResult
	if err := json.Unmarshal(resp.Data, &result); err != nil {
		t.Fatalf("decode result: %v", err)
	}
	if result.Status != "pending_approval" || result.Name != "test-skill" {
		t.Errorf("result = %+v", result)
	}
	if result.ActionID == "" {
		t.Error("result.ActionID must not be empty")
	}
	var hitlCount int
	deadline2 := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline2) && hitlCount != 1 {
		hitlCount = 0
		for _, frame := range frames.snapshot() {
			if frame.Method == "env.team_skill_write" {
				t.Fatalf("env.team_skill_write must never be sent")
			}
			if frame.Method == "env.hitl_activity" {
				hitlCount++
			}
		}
		if hitlCount != 1 {
			time.Sleep(20 * time.Millisecond)
		}
	}
	if hitlCount != 1 {
		t.Errorf("expected 1 env.hitl_activity frame, got %d", hitlCount)
	}

	bad := c.handleSkillRequest(SkillRequest{Action: "write", ArchiveBase64: "!!!not-base64!!!"})
	if bad.OK {
		t.Fatal("expected error for invalid base64 archive")
	}

	unknown := c.handleSkillRequest(SkillRequest{Action: "bogus"})
	if unknown.OK {
		t.Fatal("expected error for unknown action")
	}
}

func TestSkillShim_WrittenAndIncludedInAgentEnv(t *testing.T) {
	c := newTestClient(t, t.TempDir())
	c.startCliServer()
	t.Cleanup(c.Close)

	c.ensureCliShims(c.cliSocket)
	shimBytes, err := os.ReadFile(c.skillShimPath())
	if err != nil {
		t.Fatalf("read shim: %v", err)
	}
	shim := string(shimBytes)
	if !strings.Contains(shim, "skill --socket") || !strings.Contains(shim, c.cliSocket) {
		t.Errorf("unexpected shim contents: %s", shim)
	}

	env := c.prepareAgentEnv()
	var pathVal, skillSockVal string
	for _, entry := range env {
		if strings.HasPrefix(entry, "PATH=") {
			pathVal = strings.TrimPrefix(entry, "PATH=")
		}
		if strings.HasPrefix(entry, SkillSocketEnvVar+"=") {
			skillSockVal = strings.TrimPrefix(entry, SkillSocketEnvVar+"=")
		}
	}
	if !strings.HasPrefix(pathVal, c.cliBinDir()) {
		t.Errorf("PATH = %q, want prefix %q", pathVal, c.cliBinDir())
	}
	if skillSockVal != c.cliSocket {
		t.Errorf("%s = %q, want %q", SkillSocketEnvVar, skillSockVal, c.cliSocket)
	}

	c.closeCliServer()
	if _, err := os.Stat(c.skillShimPath()); !os.IsNotExist(err) {
		t.Errorf("expected skill shim to be removed on closeCliServer, stat err=%v", err)
	}
}

func TestSkillCLI_SocketMissingReturnsError(t *testing.T) {
	t.Setenv(SkillSocketEnvVar, "")
	t.Setenv(CliSocketEnvVar, "")

	var stdout, stderr bytes.Buffer
	code := RunSkillCLI([]string{"list"}, &stdout, &stderr)
	if code != 1 {
		t.Fatalf("list exit code = %d, want 1", code)
	}
	if !strings.Contains(stderr.String(), "sidecar socket not configured") {
		t.Errorf("stderr = %q, want socket-not-configured message", stderr.String())
	}
}
