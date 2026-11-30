package rpc

import (
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	// maxAttachmentBytes is the decoded content cap. Base64 inflates content by 4/3 and the JSON
	// envelope adds overhead, so 6 MB decodes to ~8 MB base64, which stays comfortably under the
	// 12 MB outbound frame limit (and the control plane's inbound limit).
	maxAttachmentBytes = 6 * 1024 * 1024

	shareSocketTimeout = 30 * time.Second

	// ShareSocketEnvVar is set in the agent environment as a fallback when kratis-share is invoked
	// without --socket.
	ShareSocketEnvVar = "KRATIS_SHARE_SOCKET"
)

// ShareRequest is the newline-delimited JSON request sent by kratis-share to the sidecar socket.
type ShareRequest struct {
	Type         string `json:"type"` // "attachment" or "preview"
	File         string `json:"file,omitempty"`
	Kind         string `json:"kind,omitempty"`
	Title        string `json:"title,omitempty"`
	ContentType  string `json:"contentType,omitempty"`
	AttachmentID string `json:"attachmentId,omitempty"`
	Summary      string `json:"summary,omitempty"`
	Port         int    `json:"port,omitempty"`
	Label        string `json:"label,omitempty"`
	Path         string `json:"path,omitempty"`
	Description  string `json:"description,omitempty"`
}

// ShareResponse is the newline-delimited JSON response returned by the sidecar socket.
type ShareResponse struct {
	OK           bool   `json:"ok"`
	URL          string `json:"url,omitempty"`
	AttachmentID string `json:"attachmentId,omitempty"`
	Error        string `json:"error,omitempty"`
}

func (c *Client) startShareServer() {
	if c == nil {
		return
	}
	dir, err := os.MkdirTemp("", "kratis-share-*")
	if err != nil {
		log.Printf("[SHARE] failed to create socket directory: %v", err)
		return
	}
	socketPath := filepath.Join(dir, "share.sock")
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: socketPath, Net: "unix"})
	if err != nil {
		_ = os.RemoveAll(dir)
		log.Printf("[SHARE] failed to listen on %s: %v", socketPath, err)
		return
	}
	_ = os.Chmod(socketPath, 0o600)

	c.mu.Lock()
	c.shareSocket = socketPath
	c.shareListener = listener
	c.shareSockDir = dir
	c.mu.Unlock()

	go func() {
		for {
			conn, err := listener.AcceptUnix()
			if err != nil {
				return
			}
			go c.handleShareConnection(conn)
		}
	}()
}

func (c *Client) closeShareServer() {
	if c == nil {
		return
	}
	c.mu.Lock()
	listener := c.shareListener
	dir := c.shareSockDir
	c.shareListener = nil
	c.shareSocket = ""
	c.shareSockDir = ""
	c.mu.Unlock()

	if listener != nil {
		_ = listener.Close()
	}
	if dir != "" {
		_ = os.RemoveAll(dir)
	}
}

// shareBinDir returns the state-root bin directory prepended to the agent PATH.
func (c *Client) shareBinDir() string {
	return c.statePath("bin")
}

// shareShimPath returns the generated kratis-share executable shim path.
func (c *Client) shareShimPath() string {
	return filepath.Join(c.shareBinDir(), "kratis-share")
}

// ensureShareShim writes the kratis-share wrapper script pointing at this connector binary and
// its process-private Unix socket.
func (c *Client) ensureShareShim() {
	if c == nil {
		return
	}
	c.mu.Lock()
	socketPath := c.shareSocket
	c.mu.Unlock()
	if socketPath == "" {
		return
	}
	exe, err := os.Executable()
	if err != nil || exe == "" {
		exe = "kratis-connector"
	}
	binDir := c.shareBinDir()
	if err := os.MkdirAll(binDir, 0o750); err != nil {
		log.Printf("[SHARE] failed to create bin dir %s: %v", binDir, err)
		return
	}
	shim := fmt.Sprintf("#!/bin/sh\nexec %s share \"$@\" --socket %s\n",
		shellSingleQuote(exe), shellSingleQuote(socketPath))
	// 0700: owner-executable shim; owner-only keeps the private socket path restricted.
	if err := os.WriteFile(c.shareShimPath(), []byte(shim), 0o700); err != nil { //nolint:gosec // G306: executable CLI shim
		log.Printf("[SHARE] failed to write shim %s: %v", c.shareShimPath(), err)
	}
}

// agentEnv returns the environment for the ACP agent and its terminals with the kratis-share
// shim directory prepended to PATH and KRATIS_SHARE_SOCKET set.
func (c *Client) agentEnv() []string {
	env := os.Environ()
	binDir := c.shareBinDir()
	c.mu.Lock()
	socketPath := c.shareSocket
	c.mu.Unlock()

	out := make([]string, 0, len(env)+2)
	sawPath := false
	for _, entry := range env {
		switch {
		case strings.HasPrefix(entry, "PATH="):
			current := strings.TrimPrefix(entry, "PATH=")
			if current == "" {
				out = append(out, "PATH="+binDir)
			} else {
				out = append(out, "PATH="+binDir+string(os.PathListSeparator)+current)
			}
			sawPath = true
		case socketPath != "" && strings.HasPrefix(entry, ShareSocketEnvVar+"="):
			// Replaced below so only one value exists.
		default:
			out = append(out, entry)
		}
	}
	if !sawPath {
		out = append(out, "PATH="+binDir)
	}
	if socketPath != "" {
		out = append(out, ShareSocketEnvVar+"="+socketPath)
	}
	return out
}

func shellSingleQuote(value string) string {
	return "'" + strings.ReplaceAll(value, "'", "'\\''") + "'"
}

func (c *Client) handleShareConnection(conn *net.UnixConn) {
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(shareSocketTimeout))

	var req ShareRequest
	if err := json.NewDecoder(conn).Decode(&req); err != nil {
		c.writeShareResponse(conn, ShareResponse{OK: false, Error: "invalid share request: " + err.Error()})
		return
	}

	var resp ShareResponse
	switch req.Type {
	case "attachment":
		resp = c.handleShareAttachment(req)
	case "preview":
		resp = c.handleSharePreview(req)
	default:
		resp = ShareResponse{OK: false, Error: fmt.Sprintf("unknown share request type %q", req.Type)}
	}

	if resp.OK {
		log.Printf("[SHARE] %s shared: %s", req.Type, resp.URL)
	} else {
		log.Printf("[SHARE] %s failed: %s", req.Type, resp.Error)
	}
	c.writeShareResponse(conn, resp)
}

func (c *Client) writeShareResponse(conn *net.UnixConn, resp ShareResponse) {
	if err := json.NewEncoder(conn).Encode(resp); err != nil {
		log.Printf("[SHARE] failed to write response: %v", err)
	}
}

func (c *Client) handleShareAttachment(req ShareRequest) ShareResponse {
	if strings.TrimSpace(req.File) == "" {
		return ShareResponse{OK: false, Error: "attachment file path is required"}
	}
	if strings.TrimSpace(req.Title) == "" {
		return ShareResponse{OK: false, Error: "attachment title is required"}
	}
	info, err := os.Stat(req.File)
	if err != nil {
		return ShareResponse{OK: false, Error: "cannot stat attachment file: " + err.Error()}
	}
	if info.IsDir() {
		return ShareResponse{OK: false, Error: "attachment path is a directory"}
	}
	if info.Size() == 0 {
		return ShareResponse{OK: false, Error: "attachment file is empty"}
	}
	if info.Size() > maxAttachmentBytes {
		return ShareResponse{OK: false, Error: fmt.Sprintf("attachment exceeds %d bytes", maxAttachmentBytes)}
	}

	kind, contentType, err := resolveAttachmentKindAndType(req.Kind, req.ContentType, req.File)
	if err != nil {
		return ShareResponse{OK: false, Error: err.Error()}
	}

	content, err := os.ReadFile(req.File) //nolint:gosec // G304: file path provided by local agent via kratis-share CLI
	if err != nil {
		return ShareResponse{OK: false, Error: "cannot read attachment file: " + err.Error()}
	}
	if len(content) > maxAttachmentBytes {
		return ShareResponse{OK: false, Error: fmt.Sprintf("attachment exceeds %d bytes", maxAttachmentBytes)}
	}

	attachmentID := strings.TrimSpace(req.AttachmentID)
	if attachmentID == "" {
		attachmentID = strings.TrimSuffix(filepath.Base(req.File), filepath.Ext(req.File))
	}
	execID := c.currentExecutionIDString()
	if execID == "" {
		return ShareResponse{OK: false, Error: "no active execution to attribute the attachment to"}
	}

	rpcResp, err := c.sendRequest("env.attachment", AttachmentParams{
		ExecutionID:   execID,
		AttachmentID:  attachmentID,
		Kind:          kind,
		Title:         req.Title,
		ContentType:   contentType,
		ContentBase64: base64.StdEncoding.EncodeToString(content),
		Summary:       req.Summary,
	})
	if err != nil {
		return ShareResponse{OK: false, Error: err.Error()}
	}
	if rpcResp.Error != nil {
		return ShareResponse{OK: false, Error: fmt.Sprintf("control plane rejected attachment: %s", rpcResp.Error.Message)}
	}
	var result AttachmentResult
	if err := json.Unmarshal(rpcResp.Result, &result); err != nil {
		return ShareResponse{OK: false, Error: "invalid attachment result: " + err.Error()}
	}
	return ShareResponse{OK: true, URL: result.ViewURL, AttachmentID: result.AttachmentID}
}

func (c *Client) handleSharePreview(req ShareRequest) ShareResponse {
	if req.Port < 1 || req.Port > 65535 {
		return ShareResponse{OK: false, Error: fmt.Sprintf("preview port %d out of range (must be 1-65535)", req.Port)}
	}
	if strings.TrimSpace(req.Label) == "" {
		return ShareResponse{OK: false, Error: "preview label is required"}
	}
	execID := c.currentExecutionIDString()
	if execID == "" {
		return ShareResponse{OK: false, Error: "no active execution to attribute the preview to"}
	}

	rpcResp, err := c.sendRequest("env.preview", PreviewParams{
		ExecutionID: execID,
		Port:        req.Port,
		Label:       req.Label,
		Path:        req.Path,
		Description: req.Description,
	})
	if err != nil {
		return ShareResponse{OK: false, Error: err.Error()}
	}
	if rpcResp.Error != nil {
		return ShareResponse{OK: false, Error: fmt.Sprintf("control plane rejected preview: %s", rpcResp.Error.Message)}
	}
	var result PreviewResult
	if err := json.Unmarshal(rpcResp.Result, &result); err != nil {
		return ShareResponse{OK: false, Error: "invalid preview result: " + err.Error()}
	}
	return ShareResponse{OK: true, URL: result.PreviewURL}
}

func resolveAttachmentKindAndType(rawKind, rawContentType, filePath string) (AttachmentKind, string, error) {
	ext := strings.ToLower(filepath.Ext(filePath))
	inferredKind, inferredType := inferFromExtension(ext)

	kindStr := strings.ToLower(strings.TrimSpace(rawKind))
	contentType := strings.ToLower(strings.TrimSpace(rawContentType))

	if kindStr == "" && contentType != "" {
		if contentType == "text/markdown" {
			kindStr = string(AttachmentKindMarkdown)
		} else if strings.HasPrefix(contentType, "image/") {
			kindStr = string(AttachmentKindImage)
		}
	}
	if kindStr == "" {
		kindStr = string(inferredKind)
	}

	kind := AttachmentKind(kindStr)
	if kind != AttachmentKindImage && kind != AttachmentKindMarkdown {
		return "", "", fmt.Errorf("unsupported attachment kind (only image and markdown)")
	}

	if contentType == "" {
		contentType = inferredType
	}
	if contentType == "" {
		if kind == AttachmentKindMarkdown {
			contentType = "text/markdown"
		} else {
			return "", "", fmt.Errorf("cannot infer image content-type from extension %q (pass --content-type)", ext)
		}
	}

	if !isAllowedContentType(kind, contentType) {
		return "", "", fmt.Errorf("unsupported %s content-type: %s", kind, contentType)
	}
	return kind, contentType, nil
}

func inferFromExtension(ext string) (AttachmentKind, string) {
	switch ext {
	case ".png":
		return AttachmentKindImage, "image/png"
	case ".jpg", ".jpeg":
		return AttachmentKindImage, "image/jpeg"
	case ".webp":
		return AttachmentKindImage, "image/webp"
	case ".gif":
		return AttachmentKindImage, "image/gif"
	case ".svg":
		return AttachmentKindImage, "image/svg+xml"
	case ".md", ".markdown":
		return AttachmentKindMarkdown, "text/markdown"
	default:
		return "", ""
	}
}

func isAllowedContentType(kind AttachmentKind, contentType string) bool {
	if kind == AttachmentKindMarkdown {
		return contentType == "text/markdown"
	}
	switch contentType {
	case "image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif", "image/svg+xml":
		return true
	default:
		return false
	}
}

// currentExecutionIDString reads the current execution id under the client lock.
func (c *Client) currentExecutionIDString() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.currentExecutionID
}

// RunShareCLI executes the kratis-share CLI subcommands ("attachment" or "preview") and returns
// the process exit code.
func RunShareCLI(args []string, stdout, stderr io.Writer) int {
	subcmd, rest, fallbackSocket := splitShareSubcommand(args)
	if subcmd == "" || subcmd == "-h" || subcmd == "--help" || subcmd == "help" {
		printShareUsage(stderr)
		if subcmd == "" {
			return 2
		}
		return 0
	}

	if fallbackSocket != "" {
		rest = append(append([]string(nil), rest...), "--socket", fallbackSocket)
	}

	switch subcmd {
	case "attachment":
		return runShareAttachmentCLI(rest, stdout, stderr)
	case "preview":
		return runSharePreviewCLI(rest, stdout, stderr)
	default:
		_, _ = fmt.Fprintf(stderr, "kratis-share: unknown subcommand %q\n", subcmd)
		printShareUsage(stderr)
		return 2
	}
}

// splitShareSubcommand extracts a leading --socket flag (if placed before the subcommand) so
// callers work regardless of whether --socket precedes or follows the subcommand.
func splitShareSubcommand(args []string) (subcmd string, rest []string, socketPath string) {
	i := 0
	for i < len(args) {
		arg := args[i]
		if arg == "--socket" && i+1 < len(args) {
			socketPath = args[i+1]
			i += 2
			continue
		}
		if strings.HasPrefix(arg, "--socket=") {
			socketPath = strings.TrimPrefix(arg, "--socket=")
			i++
			continue
		}
		return arg, args[i+1:], socketPath
	}
	return "", nil, socketPath
}

func printShareUsage(w io.Writer) {
	_, _ = fmt.Fprintln(w, "Usage: kratis-share <attachment|preview> [flags]")
	_, _ = fmt.Fprintln(w, "  attachment  Share an image or markdown file with the user")
	_, _ = fmt.Fprintln(w, "  preview     Share a sandbox-local HTTP preview URL with the user")
}

func runShareAttachmentCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-share attachment", flag.ContinueOnError)
	fs.SetOutput(stderr)
	fileFlag := fs.String("file", "", "Path to image or markdown file (under 6 MB)")
	titleFlag := fs.String("title", "", "Title shown in the task activity log")
	kindFlag := fs.String("kind", "", "Attachment kind: image or markdown (inferred from extension if omitted)")
	contentTypeFlag := fs.String("content-type", "", "MIME content type (inferred from extension if omitted)")
	idFlag := fs.String("id", "", "Unique attachment ID (defaults to filename stem)")
	summaryFlag := fs.String("summary", "", "Optional summary")
	socketFlag := fs.String("socket", "", "Sidecar Unix socket path")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if strings.TrimSpace(*fileFlag) == "" {
		_, _ = fmt.Fprintln(stderr, "kratis-share attachment: --file is required")
		return 2
	}
	if strings.TrimSpace(*titleFlag) == "" {
		_, _ = fmt.Fprintln(stderr, "kratis-share attachment: --title is required")
		return 2
	}

	absFile, err := filepath.Abs(*fileFlag)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: invalid file path: %v\n", err)
		return 1
	}
	info, err := os.Stat(absFile)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %v\n", err)
		return 1
	}
	if info.IsDir() {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %s is a directory\n", absFile)
		return 1
	}
	if info.Size() == 0 {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %s is empty\n", absFile)
		return 1
	}
	if info.Size() > maxAttachmentBytes {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: attachment exceeds %d bytes (%d bytes)\n", maxAttachmentBytes, info.Size())
		return 1
	}

	kind, contentType, err := resolveAttachmentKindAndType(*kindFlag, *contentTypeFlag, absFile)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %v\n", err)
		return 1
	}

	socketPath := resolveShareSocket(*socketFlag)
	if socketPath == "" {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: sidecar socket not configured (%s is empty)\n", ShareSocketEnvVar)
		return 1
	}

	resp, err := sendShareSocketRequest(socketPath, ShareRequest{
		Type:         "attachment",
		File:         absFile,
		Kind:         string(kind),
		Title:        *titleFlag,
		ContentType:  contentType,
		AttachmentID: *idFlag,
		Summary:      *summaryFlag,
	})
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-share attachment: %s\n", resp.Error)
		return 1
	}
	_, _ = fmt.Fprintln(stdout, resp.URL)
	return 0
}

func runSharePreviewCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-share preview", flag.ContinueOnError)
	fs.SetOutput(stderr)
	portFlag := fs.Int("port", 0, "Sandbox-local port (1-65535)")
	labelFlag := fs.String("label", "", "Label shown in the task activity log")
	pathFlag := fs.String("path", "", "Optional path appended to the preview base")
	descFlag := fs.String("description", "", "Optional description")
	socketFlag := fs.String("socket", "", "Sidecar Unix socket path")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *portFlag < 1 || *portFlag > 65535 {
		_, _ = fmt.Fprintln(stderr, "kratis-share preview: --port must be between 1 and 65535")
		return 2
	}
	if strings.TrimSpace(*labelFlag) == "" {
		_, _ = fmt.Fprintln(stderr, "kratis-share preview: --label is required")
		return 2
	}

	socketPath := resolveShareSocket(*socketFlag)
	if socketPath == "" {
		_, _ = fmt.Fprintf(stderr, "kratis-share preview: sidecar socket not configured (%s is empty)\n", ShareSocketEnvVar)
		return 1
	}

	resp, err := sendShareSocketRequest(socketPath, ShareRequest{
		Type:        "preview",
		Port:        *portFlag,
		Label:       *labelFlag,
		Path:        *pathFlag,
		Description: *descFlag,
	})
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-share preview: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-share preview: %s\n", resp.Error)
		return 1
	}
	_, _ = fmt.Fprintln(stdout, resp.URL)
	return 0
}

func resolveShareSocket(flagVal string) string {
	if trimmed := strings.TrimSpace(flagVal); trimmed != "" {
		return trimmed
	}
	return strings.TrimSpace(os.Getenv(ShareSocketEnvVar))
}

func sendShareSocketRequest(socketPath string, req ShareRequest) (*ShareResponse, error) {
	conn, err := net.DialTimeout("unix", socketPath, 5*time.Second)
	if err != nil {
		return nil, fmt.Errorf("failed to connect to sidecar socket %s: %w", socketPath, err)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(shareSocketTimeout))

	if err := json.NewEncoder(conn).Encode(req); err != nil {
		return nil, fmt.Errorf("failed to send share request: %w", err)
	}
	var resp ShareResponse
	if err := json.NewDecoder(conn).Decode(&resp); err != nil {
		return nil, fmt.Errorf("failed to read share response: %w", err)
	}
	return &resp, nil
}
