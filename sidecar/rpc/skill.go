package rpc

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"gopkg.in/yaml.v3"
)

const (
	// maxSkillArchiveBytes caps the decoded archive produced by kratis-skill write.
	// Base64 inflates the upload by 4/3 and the JSON envelope adds overhead, so
	// 8 MiB decodes to ~10.7 MB, staying under the 12 MB outbound frame limit.
	maxSkillArchiveBytes = 8 * 1024 * 1024
	maxSkillNameLength   = 64
	// maxSkillDescriptionLength mirrors the team_skill.description column.
	maxSkillDescriptionLength = 255
	// stagedSkillArchiveTTL bounds how long an unconsumed staged archive
	// survives. The approval timeout is 30 minutes, so an archive older than
	// one hour was abandoned (lost frame, control-plane error, dead execution).
	stagedSkillArchiveTTL = time.Hour
)

var skillNamePattern = regexp.MustCompile(`^[a-z0-9]+(-[a-z0-9]+)*$`)

// SkillRequest is the request sent by kratis-skill to the sidecar socket.
type SkillRequest struct {
	Action        string `json:"action"` // "write", "list", "show"
	Name          string `json:"name,omitempty"`
	ArchiveBase64 string `json:"archiveBase64,omitempty"`
}

// SkillResponse is the response returned for skill commands. Data carries the
// control-plane result JSON verbatim when OK is true.
type SkillResponse struct {
	OK    bool            `json:"ok"`
	Data  json.RawMessage `json:"data,omitempty"`
	Error string          `json:"error,omitempty"`
}

func (c *Client) handleSkillRequest(req SkillRequest) SkillResponse {
	execID := c.currentExecutionIDString()
	switch req.Action {
	case "write":
		if execID == "" {
			return SkillResponse{OK: false, Error: "no active execution to attribute the skill to"}
		}
		archive, err := base64.StdEncoding.DecodeString(req.ArchiveBase64)
		if err != nil {
			return SkillResponse{OK: false, Error: "archiveBase64 is not valid base64: " + err.Error()}
		}
		if len(archive) == 0 {
			return SkillResponse{OK: false, Error: "archiveBase64 decoded to an empty archive"}
		}
		if len(archive) > maxSkillArchiveBytes {
			return SkillResponse{OK: false, Error: fmt.Sprintf("skill archive exceeds %d bytes", maxSkillArchiveBytes)}
		}
		name, description := skillArchiveSkillMeta(archive)
		if name == "" {
			return SkillResponse{OK: false, Error: "unable to read a skill frontmatter from the archive; validate the skill first"}
		}
		// Stage outside the git working tree and ask the control plane for approval.
		// The archive stays in the state root until the decision; the control plane
		// reads it back only after approval, so the socket never blocks on a human.
		actionID := newHitlID()
		staged, err := c.stageSkillForApproval(actionID, archive)
		if err != nil {
			return SkillResponse{OK: false, Error: "unable to stage the skill for approval: " + err.Error()}
		}
		if err := c.requestSkillWriteApproval(execID, actionID, staged, name, description); err != nil {
			_ = os.Remove(staged.path)
			return SkillResponse{OK: false, Error: "unable to request the skill write approval: " + err.Error()}
		}
		data, err := json.Marshal(skillWritePendingResult{Status: "pending_approval", Name: name, ActionID: actionID})
		if err != nil {
			_ = os.Remove(staged.path)
			return SkillResponse{OK: false, Error: "unable to encode the write result: " + err.Error()}
		}
		return SkillResponse{OK: true, Data: data}
	case "list":
		return c.teamSkillRequest("env.team_skill_list", TeamSkillListParams{ExecutionID: execID})
	case "show":
		name := strings.TrimSpace(req.Name)
		if name == "" {
			return SkillResponse{OK: false, Error: "skill name is required"}
		}
		return c.teamSkillRequest("env.team_skill_show", TeamSkillShowParams{
			ExecutionID: execID,
			Name:        name,
		})
	case "validate":
		return SkillResponse{OK: false, Error: "validate runs locally and does not use the sidecar socket"}
	default:
		return SkillResponse{OK: false, Error: fmt.Sprintf("unknown skill action %q", req.Action)}
	}
}

func (c *Client) teamSkillRequest(method string, params any) SkillResponse {
	rpcResp, err := c.sendRequest(method, params)
	if err != nil {
		return SkillResponse{OK: false, Error: err.Error()}
	}
	if rpcResp.Error != nil {
		return SkillResponse{OK: false, Error: fmt.Sprintf("control plane rejected %s: %s", method, formatSkillRpcError(rpcResp.Error))}
	}
	return SkillResponse{OK: true, Data: rpcResp.Result}
}

// stagedSkillWrite is the staged archive the control plane reads back after
// the approval. Recorded in the HITL snapshot for integrity verification.
type stagedSkillWrite struct {
	path      string
	sha256    string
	sizeBytes int
}

// stageSkillForApproval writes the archive to the connector state root (outside
// the git working tree) with 0600 permissions.
func (c *Client) stageSkillForApproval(actionID string, archive []byte) (*stagedSkillWrite, error) {
	dir := c.statePath("skill_pending")
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return nil, err
	}
	c.pruneStagedSkillArchives()
	path := filepath.Join(dir, actionID+".tar.gz")
	if err := os.WriteFile(path, archive, 0o600); err != nil {
		return nil, err
	}
	sum := sha256.Sum256(archive)
	return &stagedSkillWrite{path: path, sha256: hex.EncodeToString(sum[:]), sizeBytes: len(archive)}, nil
}

// pruneStagedSkillArchives removes staged archives that no approval can still
// consume. The control plane deletes the archive when it consumes a decision,
// so anything older than the approval window was abandoned and would otherwise
// occupy the state root for the sandbox's lifetime.
func (c *Client) pruneStagedSkillArchives() {
	dir := c.statePath("skill_pending")
	entries, err := os.ReadDir(dir)
	if err != nil {
		return
	}
	cutoff := time.Now().Add(-stagedSkillArchiveTTL)
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		info, err := entry.Info()
		if err != nil || info.ModTime().After(cutoff) {
			continue
		}
		path := filepath.Join(dir, entry.Name())
		if err := os.Remove(path); err != nil {
			log.Printf("[skill] failed to prune stale staged archive %s: %v", path, err)
			continue
		}
		log.Printf("[skill] pruned stale staged archive %s", path)
	}
}

// requestSkillWriteApproval asks the control plane to hold a HITL approval for
// the staged write and returns once the request is sent. The decision never
// comes back here: on approval the control plane reads the staged archive via
// env.read_file_bytes and persists the skill; every outcome reaches the agent
// as a system steering turn. Routed through the standard approval HITL gate so
// team rules and topic allow-all apply as they do to agent shell commands.
func (c *Client) requestSkillWriteApproval(execID, actionID string, staged *stagedSkillWrite, name, description string) error {
	c.MarkAgentActivity()
	skillName := strings.TrimSpace(name)
	message := fmt.Sprintf("Agent wants to create or update team skill %q", skillName)
	if desc := strings.TrimSpace(description); desc != "" {
		message += " - " + desc
	}
	c.mu.Lock()
	id := c.nextID
	c.nextID++
	c.mu.Unlock()
	reqMsg := JsonRpcRequest{
		JsonRPC: "2.0",
		Method:  "env.hitl_activity",
		ID:      id,
		Params: HitlActivityParams{
			ActionID:    actionID,
			Message:     message,
			Kind:        HitlApproval,
			ExecutionID: execID,
			Command:     "kratis-skill write " + skillName,
			Title:       "Write team skill " + skillName,
			ToolKind:    "execute",
			Options: []PermissionOption{
				{OptionID: "allow_once", Name: "Allow", Kind: ApprovalAllowOnce},
				{OptionID: "reject_once", Name: "Reject", Kind: ApprovalRejectOnce},
			},
			SkillWrite: &SkillWriteStaged{
				Path:        staged.path,
				Sha256:      staged.sha256,
				SizeBytes:   staged.sizeBytes,
				Name:        skillName,
				Description: strings.TrimSpace(description),
			},
		},
	}
	return c.writeJSON(reqMsg)
}

type skillWritePendingResult struct {
	Status   string `json:"status"`
	Name     string `json:"name"`
	ActionID string `json:"actionId"`
}

// skillArchiveSkillMeta best-effort extracts the skill name and description
// from the packed archive to populate the approval prompt. The archive stays
// the source of truth for persistence; any failure yields empty values.
func skillArchiveSkillMeta(archive []byte) (string, string) {
	gz, err := gzip.NewReader(bytes.NewReader(archive))
	if err != nil {
		return "", ""
	}
	defer func() { _ = gz.Close() }()
	tr := tar.NewReader(gz)
	for {
		hdr, err := tr.Next()
		if err != nil {
			return "", ""
		}
		if hdr.Typeflag != tar.TypeReg || filepath.Base(hdr.Name) != "SKILL.md" {
			continue
		}
		content, err := io.ReadAll(io.LimitReader(tr, 1<<20))
		if err != nil {
			return "", ""
		}
		name, description, err := parseSkillFrontmatter(string(content))
		if err != nil {
			return "", ""
		}
		return name, description
	}
}

// formatSkillRpcError keeps the JSON-RPC message and appends the control-plane
// reason carried in error.data (InvalidParams puts the concrete detail there).
func formatSkillRpcError(rpcErr *JsonRpcError) string {
	if rpcErr.Data == nil {
		return rpcErr.Message
	}
	if text, ok := rpcErr.Data.(string); ok {
		if strings.TrimSpace(text) == "" {
			return rpcErr.Message
		}
		return rpcErr.Message + ": " + text
	}
	encoded, err := json.Marshal(rpcErr.Data)
	if err != nil || string(encoded) == "" || string(encoded) == "null" {
		return rpcErr.Message
	}
	return rpcErr.Message + ": " + string(encoded)
}

// RunSkillCLI executes the kratis-skill CLI subcommands ("write", "list",
// "show", "validate") and returns the process exit code.
func RunSkillCLI(args []string, stdout, stderr io.Writer) int {
	subcmd, rest, fallbackSocket := splitCliSubcommand(args)
	if subcmd == "" || subcmd == "-h" || subcmd == "--help" || subcmd == "help" {
		printSkillUsage(stderr)
		if subcmd == "" {
			return 2
		}
		return 0
	}

	if fallbackSocket != "" {
		rest = append(append([]string(nil), rest...), "--socket", fallbackSocket)
	}

	switch subcmd {
	case "write":
		return runSkillWriteCLI(rest, stdout, stderr)
	case "list":
		return runSkillListCLI(rest, stdout, stderr)
	case "show":
		return runSkillShowCLI(rest, stdout, stderr)
	case "validate":
		return runSkillValidateCLI(rest, stdout, stderr)
	default:
		_, _ = fmt.Fprintf(stderr, "kratis-skill: unknown subcommand %q\n", subcmd)
		printSkillUsage(stderr)
		return 2
	}
}

func printSkillUsage(w io.Writer) {
	_, _ = fmt.Fprintln(w, "Usage: kratis-skill <write|list|show|validate> [flags]")
	_, _ = fmt.Fprintln(w, "  write     Package a skill and request approval to persist it")
	_, _ = fmt.Fprintln(w, "  list      List the enabled team skills for your team")
	_, _ = fmt.Fprintln(w, "  show      Show one team skill's metadata by name")
	_, _ = fmt.Fprintln(w, "  validate  Validate skill frontmatter and structure offline")
}

type stagedSkill struct {
	name        string
	description string
	archive     []byte
}

// stageSkill validates the staged skill and packs it into a normalized .tar.gz
// archive with entries under <name>/.
func stageSkill(dir, file string) (*stagedSkill, error) {
	dirSet := strings.TrimSpace(dir) != ""
	fileSet := strings.TrimSpace(file) != ""
	if dirSet && fileSet {
		return nil, fmt.Errorf("--dir and --file must not be combined")
	}
	singleFile := fileSet
	var root, skillFile string
	if singleFile {
		abs, err := filepath.Abs(file)
		if err != nil {
			return nil, fmt.Errorf("invalid skill file path: %w", err)
		}
		info, err := os.Stat(abs)
		if err != nil {
			return nil, fmt.Errorf("cannot stat skill file %s: %w", abs, err)
		}
		if info.IsDir() {
			return nil, fmt.Errorf("skill file %s is a directory", abs)
		}
		skillFile = abs
	} else {
		dirArg := dir
		if !dirSet {
			wd, err := os.Getwd()
			if err != nil {
				return nil, fmt.Errorf("cannot resolve working directory: %w", err)
			}
			dirArg = wd
		}
		abs, err := filepath.Abs(dirArg)
		if err != nil {
			return nil, fmt.Errorf("invalid skill directory path: %w", err)
		}
		info, err := os.Stat(abs)
		if err != nil {
			return nil, fmt.Errorf("cannot stat skill directory %s: %w", abs, err)
		}
		if !info.IsDir() {
			return nil, fmt.Errorf("skill directory %s is not a directory", abs)
		}
		root = abs
		skillFile = filepath.Join(abs, "SKILL.md")
	}

	skillContent, err := os.ReadFile(skillFile) //nolint:gosec // G304: skill file provided by local agent via kratis-skill CLI
	if err != nil {
		return nil, fmt.Errorf("cannot read skill file %s: %w", skillFile, err)
	}
	name, description, err := parseSkillFrontmatter(string(skillContent))
	if err != nil {
		return nil, err
	}

	var archive []byte
	if singleFile {
		archive, err = packSkillArchiveFromFile(skillFile, skillContent, name)
	} else {
		archive, err = packSkillArchiveFromDir(root, name)
	}
	if err != nil {
		return nil, err
	}
	if len(archive) > maxSkillArchiveBytes {
		return nil, fmt.Errorf("skill archive exceeds %d bytes", maxSkillArchiveBytes)
	}
	return &stagedSkill{name: name, description: description, archive: archive}, nil
}

type skillFrontmatter struct {
	Name        string `yaml:"name"`
	Description string `yaml:"description"`
}

// parseSkillFrontmatter enforces the same constraints the control plane applies:
// a name matching ^[a-z0-9]+(-[a-z0-9]+)*$ (max 64) and a non-empty description
// (max 255).
func parseSkillFrontmatter(content string) (string, string, error) {
	normalized := strings.ReplaceAll(content, "\r\n", "\n")
	normalized = strings.TrimPrefix(normalized, "\uFEFF")
	if !strings.HasPrefix(normalized, "---\n") {
		return "", "", fmt.Errorf("skill file must start with YAML frontmatter")
	}
	rest := normalized[len("---\n"):]
	closing := strings.Index(rest, "\n---")
	if closing < 0 {
		return "", "", fmt.Errorf("skill frontmatter is not terminated")
	}
	var doc skillFrontmatter
	if err := yaml.Unmarshal([]byte(rest[:closing]), &doc); err != nil {
		return "", "", fmt.Errorf("invalid YAML frontmatter: %w", err)
	}
	name := strings.TrimSpace(doc.Name)
	if len(name) > maxSkillNameLength || !skillNamePattern.MatchString(name) {
		return "", "", fmt.Errorf(
			"skill frontmatter requires a name of up to %d lowercase letters, digits, and single hyphens",
			maxSkillNameLength)
	}
	description := strings.TrimSpace(doc.Description)
	if description == "" {
		return "", "", fmt.Errorf("skill frontmatter requires a description")
	}
	if utf8.RuneCountInString(description) > maxSkillDescriptionLength {
		return "", "", fmt.Errorf("skill description must be at most %d characters", maxSkillDescriptionLength)
	}
	return name, description, nil
}

func packSkillArchiveFromFile(skillFile string, skillContent []byte, name string) ([]byte, error) {
	info, err := os.Stat(skillFile)
	if err != nil {
		return nil, fmt.Errorf("cannot stat skill file %s: %w", skillFile, err)
	}
	return packArchive(func(tw *tar.Writer) error {
		return writeSkillTarEntry(tw, name+"/SKILL.md", int64(len(skillContent)), info.Mode(), skillContent)
	})
}

func packSkillArchiveFromDir(root, name string) ([]byte, error) {
	type entry struct {
		rel  string
		full string
		info fs.FileInfo
	}
	var entries []entry
	err := filepath.WalkDir(root, func(path string, _ fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if path == root {
			return nil
		}
		info, err := os.Lstat(path)
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("skill archive must not contain links: %s", path)
		}
		rel, err := filepath.Rel(root, path)
		if err != nil {
			return err
		}
		entries = append(entries, entry{
			rel:  filepath.ToSlash(filepath.Join(name, rel)),
			full: path,
			info: info,
		})
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("cannot walk skill directory %s: %w", root, err)
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].rel < entries[j].rel })
	return packArchive(func(tw *tar.Writer) error {
		for _, e := range entries {
			if e.info.IsDir() {
				continue
			}
			content, err := os.ReadFile(e.full) //nolint:gosec // G304: skill file provided by local agent via kratis-skill CLI
			if err != nil {
				return fmt.Errorf("cannot read skill file %s: %w", e.full, err)
			}
			if err := writeSkillTarEntry(tw, e.rel, int64(len(content)), e.info.Mode(), content); err != nil {
				return err
			}
		}
		return nil
	})
}

func packArchive(writeEntries func(tw *tar.Writer) error) ([]byte, error) {
	var buf bytes.Buffer
	gz := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gz)
	if err := writeEntries(tw); err != nil {
		return nil, err
	}
	if err := tw.Close(); err != nil {
		return nil, fmt.Errorf("cannot finalize skill archive: %w", err)
	}
	if err := gz.Close(); err != nil {
		return nil, fmt.Errorf("cannot finalize skill archive: %w", err)
	}
	return buf.Bytes(), nil
}

func writeSkillTarEntry(tw *tar.Writer, name string, size int64, mode fs.FileMode, content []byte) error {
	header := &tar.Header{
		Name:     name,
		Mode:     int64(mode.Perm()),
		Size:     size,
		Typeflag: tar.TypeReg,
	}
	if mode.Perm() == 0 {
		header.Mode = 0o600
	}
	if err := tw.WriteHeader(header); err != nil {
		return fmt.Errorf("cannot write skill archive entry %s: %w", name, err)
	}
	if _, err := tw.Write(content); err != nil {
		return fmt.Errorf("cannot write skill archive entry %s: %w", name, err)
	}
	return nil
}

func runSkillWriteCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-skill write", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dirFlag := fs.String("dir", "", "Directory holding the staged skill (must contain SKILL.md); defaults to the current directory")
	fileFlag := fs.String("file", "", "Single skill file to package instead of a directory")
	socketFlag := fs.String("socket", "", "Sidecar Unix socket path")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() != 0 {
		_, _ = fmt.Fprintf(stderr, "kratis-skill write: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		return 2
	}
	if strings.TrimSpace(*dirFlag) != "" && strings.TrimSpace(*fileFlag) != "" {
		_, _ = fmt.Fprintln(stderr, "kratis-skill write: --dir and --file must not be combined")
		return 2
	}
	stage, err := stageSkill(*dirFlag, *fileFlag)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill write: %v\n", err)
		return 1
	}

	socketPath := resolveCliSocket(*socketFlag, SkillSocketEnvVar)
	if socketPath == "" {
		printSocketMissingError(stderr, "kratis-skill write", SkillSocketEnvVar)
		return 1
	}

	resp, err := sendCliSocketRequest(socketPath, CliSocketRequest{
		Domain: "skill",
		Skill: &SkillRequest{
			Action:        "write",
			ArchiveBase64: base64.StdEncoding.EncodeToString(stage.archive),
		},
	}, cliSocketTimeout)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill write: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-skill write: %s\n", resp.Error)
		return 1
	}
	var result skillWritePendingResult
	if err := json.Unmarshal(resp.Data, &result); err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill write: invalid write result: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(stdout, "approval requested for %s (action %s); the skill will be written only after approval\n", result.Name, result.ActionID)
	return 0
}

func runSkillListCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-skill list", flag.ContinueOnError)
	fs.SetOutput(stderr)
	jsonFlag := fs.Bool("json", false, "Print the raw result as JSON")
	socketFlag := fs.String("socket", "", "Sidecar Unix socket path")

	if err := fs.Parse(args); err != nil {
		return 2
	}
	if fs.NArg() != 0 {
		_, _ = fmt.Fprintf(stderr, "kratis-skill list: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		return 2
	}
	socketPath := resolveCliSocket(*socketFlag, SkillSocketEnvVar)
	if socketPath == "" {
		printSocketMissingError(stderr, "kratis-skill list", SkillSocketEnvVar)
		return 1
	}
	resp, err := sendCliSocketRequest(socketPath, CliSocketRequest{
		Domain: "skill",
		Skill:  &SkillRequest{Action: "list"},
	}, cliSocketTimeout)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill list: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-skill list: %s\n", resp.Error)
		return 1
	}
	var result TeamSkillListResult
	if err := json.Unmarshal(resp.Data, &result); err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill list: invalid list result: %v\n", err)
		return 1
	}
	if *jsonFlag {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(result); err != nil {
			_, _ = fmt.Fprintf(stderr, "kratis-skill list: %v\n", err)
			return 1
		}
		return 0
	}
	for _, skill := range result.Skills {
		_, _ = fmt.Fprintf(stdout, "%s\t%s\n", skill.Name, skill.Description)
	}
	return 0
}

// parseFlagsInterspersed parses args like the stdlib flag package but tolerates
// positional arguments anywhere, e.g. `kratis-skill show name --json`.
func parseFlagsInterspersed(fs *flag.FlagSet, args []string) ([]string, error) {
	var positional []string
	rest := args
	for {
		if err := fs.Parse(rest); err != nil {
			return nil, err
		}
		rest = fs.Args()
		if len(rest) == 0 {
			break
		}
		positional = append(positional, rest[0])
		rest = rest[1:]
	}
	return positional, nil
}

func runSkillShowCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-skill show", flag.ContinueOnError)
	fs.SetOutput(stderr)
	jsonFlag := fs.Bool("json", false, "Print the raw result as JSON")
	socketFlag := fs.String("socket", "", "Sidecar Unix socket path")

	positional, err := parseFlagsInterspersed(fs, args)
	if err != nil {
		return 2
	}
	if len(positional) != 1 {
		_, _ = fmt.Fprintln(stderr, "kratis-skill show: exactly one skill name is required")
		return 2
	}
	name := strings.TrimSpace(positional[0])
	if !skillNamePattern.MatchString(name) {
		_, _ = fmt.Fprintf(stderr, "kratis-skill show: invalid skill name %q\n", name)
		return 2
	}

	socketPath := resolveCliSocket(*socketFlag, SkillSocketEnvVar)
	if socketPath == "" {
		printSocketMissingError(stderr, "kratis-skill show", SkillSocketEnvVar)
		return 1
	}
	resp, err := sendCliSocketRequest(socketPath, CliSocketRequest{
		Domain: "skill",
		Skill:  &SkillRequest{Action: "show", Name: name},
	}, cliSocketTimeout)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill show: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-skill show: %s\n", resp.Error)
		return 1
	}
	var result TeamSkillShowResult
	if err := json.Unmarshal(resp.Data, &result); err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill show: invalid show result: %v\n", err)
		return 1
	}
	if *jsonFlag {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(result); err != nil {
			_, _ = fmt.Fprintf(stderr, "kratis-skill show: %v\n", err)
			return 1
		}
		return 0
	}
	_, _ = fmt.Fprintf(stdout, "name: %s\ndescription: %s\nenabled: %t\nchecksumSha256: %s\n",
		result.Name, result.Description, result.Enabled, result.ChecksumSha256)
	if result.CreatedAt != "" {
		_, _ = fmt.Fprintf(stdout, "createdAt: %s\n", result.CreatedAt)
	}
	if result.UpdatedAt != "" {
		_, _ = fmt.Fprintf(stdout, "updatedAt: %s\n", result.UpdatedAt)
	}
	return 0
}

func runSkillValidateCLI(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("kratis-skill validate", flag.ContinueOnError)
	fs.SetOutput(stderr)
	dir := fs.String("dir", "", "Directory holding the staged skill (must contain SKILL.md); defaults to the current directory")
	file := fs.String("file", "", "Single skill file to validate instead of a directory")
	// The kratis-skill shim injects --socket for every subcommand; validate runs
	// offline and accepts the flag so shim invocations parse cleanly.
	_ = fs.String("socket", "", "Sidecar Unix socket path (ignored; validate runs offline)")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if strings.TrimSpace(*dir) != "" && strings.TrimSpace(*file) != "" {
		_, _ = fmt.Fprintln(stderr, "kratis-skill validate: --dir and --file must not be combined")
		return 2
	}
	if fs.NArg() != 0 {
		_, _ = fmt.Fprintf(stderr, "kratis-skill validate: unexpected arguments: %s\n", strings.Join(fs.Args(), " "))
		return 2
	}
	dirToUse, fileToUse := *dir, *file
	if strings.TrimSpace(dirToUse) == "" && strings.TrimSpace(fileToUse) == "" {
		dirToUse = "."
	}
	stage, err := stageSkill(dirToUse, fileToUse)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-skill validate: %v\n", err)
		return 1
	}
	_, _ = fmt.Fprintf(stdout, "valid: %s\n", stage.name)
	return 0
}
