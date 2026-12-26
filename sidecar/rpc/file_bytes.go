package rpc

import (
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"syscall"
)

// maxReadFileBytesBytes caps env.read_file_bytes both ways: a larger file is
// refused, and maxBytes params are clamped down. 8 MiB stays below the
// maxOutboundFrameBytes limit after base64 inflation (~10.7 MiB).
const maxReadFileBytesBytes = 8 * 1024 * 1024

// errFileTooLarge marks a file that grew past the requested cap between the
// pre-read stat and the read itself.
var errFileTooLarge = errors.New("file exceeds the maxBytes cap")

// ExecuteReadFileBytes reads raw bytes of a file staged in the connector's state
// root — the control plane consumes staged skill archives this way after the
// HITL approval. Paths outside the state root are refused; nothing else is read.
func (c *Client) ExecuteReadFileBytes(params ReadFileBytesParams, reqID interface{}) {
	if params.Path == "" {
		c.sendErrorResponse(reqID, -32602, "Invalid params: 'path' is required", "")
		return
	}
	if params.MaxBytes < 1 {
		c.sendErrorResponse(reqID, -32602, "Invalid params: 'maxBytes' must be at least 1", params.MaxBytes)
		return
	}
	root, err := filepath.Abs(c.stateRoot())
	if err != nil {
		c.sendErrorResponse(reqID, -32000, "State root is not resolvable", err.Error())
		return
	}
	var abs string
	if filepath.IsAbs(params.Path) {
		abs, err = filepath.Abs(params.Path)
		if err != nil || !pathWithin(root, abs) {
			c.sendErrorResponse(reqID, -32602, "Invalid path: outside state root", params.Path)
			return
		}
	} else {
		clean := filepath.Clean(params.Path)
		if params.ExecutionID == "" || clean == ".." || strings.HasPrefix(clean, ".."+string(os.PathSeparator)) {
			c.sendErrorResponse(reqID, -32602, "Invalid path: outside state root", params.Path)
			return
		}
		workspace, err := filepath.Abs(c.resolveWorkspace())
		if err != nil {
			c.sendErrorResponse(reqID, -32000, "Workspace is not resolvable", err.Error())
			return
		}
		abs = filepath.Join(workspace, clean)
		if !pathWithin(workspace, abs) || !pathWithin(root, abs) {
			c.sendErrorResponse(reqID, -32602, "Invalid path: outside state root", params.Path)
			return
		}
	}
	// Lstat, not Stat: a symlink is refused instead of followed, and only regular
	// files are served — directories, FIFOs, and device nodes never reach a read.
	info, err := os.Lstat(abs)
	if err != nil {
		c.sendErrorResponse(reqID, -32000, "File not found or unreadable", err.Error())
		return
	}
	if !info.Mode().IsRegular() {
		c.sendErrorResponse(reqID, -32602, "Invalid path: not a regular file", params.Path)
		return
	}
	maxBytes := params.MaxBytes
	if maxBytes > maxReadFileBytesBytes {
		maxBytes = maxReadFileBytesBytes
	}
	if info.Size() > int64(maxBytes) {
		c.sendErrorResponse(reqID, -32000,
			fmt.Sprintf("File exceeds the %d byte maxBytes cap", maxBytes), params.Path)
		return
	}
	content, err := readFileCapped(abs, int64(maxBytes))
	if err != nil {
		if errors.Is(err, errFileTooLarge) {
			c.sendErrorResponse(reqID, -32000,
				fmt.Sprintf("File exceeds the %d byte maxBytes cap", maxBytes), params.Path)
			return
		}
		c.sendErrorResponse(reqID, -32000, "File not found or unreadable", err.Error())
		return
	}
	if params.DeleteAfterRead {
		if err := os.Remove(abs); err != nil {
			// The bytes are already read safely; a stale staged file is logged, not fatal.
			log.Printf("[read_file_bytes] failed to delete staged file %s: %v", abs, err)
		}
	}
	c.sendSuccessResponse(reqID, ReadFileBytesResult{
		Path:      params.Path,
		SizeBytes: len(content),
		Encoding:  ReadFileBytesEncodingBase64,
		Data:      base64.StdEncoding.EncodeToString(content),
	})
}

// readFileCapped reads at most maxBytes bytes. It reads one byte past the cap
// so a file grown after the pre-read stat is detected instead of producing an
// oversized response frame. The file is opened non-blocking so a FIFO swapped in
// after the Lstat cannot block the read forever.
func readFileCapped(path string, maxBytes int64) ([]byte, error) {
	file, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NONBLOCK, 0) //nolint:gosec // G304: path constrained to the connector state root by the caller
	if err != nil {
		return nil, err
	}
	defer func() { _ = file.Close() }()
	content, err := io.ReadAll(io.LimitReader(file, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(content)) > maxBytes {
		return nil, errFileTooLarge
	}
	return content, nil
}
