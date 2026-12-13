package rpc

import (
	"bytes"
	"encoding/json"
	"kratis-connector/runner"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/gorilla/websocket"
)

type shareFrame struct {
	Method string
	Params json.RawMessage
	ID     interface{}
}

type shareFrameCollector struct {
	mu     sync.Mutex
	frames []shareFrame
}

func (f *shareFrameCollector) add(frame shareFrame) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.frames = append(f.frames, frame)
}

func (f *shareFrameCollector) snapshot() []shareFrame {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]shareFrame(nil), f.frames...)
}

func startShareTestServer(t *testing.T, rejectMsg string) (*httptest.Server, *shareFrameCollector) {
	t.Helper()
	frames := &shareFrameCollector{}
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
			frames.add(shareFrame{Method: req.Method, Params: rawParams, ID: req.ID})
			if rejectMsg != "" {
				_ = conn.WriteJSON(JsonRpcResponse{
					JsonRPC: "2.0",
					Error:   &JsonRpcError{Code: -32602, Message: rejectMsg},
					ID:      req.ID,
				})
				continue
			}
			var result json.RawMessage
			switch req.Method {
			case "env.preview":
				result = json.RawMessage(`{"type":"env_preview","status":"published","previewUrl":"/preview/env-1/3000/health"}`)
			case "env.attachment":
				result = json.RawMessage(`{"type":"env_attachment","status":"published","attachmentId":"shot-1","viewUrl":"/attachments/env-1/shot-1"}`)
			default:
				continue
			}
			_ = conn.WriteJSON(JsonRpcResponse{JsonRPC: "2.0", Result: result, ID: req.ID})
		}
	})
	return srv, frames
}

func startShareClient(t *testing.T, srv *httptest.Server) *Client {
	t.Helper()
	c := connectClient(t, wsURL(srv), "tok")
	t.Cleanup(c.Close)
	setTestClientTimeouts(c)
	c.mu.Lock()
	c.currentExecutionID = "exec-share-test"
	c.mu.Unlock()
	errChan := make(chan error, 1)
	go c.readLoop(errChan)
	return c
}

func TestShareCLI_PreviewSendsPreviewRequestAndPrintsURL(t *testing.T) {
	srv, frames := startShareTestServer(t, "")
	c := startShareClient(t, srv)

	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"preview",
		"--socket", c.cliSocket,
		"--port", "3000",
		"--label", "Web app",
		"--path", "/health",
		"--description", "smoke check",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	if strings.TrimSpace(stdout.String()) != "/preview/env-1/3000/health" {
		t.Errorf("stdout = %q", stdout.String())
	}

	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.preview" {
		t.Fatalf("expected 1 env.preview frame, got %+v", snap)
	}
	var params PreviewParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.Port != 3000 || params.Label != "Web app" || params.Path != "/health" || params.ExecutionID != "exec-share-test" {
		t.Errorf("unexpected preview params: %+v", params)
	}
}

func TestShareCLI_AttachmentInfersKindAndTypeAndPrintsURL(t *testing.T) {
	srv, frames := startShareTestServer(t, "")
	c := startShareClient(t, srv)

	imgPath := filepath.Join(t.TempDir(), "shot-1.png")
	if err := os.WriteFile(imgPath, []byte("\x89PNG\r\n\x1a\nfake"), 0o600); err != nil {
		t.Fatalf("write png: %v", err)
	}

	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"attachment",
		"--socket", c.cliSocket,
		"--file", imgPath,
		"--title", "Checkout — screenshot",
		"--summary", "Rendered bubble",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}
	if strings.TrimSpace(stdout.String()) != "/attachments/env-1/shot-1" {
		t.Errorf("stdout = %q", stdout.String())
	}

	snap := frames.snapshot()
	if len(snap) != 1 || snap[0].Method != "env.attachment" {
		t.Fatalf("expected 1 env.attachment frame, got %+v", snap)
	}
	var params AttachmentParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.Kind != AttachmentKindImage || params.ContentType != "image/png" || params.AttachmentID != "shot-1" {
		t.Errorf("unexpected attachment params: %+v", params)
	}
	if params.Title != "Checkout — screenshot" {
		t.Errorf("title = %q", params.Title)
	}
}

func TestShareCLI_MarkdownViaEnvSocket(t *testing.T) {
	srv, frames := startShareTestServer(t, "")
	c := startShareClient(t, srv)
	t.Setenv(ShareSocketEnvVar, c.cliSocket)

	mdPath := filepath.Join(t.TempDir(), "report.md")
	if err := os.WriteFile(mdPath, []byte("# Report\n\nAll passed.\n"), 0o600); err != nil {
		t.Fatalf("write md: %v", err)
	}

	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"attachment",
		"--file", mdPath,
		"--title", "Run report",
		"--id", "run-report",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("exit code = %d, stderr = %s", code, stderr.String())
	}

	snap := frames.snapshot()
	var params AttachmentParams
	if err := json.Unmarshal(snap[0].Params, &params); err != nil {
		t.Fatalf("decode params: %v", err)
	}
	if params.Kind != AttachmentKindMarkdown || params.ContentType != "text/markdown" || params.AttachmentID != "run-report" {
		t.Errorf("unexpected markdown params: %+v", params)
	}
}

func TestShareCLI_RejectsOversizedUnsupportedAndMissingFile(t *testing.T) {
	srv, frames := startShareTestServer(t, "")
	c := startShareClient(t, srv)
	tmp := t.TempDir()

	bigPath := filepath.Join(tmp, "big.png")
	if err := os.WriteFile(bigPath, make([]byte, maxAttachmentBytes+1), 0o600); err != nil {
		t.Fatalf("write big: %v", err)
	}
	pdfPath := filepath.Join(tmp, "doc.pdf")
	if err := os.WriteFile(pdfPath, []byte("%PDF-1.4"), 0o600); err != nil {
		t.Fatalf("write pdf: %v", err)
	}

	cases := []struct {
		name    string
		file    string
		wantErr string
	}{
		{name: "oversized", file: bigPath, wantErr: "exceeds"},
		{name: "unsupported extension", file: pdfPath, wantErr: "unsupported"},
		{name: "missing file", file: filepath.Join(tmp, "missing.png"), wantErr: "no such file"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var stdout, stderr bytes.Buffer
			code := RunShareCLI([]string{
				"attachment",
				"--socket", c.cliSocket,
				"--file", tc.file,
				"--title", "Test",
			}, &stdout, &stderr)
			if code == 0 {
				t.Fatalf("expected non-zero exit code")
			}
			if !strings.Contains(stderr.String(), tc.wantErr) {
				t.Errorf("stderr = %q, want substring %q", stderr.String(), tc.wantErr)
			}
		})
	}
	if len(frames.snapshot()) != 0 {
		t.Errorf("expected zero WS frames on client-side validation failure, got %d", len(frames.snapshot()))
	}
}

func TestShareCLI_RejectsWithoutActiveExecution(t *testing.T) {
	srv, frames := startShareTestServer(t, "")
	c := startShareClient(t, srv)
	c.mu.Lock()
	c.currentExecutionID = ""
	c.mu.Unlock()

	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"preview",
		"--socket", c.cliSocket,
		"--port", "3000",
		"--label", "Web app",
	}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("expected non-zero exit code without active execution")
	}
	if !strings.Contains(stderr.String(), "no active execution") {
		t.Errorf("stderr = %q, want 'no active execution'", stderr.String())
	}
	if len(frames.snapshot()) != 0 {
		t.Errorf("expected zero WS frames, got %d", len(frames.snapshot()))
	}
}

func TestShareCLI_SurfacesControlPlaneError(t *testing.T) {
	srv, _ := startShareTestServer(t, "Invalid attachmentId")
	c := startShareClient(t, srv)

	imgPath := filepath.Join(t.TempDir(), "shot.png")
	if err := os.WriteFile(imgPath, []byte("png"), 0o600); err != nil {
		t.Fatalf("write png: %v", err)
	}

	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"attachment",
		"--socket", c.cliSocket,
		"--file", imgPath,
		"--title", "Shot",
		"--id", "../bad",
	}, &stdout, &stderr)
	if code == 0 {
		t.Fatal("expected non-zero exit code when control plane rejects")
	}
	if !strings.Contains(stderr.String(), "Invalid attachmentId") {
		t.Errorf("stderr = %q, want control plane rejection", stderr.String())
	}
}

func TestCliSocket_SweepsStaleServerDirs(t *testing.T) {
	c := newTestClient(t, t.TempDir())
	t.Cleanup(c.Close)
	stale := filepath.Join(c.stateDir, "kratis-cli-staleprocess")
	if err := os.MkdirAll(stale, 0o700); err != nil {
		t.Fatalf("mkdir stale cli dir: %v", err)
	}

	c.startCliServer()

	if _, err := os.Stat(stale); !os.IsNotExist(err) {
		t.Errorf("expected stale cli socket dir %q removed, still present", stale)
	}
	if st, err := os.Stat(c.cliSocket); err != nil || st == nil {
		t.Fatalf("new cli socket %q missing: %v", c.cliSocket, err)
	}
}

func TestCliSocket_SharesStateRootWithCredentialSocket(t *testing.T) {
	// Production binds every sidecar socket under one state root; the two
	// sweep prefixes must not cross and the sockets must coexist.
	c := newTestClient(t, t.TempDir())
	t.Cleanup(c.Close)
	credPath, err := runner.StartCredentialServer(c.stateDir, func() string { return "token" })
	if err != nil {
		t.Fatalf("credential server: %v", err)
	}

	c.startCliServer()

	if _, err := os.Stat(credPath); err != nil {
		t.Errorf("cli sweep must not touch the credential socket: %v", err)
	}
	if st, err := os.Stat(c.cliSocket); err != nil || st == nil {
		t.Fatalf("cli socket %q missing after credential server started: %v", c.cliSocket, err)
	}
	conn, err := net.Dial("unix", credPath)
	if err != nil {
		t.Fatalf("credential socket not reachable: %v", err)
	}
	_ = conn.Close()
}

func TestShareShim_WrittenAndIncludedInAgentEnv(t *testing.T) {
	c := newTestClient(t, t.TempDir())
	c.startCliServer()
	t.Cleanup(c.Close)

	c.ensureCliShims(c.cliSocket)
	shimBytes, err := os.ReadFile(c.shareShimPath())
	if err != nil {
		t.Fatalf("read shim: %v", err)
	}
	shim := string(shimBytes)
	if !strings.Contains(shim, "share --socket") || !strings.Contains(shim, c.cliSocket) {
		t.Errorf("unexpected shim contents: %s", shim)
	}

	prShimBytes, err := os.ReadFile(c.prShimPath())
	if err != nil {
		t.Fatalf("read pr shim: %v", err)
	}
	if !strings.Contains(string(prShimBytes), "pr --socket") || !strings.Contains(string(prShimBytes), c.cliSocket) {
		t.Errorf("unexpected pr shim contents: %s", string(prShimBytes))
	}

	env := c.prepareAgentEnv()
	var pathVal, sockVal, prSockVal string
	for _, entry := range env {
		if strings.HasPrefix(entry, "PATH=") {
			pathVal = strings.TrimPrefix(entry, "PATH=")
		}
		if strings.HasPrefix(entry, ShareSocketEnvVar+"=") {
			sockVal = strings.TrimPrefix(entry, ShareSocketEnvVar+"=")
		}
		if strings.HasPrefix(entry, PrSocketEnvVar+"=") {
			prSockVal = strings.TrimPrefix(entry, PrSocketEnvVar+"=")
		}
	}
	if !strings.HasPrefix(pathVal, c.cliBinDir()) {
		t.Errorf("PATH = %q, want prefix %q", pathVal, c.cliBinDir())
	}
	if sockVal != c.cliSocket {
		t.Errorf("%s = %q, want %q", ShareSocketEnvVar, sockVal, c.cliSocket)
	}
	if prSockVal != c.cliSocket {
		t.Errorf("%s = %q, want %q", PrSocketEnvVar, prSockVal, c.cliSocket)
	}

	c.closeCliServer()
	if _, err := os.Stat(c.shareShimPath()); !os.IsNotExist(err) {
		t.Errorf("expected share shim to be removed on closeCliServer, stat err=%v", err)
	}
	if _, err := os.Stat(c.prShimPath()); !os.IsNotExist(err) {
		t.Errorf("expected pr shim to be removed on closeCliServer, stat err=%v", err)
	}
}

func TestShareCLI_SocketBeforeAndAfterSubcommand(t *testing.T) {
	srv, _ := startShareTestServer(t, "")
	c := startShareClient(t, srv)

	// Socket after subcommand (matches generated shim: exec ... share "$@" --socket <sock>)
	var stdout, stderr bytes.Buffer
	code := RunShareCLI([]string{
		"preview",
		"--port", "3000",
		"--label", "Web app",
		"--socket", c.cliSocket,
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("after-subcommand exit code = %d, stderr = %s", code, stderr.String())
	}
	if strings.TrimSpace(stdout.String()) != "/preview/env-1/3000/health" {
		t.Errorf("stdout = %q", stdout.String())
	}

	// Socket before subcommand
	stdout.Reset()
	stderr.Reset()
	code = RunShareCLI([]string{
		"--socket", c.cliSocket,
		"preview",
		"--port", "3000",
		"--label", "Web app",
	}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("before-subcommand exit code = %d, stderr = %s", code, stderr.String())
	}

	// Help with trailing --socket (e.g. kratis-share --help via shim)
	stdout.Reset()
	stderr.Reset()
	code = RunShareCLI([]string{"--help", "--socket", c.cliSocket}, &stdout, &stderr)
	if code != 0 {
		t.Fatalf("help exit code = %d, stderr = %s", code, stderr.String())
	}

	// No subcommand with trailing --socket (e.g. kratis-share via shim)
	stdout.Reset()
	stderr.Reset()
	code = RunShareCLI([]string{"--socket", c.cliSocket}, &stdout, &stderr)
	if code != 2 {
		t.Fatalf("missing-subcommand exit code = %d, want 2", code)
	}
}
