package rpc

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

const (
	CliSocketEnvVar   = "KRATIS_CLI_SOCKET"
	ShareSocketEnvVar = "KRATIS_SHARE_SOCKET"
	PrSocketEnvVar    = "KRATIS_PR_SOCKET"
	SkillSocketEnvVar = "KRATIS_SKILL_SOCKET"
	cliSocketTimeout  = 30 * time.Second
	// 16 MiB. Most CLI requests carry no file payloads, but kratis-skill write
	// uploads a base64-encoded archive (capped at 8 MiB decoded).
	maxCliRequest = 16 << 20
)

// CliSocketRequest multiplexes kratis-share, kratis-pr and kratis-skill commands
// over one private sidecar Unix socket.
type CliSocketRequest struct {
	Domain string        `json:"domain"`
	Share  *ShareRequest `json:"share,omitempty"`
	Pr     *PrRequest    `json:"pr,omitempty"`
	Skill  *SkillRequest `json:"skill,omitempty"`
}

// CliSocketResponse wraps the domain-specific response from the sidecar.
type CliSocketResponse struct {
	OK      bool            `json:"ok"`
	URL     string          `json:"url,omitempty"`
	Data    json.RawMessage `json:"data,omitempty"`
	Error   string          `json:"error,omitempty"`
	Warning string          `json:"warning,omitempty"`
}

func (c *Client) startCliServer() {
	// Bind under the state dir: /tmp cleanup orphans the shims mid-session.
	// One sidecar process owns the state root; predecessor socket dirs belong
	// to dead processes and are swept.
	baseDir := c.stateRoot()
	if stale, err := os.ReadDir(baseDir); err == nil {
		for _, entry := range stale {
			if strings.HasPrefix(entry.Name(), "kratis-cli-") {
				_ = os.RemoveAll(filepath.Join(baseDir, entry.Name()))
			}
		}
	}
	sockDir, err := os.MkdirTemp(baseDir, "kratis-cli-*")
	if err != nil {
		log.Printf("[CLI] failed to create socket temp dir: %v", err)
		return
	}
	socketPath := filepath.Join(sockDir, "cli.sock")
	addr, err := net.ResolveUnixAddr("unix", socketPath)
	if err != nil {
		log.Printf("[CLI] failed to resolve unix addr %s: %v", socketPath, err)
		_ = os.RemoveAll(sockDir)
		return
	}
	listener, err := net.ListenUnix("unix", addr)
	if err != nil {
		log.Printf("[CLI] failed to listen on %s: %v", socketPath, err)
		_ = os.RemoveAll(sockDir)
		return
	}
	_ = os.Chmod(socketPath, 0o600)

	c.mu.Lock()
	c.cliSocket = socketPath
	c.cliListener = listener
	c.cliSockDir = sockDir
	c.mu.Unlock()

	c.ensureCliShims(socketPath)

	go c.serveCliSocket(listener)
}

func (c *Client) closeCliServer() {
	c.mu.Lock()
	listener := c.cliListener
	sockDir := c.cliSockDir
	c.cliListener = nil
	c.cliSocket = ""
	c.cliSockDir = ""
	c.removeCliShims()
	c.mu.Unlock()

	if listener != nil {
		_ = listener.Close()
	}
	if sockDir != "" {
		_ = os.RemoveAll(sockDir)
	}
}

func isTransientAcceptError(err error) bool {
	return errors.Is(err, syscall.ECONNABORTED) ||
		errors.Is(err, syscall.EMFILE) ||
		errors.Is(err, syscall.ENFILE) ||
		errors.Is(err, syscall.EAGAIN) ||
		errors.Is(err, syscall.EINTR)
}

func (c *Client) serveCliSocket(listener *net.UnixListener) {
	for {
		conn, err := listener.AcceptUnix()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			if isTransientAcceptError(err) {
				log.Printf("[CLI] transient accept error: %v; retrying", err)
				time.Sleep(50 * time.Millisecond)
				continue
			}
			log.Printf("[CLI] accept error: %v; shutting down CLI socket", err)
			sockDir := ""
			c.mu.Lock()
			if c.cliListener == listener {
				sockDir = c.cliSockDir
				c.cliListener = nil
				c.cliSocket = ""
				c.cliSockDir = ""
				c.removeCliShims()
			}
			c.mu.Unlock()
			_ = listener.Close()
			if sockDir != "" {
				_ = os.RemoveAll(sockDir)
			}
			return
		}
		go c.handleCliConnection(conn)
	}
}

func (c *Client) cliBinDir() string {
	return c.statePath("bin")
}

func (c *Client) shareShimPath() string {
	return filepath.Join(c.cliBinDir(), "kratis-share")
}

func (c *Client) prShimPath() string {
	return filepath.Join(c.cliBinDir(), "kratis-pr")
}

func (c *Client) skillShimPath() string {
	return filepath.Join(c.cliBinDir(), "kratis-skill")
}

func (c *Client) removeCliShims() {
	_ = os.Remove(c.shareShimPath())
	_ = os.Remove(c.prShimPath())
	_ = os.Remove(c.skillShimPath())
}

func (c *Client) ensureCliShims(socketPath string) {
	exe, err := os.Executable()
	if err != nil || exe == "" {
		log.Printf("[CLI] failed to resolve executable path for shims: %v", err)
		return
	}
	binDir := c.cliBinDir()
	if err := os.MkdirAll(binDir, 0o700); err != nil {
		log.Printf("[CLI] failed to create bin dir %s: %v", binDir, err)
		return
	}
	for _, spec := range []struct {
		path string
		sub  string
	}{
		{path: c.shareShimPath(), sub: "share"},
		{path: c.prShimPath(), sub: "pr"},
		{path: c.skillShimPath(), sub: "skill"},
	} {
		shim := fmt.Sprintf("#!/bin/sh\nexec %s %s --socket %s \"$@\"\n",
			shellSingleQuote(exe), spec.sub, shellSingleQuote(socketPath))
		// 0700: owner-executable shim; owner-only keeps the private socket path restricted.
		if err := writeAtomicFile(spec.path, []byte(shim), 0o700); err != nil { //nolint:gosec // G306: executable CLI shim
			log.Printf("[CLI] failed to write shim %s: %v", spec.path, err)
		}
	}
}

// prepareAgentEnv refreshes the CLI shims for the current socket and snapshots the
// agent environment in one critical section (callers must not hold c.mu).
func (c *Client) prepareAgentEnv() []string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cliSocket != "" {
		c.ensureCliShims(c.cliSocket)
	}
	return c.agentEnvLocked()
}

// agentEnvLocked returns the agent/terminal environment (shim dir on PATH, socket
// env vars set). Callers must hold c.mu.
func (c *Client) agentEnvLocked() []string {
	env := os.Environ()
	binDir := c.cliBinDir()
	socketPath := c.cliSocket

	out := make([]string, 0, len(env)+4)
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
		case socketPath != "" && (strings.HasPrefix(entry, CliSocketEnvVar+"=") ||
			strings.HasPrefix(entry, ShareSocketEnvVar+"=") ||
			strings.HasPrefix(entry, PrSocketEnvVar+"=") ||
			strings.HasPrefix(entry, SkillSocketEnvVar+"=")):
			// Replaced below so only one value exists.
		default:
			out = append(out, entry)
		}
	}
	if !sawPath {
		out = append(out, "PATH="+binDir)
	}
	if socketPath != "" {
		out = append(out,
			CliSocketEnvVar+"="+socketPath,
			ShareSocketEnvVar+"="+socketPath,
			PrSocketEnvVar+"="+socketPath,
			SkillSocketEnvVar+"="+socketPath,
		)
	}
	return out
}

func shellSingleQuote(value string) string {
	return "'" + strings.ReplaceAll(value, "'", "'\\''") + "'"
}

func (c *Client) handleCliConnection(conn *net.UnixConn) {
	defer func() { _ = conn.Close() }()
	_ = conn.SetReadDeadline(time.Now().Add(cliSocketTimeout))
	_ = conn.SetWriteDeadline(time.Now().Add(cliSocketTimeout))

	var req CliSocketRequest
	if err := json.NewDecoder(io.LimitReader(conn, maxCliRequest)).Decode(&req); err != nil {
		c.writeCliResponse(conn, CliSocketResponse{OK: false, Error: "invalid CLI request: " + err.Error()})
		return
	}
	// The consult domain parks on a human decision that can outlast inner HITL timeouts.

	if req.Domain == "pr" && req.Pr != nil && req.Pr.Type == "consult" {
		_ = conn.SetWriteDeadline(time.Now().Add(prConsultTimeout + prConsultResponseSlack))
	}

	var resp CliSocketResponse
	switch req.Domain {
	case "share":
		if req.Share == nil {
			resp = CliSocketResponse{OK: false, Error: "missing share payload"}
		} else {
			shareResp := c.handleShareRequest(*req.Share)
			resp = CliSocketResponse{OK: shareResp.OK, URL: shareResp.URL, Error: shareResp.Error}
		}
	case "pr":
		if req.Pr == nil {
			resp = CliSocketResponse{OK: false, Error: "missing pr payload"}
		} else {
			prResp := c.handlePrRequest(*req.Pr)
			resp = CliSocketResponse{
				OK: prResp.OK, Data: prResp.Data, Error: prResp.Error, Warning: prResp.Warning,
			}
		}
	case "skill":
		if req.Skill == nil {
			resp = CliSocketResponse{OK: false, Error: "missing skill payload"}
		} else {
			skillResp := c.handleSkillRequest(*req.Skill)
			resp = CliSocketResponse{OK: skillResp.OK, Data: skillResp.Data, Error: skillResp.Error}
		}
	default:
		resp = CliSocketResponse{OK: false, Error: fmt.Sprintf("unknown CLI domain %q", req.Domain)}
	}
	c.writeCliResponse(conn, resp)
}

func (c *Client) writeCliResponse(conn *net.UnixConn, resp CliSocketResponse) {
	if err := json.NewEncoder(conn).Encode(resp); err != nil {
		log.Printf("[CLI] failed to write response: %v", err)
	}
}

func splitCliSubcommand(args []string) (string, []string, string) {
	socketPath := ""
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

func resolveCliSocket(flagVal string, domainEnvVar string) string {
	if trimmed := strings.TrimSpace(flagVal); trimmed != "" {
		return trimmed
	}
	if val := strings.TrimSpace(os.Getenv(domainEnvVar)); val != "" {
		return val
	}
	return strings.TrimSpace(os.Getenv(CliSocketEnvVar))
}

func sendCliSocketRequest(socketPath string, req CliSocketRequest, timeout time.Duration) (*CliSocketResponse, error) {
	conn, err := net.DialTimeout("unix", socketPath, 5*time.Second)
	if err != nil {
		return nil, fmt.Errorf("failed to connect to sidecar socket %s: %w", socketPath, err)
	}
	defer func() { _ = conn.Close() }()
	_ = conn.SetDeadline(time.Now().Add(timeout))

	if err := json.NewEncoder(conn).Encode(req); err != nil {
		return nil, fmt.Errorf("failed to send CLI request: %w", err)
	}
	var resp CliSocketResponse
	if err := json.NewDecoder(conn).Decode(&resp); err != nil {
		return nil, fmt.Errorf("failed to read CLI response: %w", err)
	}
	return &resp, nil
}

func printSocketMissingError(stderr io.Writer, tool, domainEnvVar string) {
	_, _ = fmt.Fprintf(stderr, "%s: sidecar socket not configured (%s / %s is empty)\n",
		tool, domainEnvVar, CliSocketEnvVar)
}
