package rpc

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// connectedFileBytesClient connects a client whose state root is isolated to a
// temp dir and returns it with the channel of frames the client writes.
func connectedFileBytesClient(t *testing.T) (*Client, chan []byte) {
	t.Helper()
	received := make(chan []byte, 16)
	srv := newTestServer(t, func(conn *websocket.Conn) {
		defer func() { _ = conn.Close() }()
		for {
			_, data, err := conn.ReadMessage()
			if err != nil {
				return
			}
			received <- data
		}
	})
	client := connectClient(t, wsURL(srv), "tok")
	errChan := make(chan error, 1)
	go client.readLoop(errChan)
	return client, received
}

func decodeResponseFrame(t *testing.T, frame []byte) (result json.RawMessage, rpcErr *JsonRpcError) {
	t.Helper()
	var resp struct {
		Result json.RawMessage `json:"result"`
		Error  *JsonRpcError   `json:"error"`
	}
	if err := json.Unmarshal(frame, &resp); err != nil {
		t.Fatalf("response frame is not JSON: %v\n%s", err, frame)
	}
	return resp.Result, resp.Error
}

func TestExecuteReadFileBytes_ReadsStagedFile(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	path := filepath.Join(pending, "action-1.tar.gz")
	content := []byte("fake-archive-bytes")
	if err := os.WriteFile(path, content, 0o600); err != nil {
		t.Fatalf("write staged file: %v", err)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: path, MaxBytes: 1024, DeleteAfterRead: false}, uint64(9001))
	frame := captureNextResponse(t, received)
	resultRaw, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr != nil {
		t.Fatalf("unexpected error: %+v", rpcErr)
	}
	var result ReadFileBytesResult
	if err := json.Unmarshal(resultRaw, &result); err != nil {
		t.Fatalf("decode result: %v", err)
	}
	if result.Path != path || result.Encoding != "base64" || result.SizeBytes != len(content) {
		t.Errorf("result = %+v", result)
	}
	decoded, err := base64.StdEncoding.DecodeString(result.Data)
	if err != nil {
		t.Fatalf("result data is not base64: %v", err)
	}
	if string(decoded) != string(content) {
		t.Errorf("decoded data = %q, want %q", decoded, content)
	}
	if _, err := os.Stat(path); err != nil {
		t.Errorf("staged file must survive deleteAfterRead=false: %v", err)
	}
}

func TestExecuteReadFileBytes_DeleteAfterReadRemovesFile(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	path := filepath.Join(pending, "action-2.tar.gz")
	if err := os.WriteFile(path, []byte("bytes"), 0o600); err != nil {
		t.Fatalf("write staged file: %v", err)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: path, MaxBytes: 1024, DeleteAfterRead: true}, uint64(9002))
	frame := captureNextResponse(t, received)
	_, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr != nil {
		t.Fatalf("unexpected error: %+v", rpcErr)
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Errorf("staged file must be deleted after deleteAfterRead=true, stat err = %v", err)
	}
}

func TestExecuteReadFileBytes_RejectsPathOutsideStateRoot(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	outside := filepath.Join(t.TempDir(), "secret.txt")
	if err := os.WriteFile(outside, []byte("secret"), 0o600); err != nil {
		t.Fatalf("write outside file: %v", err)
	}
	escape := filepath.Join(c.stateRoot(), "..", filepath.Base(outside))

	for _, path := range []string{outside, escape, "/etc/passwd"} {
		go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: path, MaxBytes: 1024}, uint64(9003))
		frame := captureNextResponse(t, received)
		_, rpcErr := decodeResponseFrame(t, frame)
		if rpcErr == nil {
			t.Errorf("path %q: expected error, got success", path)
			continue
		}
		if rpcErr.Code != -32602 {
			t.Errorf("path %q: error code = %d, want -32602", path, rpcErr.Code)
		}
	}
}

func TestExecuteReadFileBytes_EnforcesMaxBytes(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	path := filepath.Join(pending, "action-3.tar.gz")
	if err := os.WriteFile(path, []byte(strings.Repeat("x", 2048)), 0o600); err != nil {
		t.Fatalf("write staged file: %v", err)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: path, MaxBytes: 1024}, uint64(9004))
	frame := captureNextResponse(t, received)
	_, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr == nil {
		t.Fatal("expected error for file larger than maxBytes")
	}
	if rpcErr.Code != -32000 {
		t.Errorf("error code = %d, want -32000", rpcErr.Code)
	}
}

func TestExecuteReadFileBytes_RejectsBadParams(t *testing.T) {
	c, received := connectedFileBytesClient(t)

	for _, params := range []ReadFileBytesParams{
		{Path: "", MaxBytes: 1024},
		{Path: c.statePath("x"), MaxBytes: 0},
	} {
		go c.ExecuteReadFileBytes(params, uint64(9005))
		frame := captureNextResponse(t, received)
		_, rpcErr := decodeResponseFrame(t, frame)
		if rpcErr == nil || rpcErr.Code != -32602 {
			t.Errorf("params %+v: error = %+v, want -32602", params, rpcErr)
		}
	}

	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: pending, MaxBytes: 1024}, uint64(9006))
	frame := captureNextResponse(t, received)
	_, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr == nil || rpcErr.Code != -32602 {
		t.Errorf("directory path: error = %+v, want -32602", rpcErr)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: c.statePath("skill_pending", "missing.tar.gz"), MaxBytes: 1024}, uint64(9007))
	frame = captureNextResponse(t, received)
	_, rpcErr = decodeResponseFrame(t, frame)
	if rpcErr == nil || rpcErr.Code != -32000 {
		t.Errorf("missing file: error = %+v, want -32000", rpcErr)
	}
}

func TestExecuteReadFileBytes_RejectsSymlink(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	target := filepath.Join(pending, "target.tar.gz")
	if err := os.WriteFile(target, []byte("bytes"), 0o600); err != nil {
		t.Fatalf("write target file: %v", err)
	}
	link := filepath.Join(pending, "link.tar.gz")
	if err := os.Symlink(target, link); err != nil {
		t.Fatalf("create symlink: %v", err)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: link, MaxBytes: 1024}, uint64(9009))
	frame := captureNextResponse(t, received)
	_, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr == nil || rpcErr.Code != -32602 {
		t.Errorf("symlink path: error = %+v, want -32602", rpcErr)
	}
}

func TestExecuteReadFileBytes_RejectsFifo(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	fifo := filepath.Join(pending, "pipe.tar.gz")
	if err := syscall.Mkfifo(fifo, 0o600); err != nil {
		t.Fatalf("create fifo: %v", err)
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		c.ExecuteReadFileBytes(ReadFileBytesParams{Path: fifo, MaxBytes: 1024}, uint64(9010))
	}()
	frame := captureNextResponse(t, received)
	_, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr == nil || rpcErr.Code != -32602 {
		t.Errorf("fifo path: error = %+v, want -32602", rpcErr)
	}
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("reading a fifo must not block")
	}
}

func TestReadFileCapped_RejectsContentPastTheCap(t *testing.T) {
	path := filepath.Join(t.TempDir(), "grown.tar.gz")
	if err := os.WriteFile(path, []byte(strings.Repeat("x", 4096)), 0o600); err != nil {
		t.Fatalf("write file: %v", err)
	}

	if _, err := readFileCapped(path, 16); !errors.Is(err, errFileTooLarge) {
		t.Errorf("readFileCapped error = %v, want errFileTooLarge", err)
	}
	content, err := readFileCapped(path, 4096)
	if err != nil || len(content) != 4096 {
		t.Errorf("readFileCapped = %d bytes, err = %v, want 4096 bytes", len(content), err)
	}
}

func TestExecuteReadFileBytes_ClampsOversizedMaxBytesParam(t *testing.T) {
	c, received := connectedFileBytesClient(t)
	pending := c.statePath("skill_pending")
	if err := os.MkdirAll(pending, 0o750); err != nil {
		t.Fatalf("mkdir: %v", err)
	}
	path := filepath.Join(pending, "action-4.tar.gz")
	content := []byte("small")
	if err := os.WriteFile(path, content, 0o600); err != nil {
		t.Fatalf("write staged file: %v", err)
	}

	go c.ExecuteReadFileBytes(ReadFileBytesParams{Path: path, MaxBytes: 64 * 1024 * 1024}, uint64(9008))
	frame := captureNextResponse(t, received)
	resultRaw, rpcErr := decodeResponseFrame(t, frame)
	if rpcErr != nil {
		t.Fatalf("unexpected error: %+v", rpcErr)
	}
	var result ReadFileBytesResult
	if err := json.Unmarshal(resultRaw, &result); err != nil {
		t.Fatalf("decode result: %v", err)
	}
	decoded, err := base64.StdEncoding.DecodeString(result.Data)
	if err != nil || string(decoded) != string(content) {
		t.Errorf("decoded = %q, err = %v", decoded, err)
	}
}
