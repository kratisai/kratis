package rpc

import (
	"bytes"
	"encoding/json"
	"flag"
	"io"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/gorilla/websocket"
)

type prFrame struct {
	Method string
	Params json.RawMessage
	ID     interface{}
}

type prFrameCollector struct {
	mu     sync.Mutex
	frames []prFrame
}

func (f *prFrameCollector) add(frame prFrame) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.frames = append(f.frames, frame)
}

func (f *prFrameCollector) snapshot() []prFrame {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]prFrame(nil), f.frames...)
}

func startPrTestServer(t *testing.T, hitlResponse string) (*httptest.Server, *prFrameCollector) {
	t.Helper()
	frames := &prFrameCollector{}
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
			frames.add(prFrame{Method: req.Method, Params: rawParams, ID: req.ID})
			var result json.RawMessage
			switch req.Method {
			case "env.hitl_activity":
				result = json.RawMessage(`{"response":"` + hitlResponse + `","content":{"decision":"opt-1","guidance":""}}`)
			case "env.pr_activity":
				result = json.RawMessage(`{"type":"env_pr_activity","prNumber":42,"state":"OPEN","url":"https://github.com/acme/repo/pull/42","headBranch":"feat","baseBranch":"main","headSha":"sha1","checksState":"FAILED","totalItems":2,"items":[{"id":"thread:t1","author":"reviewer","updatedAt":"2026-12-08T09:30:00Z","createdAt":"2026-12-08T09:00:00Z","path":"src/App.java","line":3,"replyCommentId":"c1","replyCount":0,"bodyLength":3,"preview":"Fix","replies":[]},{"id":"check:1","author":"ci","updatedAt":"2026-12-08T10:15:00Z","createdAt":"2026-12-08T10:10:00Z","state":"FAILURE","title":"build","replyCount":0,"bodyLength":4,"preview":"boom","replies":[],"annotations":[]}]}`)
			case "env.pr_activity_item":
				var itemParams PrActivityItemParams
				_ = json.Unmarshal(rawParams, &itemParams)
				grantTail := ""
				if itemParams.IncludeLogs != nil && *itemParams.IncludeLogs && itemParams.ItemID == "check:1" {
					grantTail = `,"logDownload":{"path":"/ci-logs","token":"jwt-token"}`
				}
				result = json.RawMessage(`{"type":"env_pr_activity_item","prNumber":42,"item":{"id":"check:1","author":"ci","updatedAt":"2026-12-08T10:15:00Z","createdAt":"2026-12-08T10:10:00Z","state":"FAILURE","title":"build","replyCount":0,"bodyLength":4,"preview":"boom","body":"boom","replies":[],"annotations":[]}` + grantTail + `}`)
			default:
				continue
			}
			_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: result, ID: req.ID})
		}
	})
	return srv, frames
}

func startPrClient(t *testing.T, srv *httptest.Server) *Client {
	t.Helper()
	c := connectClient(t, wsURL(srv), "tok")
	t.Cleanup(c.Close)
	setTestClientTimeouts(c)
	c.mu.Lock()
	c.currentExecutionID = "exec-pr-test"
	c.mu.Unlock()
	errChan := make(chan error, 1)
	go c.readLoop(errChan)
	return c
}

func writePrForm(t *testing.T) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "form.json")
	form := `[{"id":"decision","title":"How should the agent proceed?","replyTarget":{"threadId":"t1"},"options":[{"id":"opt-1","label":"Post the reply","kind":"reply","reply":{"body":"Already validated upstream."}},{"id":"opt-2","label":"Apply fix locally","kind":"decision","description":"Add null guard"}],"required":true}]`
	if err := os.WriteFile(path, []byte(form), 0o600); err != nil {
		t.Fatalf("write form: %v", err)
	}
	return path
}

func TestPrCLI_ActivitySendsRequestAndPrintsItems(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"activity", "--socket", c.cliSocket, "--pr", "42", "--unresolved", "--limit", "10", "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	if !strings.Contains(stdout.String(), `"id":"thread:t1"`) {
		t.Errorf("stdout = %q", stdout.String())
	}

	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.pr_activity" {
		t.Fatalf("expected env.pr_activity frame, got %+v", snap)
	}
	var params PrActivityParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.ExecutionID != "exec-pr-test" || params.PrNumber == nil || *params.PrNumber != 42 {
		t.Errorf("unexpected params: %+v", params)
	}
	if params.UnresolvedOnly == nil || !*params.UnresolvedOnly {
		t.Errorf("unresolvedOnly not set: %+v", params)
	}
	if params.Limit == nil || *params.Limit != 10 {
		t.Errorf("limit not set: %+v", params)
	}
}

func TestPrCLI_ActivityFailedOnlyIsSentToServer(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"activity", "--socket", c.cliSocket, "--failed-only", "--limit", "50", "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	var params PrActivityParams
	if err := json.Unmarshal(frames.snapshot()[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.FailedOnly == nil || !*params.FailedOnly {
		t.Errorf("failedOnly not set: %+v", params)
	}
	if params.Limit == nil || *params.Limit != 50 {
		t.Errorf("limit not set: %+v", params)
	}
}

func TestPrCLI_ShowDownloadsLogToWorkspaceAndReturnsPath(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "check:1", "--socket", c.cliSocket, "--save-logs", "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	out := stdout.String()
	if strings.Contains(out, "jwt-token") {
		t.Errorf("download token must not reach stdout: %q", out)
	}
	expected := filepath.Join(c.workspace, ".kratis", "ci-logs", "check-1-logs.txt")
	if !strings.Contains(out, `"logPath":"`+expected+`"`) {
		t.Errorf("stdout = %q", out)
	}
	written, err := os.ReadFile(expected) //nolint:gosec // test temp dir
	if err != nil {
		t.Fatalf("read saved log: %v", err)
	}
	if string(written) != "boom" {
		t.Errorf("saved log = %q", string(written))
	}
	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.pr_activity_item" {
		t.Fatalf("expected env.pr_activity_item frame, got %+v", snap)
	}
	var params PrActivityItemParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.ItemID != "check:1" {
		t.Errorf("itemId = %q", params.ItemID)
	}
	if params.IncludeLogs == nil || !*params.IncludeLogs {
		t.Errorf("includeLogs not set: %+v", params)
	}
}

func TestPrCLI_ShowWithoutGrantKeepsItemAndWarns(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "thread:t1", "--socket", c.cliSocket, "--save-logs", "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	if !strings.Contains(stderr.String(), "no log is available for this item") {
		t.Errorf("stderr = %q stdout = %q code-debug", stderr.String(), stdout.String())
	}
	if !strings.Contains(stdout.String(), `"id":"check:1"`) {
		t.Errorf("item must survive a missing grant: %q", stdout.String())
	}
	if len(frames.snapshot()) != 1 {
		t.Fatalf("expected one frame, got %+v", frames.snapshot())
	}
}

func TestPrCLI_ShowRejectsSaveWithoutLogs(t *testing.T) {
	srv, _ := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "check:1", "--socket", c.cliSocket, "--save", filepath.Join(t.TempDir(), "x.log"),
	}, &stdout, &stderr)
	if code != 2 {
		t.Fatalf("exit code = %d, want 2", code)
	}
	if !strings.Contains(stderr.String(), "--save requires --save-logs") {
		t.Errorf("stderr = %q", stderr.String())
	}
}

func TestPrCLI_ShowSaveUsesExplicitPath(t *testing.T) {
	srv, _ := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	path := filepath.Join(t.TempDir(), "tail.log")
	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "check:1", "--socket", c.cliSocket, "--logs", "--save", path,
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	written, err := os.ReadFile(path) //nolint:gosec // test temp dir
	if err != nil {
		t.Fatalf("read saved log: %v", err)
	}
	if string(written) != "boom" {
		t.Errorf("saved log = %q", string(written))
	}
	if !strings.Contains(stdout.String(), path) {
		t.Errorf("stdout should name the saved file: %q", stdout.String())
	}
}

func TestPrCLI_ShowRejectsMultipleItemIDs(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "check:1", "check:2", "--socket", c.cliSocket, "--logs",
	}, &stdout, &stderr)
	if code != 2 {
		t.Fatalf("exit code = %d, want 2 (stderr = %s)", code, stderr.String())
	}
	if len(frames.snapshot()) != 0 {
		t.Fatalf("no RPC expected, got %+v", frames.snapshot())
	}
}

func TestPrCLI_ShowAcceptsFlagsBeforeAndAfterID(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "--logs", "check:1", "--socket", c.cliSocket, "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.pr_activity_item" {
		t.Fatalf("expected env.pr_activity_item frame, got %+v", snap)
	}
	var params PrActivityItemParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.ItemID != "check:1" || params.IncludeLogs == nil || !*params.IncludeLogs {
		t.Errorf("unexpected params: %+v", params)
	}
}

func TestPrCLI_ShowHandlesAllValueFlagsCleanly(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"show", "--cursor", "abc", "--pr", "42", "check:1", "--socket", c.cliSocket, "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.pr_activity_item" {
		t.Fatalf("expected env.pr_activity_item frame, got %+v", snap)
	}
	var params PrActivityItemParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.ItemID != "check:1" || params.PrNumber == nil || *params.PrNumber != 42 {
		t.Errorf("unexpected params: %+v", params)
	}
}

func TestPrCLI_StatusPrintsPullRequestMetadata(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)
	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{"status", "--socket", c.cliSocket, "--json"}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	for _, field := range []string{`"prNumber":42`, `"state":"OPEN"`, `"url":`, `"headBranch":"feat"`, `"baseBranch":"main"`, `"headSha":"sha1"`} {
		if !strings.Contains(stdout.String(), field) {
			t.Errorf("status output missing %s: %s", field, stdout.String())
		}
	}
	if got := frames.snapshot(); len(got) != 1 || got[0].Method != "env.pr_activity" {
		t.Fatalf("expected one env.pr_activity call, got %+v", got)
	}
}

func TestPrCLI_ConsultUsesExistingHitlQuestionFlow(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)
	formPath := writePrForm(t)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"consult", "--socket", c.cliSocket,
		"--message", "Reviewer requested a null check; the claim is valid for src/App.java",
		"--form-file", formPath, "--json",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}

	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.hitl_activity" {
		t.Fatalf("expected exactly one env.hitl_activity frame, got %+v", snap)
	}
	var params HitlActivityParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode hitl params: %v", err)
	}
	if params.Kind != HitlQuestion {
		t.Errorf("kind = %q, want question", params.Kind)
	}
	wantMessage := "Reviewer requested a null check; the claim is valid for src/App.java"
	if params.Message != wantMessage {
		t.Errorf("message = %q, want %q", params.Message, wantMessage)
	}
	if len(params.Questions) != 1 {
		t.Fatalf("expected 1 translated question, got %d", len(params.Questions))
	}
	q := params.Questions[0]
	if len(q.Options) != 3 {
		t.Fatalf("expected 3 options (reply + decision + auto custom), got %+v", q.Options)
	}
	if q.Options[0].Kind != QuestionOptionReply || q.Options[0].Reply == nil || q.Options[0].Reply.ThreadID != "t1" {
		t.Errorf("unexpected reply option: %+v", q.Options[0])
	}
	if q.Options[2].Kind != QuestionOptionCustom {
		t.Errorf("expected trailing custom option, got %+v", q.Options[2])
	}
	if !strings.Contains(stdout.String(), `"decision":"opt-1"`) {
		t.Errorf("stdout = %q", stdout.String())
	}
}

func TestPrConsultReturnsCustomAnswer(t *testing.T) {
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				return
			}
			var req JsonRpcRequest
			if json.Unmarshal(msg, &req) != nil || req.Method != "env.hitl_activity" {
				continue
			}
			result := json.RawMessage(`{"response":"answered","content":{"answers":{"q":{"optionId":"custom-2","kind":"custom","text":"Use another approach"}}}}`)
			_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: result, ID: req.ID})
		}
	})
	c := startPrClient(t, srv)
	resp := c.handlePrConsult("exec-pr-test", PrRequest{
		Message:   "Feedback: Assessment",
		Questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "custom", Label: "Choice"}}}},
	})
	if !resp.OK || !strings.Contains(string(resp.Data), `"optionId":"custom-2"`) || !strings.Contains(string(resp.Data), `"text":"Use another approach"`) {
		t.Fatalf("unexpected response: %+v", resp)
	}
}

func TestPrConsultRejectsEmptyQuestionForm(t *testing.T) {
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	})
	c := startPrClient(t, srv)
	if resp := c.handlePrConsult("exec-pr-test", PrRequest{Message: "Feedback"}); resp.OK ||
		!strings.Contains(resp.Error, "consult requires at least one question") {
		t.Errorf("expected at-least-one-question error, got: %+v", resp)
	}
}

func TestTranslateConsultQuestionsCustomOptions(t *testing.T) {
	tests := []struct {
		name      string
		questions []PrQuestion
		wantID    string
		wantError string
	}{
		{name: "automatic", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "yes", Label: "Yes"}}}}, wantID: "custom"},
		{name: "collisions", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "custom", Label: "Choice"}, {ID: "custom-2", Label: "Another"}}}}, wantID: "custom-3"},
		{name: "existing custom", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "own", Label: "Own", Kind: "custom"}}}}, wantID: "own"},
		{name: "duplicate options after trimming", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "a", Label: "A"}, {ID: " a ", Label: "B"}}}}, wantError: "duplicate option id"},
		{name: "multiple custom", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "a", Label: "A", Kind: "custom"}, {ID: "b", Label: "B", Kind: "custom"}}}}, wantError: "multiple custom options"},
		{name: "duplicate questions after trimming", questions: []PrQuestion{{ID: "q", Title: "Question", Options: []PrOption{{ID: "a", Label: "A"}}}, {ID: " q ", Title: "Another", Options: []PrOption{{ID: "a", Label: "A"}}}}, wantError: "duplicate question id"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			questions, err := translateConsultQuestions(PrRequest{Questions: tt.questions})
			if tt.wantError != "" {
				if err == nil || !strings.Contains(err.Error(), tt.wantError) {
					t.Fatalf("error = %v, want %q", err, tt.wantError)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			count := 0
			for _, opt := range questions[0].Options {
				if opt.Kind == QuestionOptionCustom {
					count++
					if opt.ID != tt.wantID {
						t.Errorf("custom id = %q, want %q", opt.ID, tt.wantID)
					}
				}
			}
			if count != 1 {
				t.Errorf("custom option count = %d, want 1", count)
			}
		})
	}
}

func TestPrCLI_ConsultDeclinedExitsNonZero(t *testing.T) {
	srv, _ := startPrTestServer(t, "declined")
	c := startPrClient(t, srv)
	formPath := writePrForm(t)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"consult", "--socket", c.cliSocket, "--message", "Feedback",
		"--form-file", formPath,
	}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("expected non-zero exit when the user declines")
	}
	if !strings.Contains(stderr.String(), "declined") {
		t.Errorf("stderr = %q", stderr.String())
	}
}

func TestPrCLI_ConsultRequiresFormAndBriefing(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{
		"consult", "--socket", c.cliSocket, "--message", "Feedback",
	}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("expected non-zero exit without a form file")
	}
	if len(frames.snapshot()) != 0 {
		t.Errorf("unexpected control-plane frames: %+v", frames.snapshot())
	}
}

func TestPrCLI_ConsultRequiresMessage(t *testing.T) {
	srv, frames := startPrTestServer(t, "answered")
	c := startPrClient(t, srv)
	formPath := writePrForm(t)

	var stdout, stderr bytes.Buffer
	code := RunPrCLI([]string{"consult", "--socket", c.cliSocket, "--form-file", formPath}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("expected non-zero exit without --message")
	}
	if len(frames.snapshot()) != 0 {
		t.Errorf("unexpected control-plane frames: %+v", frames.snapshot())
	}
}

func execCommandSh(script string) *exec.Cmd {
	return exec.Command("sh", "-c", script)
}

func TestPrCLI_UsesSocketEnvironmentFallback(t *testing.T) {
	if got := resolveCliSocket("", PrSocketEnvVar); got != strings.TrimSpace(os.Getenv(PrSocketEnvVar)) {
		t.Errorf("resolveCliSocket fallback = %q", got)
	}
}

func TestPrCLI_UnknownSubcommandsPointAtConsult(t *testing.T) {
	for _, subcmd := range []string{"reply", "comment", "respond"} {
		var stdout, stderr bytes.Buffer
		code := RunPrCLI([]string{subcmd}, &stdout, &stderr)
		if code != 2 {
			t.Errorf("%s: exit code = %d, want 2", subcmd, code)
		}
		if !strings.Contains(stderr.String(), "kratis-pr consult") {
			t.Errorf("%s: expected consult guidance on stderr, got: %q", subcmd, stderr.String())
		}
		if !printPrUsageLists(stderr.String()) {
			t.Errorf("%s: expected usage listing after hint, got: %q", subcmd, stderr.String())
		}
	}

	var stderr bytes.Buffer
	if code := RunPrCLI([]string{"frobnicate"}, &bytes.Buffer{}, &stderr); code != 2 {
		t.Errorf("unexpected-subcommand exit code = %d, want 2", code)
	}
	if strings.Contains(stderr.String(), "kratis-pr consult") {
		t.Errorf("unexpected hint for unknown subcommand, got: %q", stderr.String())
	}
	if !printPrUsageLists(stderr.String()) {
		t.Errorf("expected usage listing, got: %q", stderr.String())
	}
}

func TestPrCLI_PublishIntentPointsAtEndingTheTurn(t *testing.T) {
	for _, subcmd := range []string{"publish", "push", "end-turn", "exit"} {
		var stdout, stderr bytes.Buffer
		code := RunPrCLI([]string{subcmd}, &stdout, &stderr)
		if code != 2 {
			t.Errorf("%s: exit code = %d, want 2", subcmd, code)
		}
		if !strings.Contains(stderr.String(), "turn completes") {
			t.Errorf("%s: expected end-turn guidance on stderr, got: %q", subcmd, stderr.String())
		}
		if strings.Contains(stderr.String(), "kratis-pr consult") {
			t.Errorf("%s: publish hint must not name consult, got: %q", subcmd, stderr.String())
		}
		if strings.Contains(stderr.String(), "Auto CI") {
			t.Errorf("%s: publish hint must not name Auto CI, got: %q", subcmd, stderr.String())
		}
		if !printPrUsageLists(stderr.String()) {
			t.Errorf("%s: expected usage listing after hint, got: %q", subcmd, stderr.String())
		}
	}
}

func printPrUsageLists(out string) bool {
	return strings.Contains(out, "status") && strings.Contains(out, "activity") &&
		strings.Contains(out, "show") && strings.Contains(out, "consult")
}

func TestBuildAcpShellCommand_PreservesShimBinDirAfterEnvSourcing(t *testing.T) {
	dir := t.TempDir()
	envFile := filepath.Join(dir, ".kratis-env")
	shimDir := filepath.Join(dir, "bin")
	if err := os.MkdirAll(shimDir, 0o755); err != nil {
		t.Fatalf("mkdir shimDir: %v", err)
	}
	if err := os.WriteFile(filepath.Join(shimDir, "kratis-pr"), []byte("#!/bin/sh\necho ok\n"), 0o755); err != nil {
		t.Fatalf("write shim: %v", err)
	}
	if err := os.WriteFile(envFile, []byte("export PATH=\"/usr/bin:/bin\"\n"), 0o600); err != nil {
		t.Fatalf("write envFile: %v", err)
	}
	cmd := buildAcpShellCommand(envFile, shimDir, "command -v kratis-pr")
	execCmd := execCommandSh(cmd)
	out, err := execCmd.CombinedOutput()
	if err != nil {
		t.Fatalf("shell cmd failed (%v): %s", err, string(out))
	}
	if !strings.Contains(string(out), filepath.Join(shimDir, "kratis-pr")) {
		t.Errorf("expected kratis-pr from shimDir, got %q", string(out))
	}
}

func TestPrCLI_IsPrValueFlagMatchesFlagSet(t *testing.T) {
	f := newPrFlags("test", io.Discard)
	f.set.VisitAll(func(fl *flag.Flag) {
		bf, isBool := fl.Value.(interface{ IsBoolFlag() bool })
		want := !isBool || !bf.IsBoolFlag()
		for _, arg := range []string{"--" + fl.Name, "-" + fl.Name} {
			if got := isPrValueFlag(f.set, arg); got != want {
				t.Errorf("isPrValueFlag(%q) = %v, want %v", arg, got, want)
			}
		}
		if got := isPrValueFlag(f.set, "--"+fl.Name+"=val"); got {
			t.Errorf("isPrValueFlag(--%s=val) = true, want false", fl.Name)
		}
	})
}
