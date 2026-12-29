package rpc

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	prConsultTimeout             = 30*time.Minute + 15*time.Second
	prConsultResponseSlack       = 30 * time.Second
	prRpcTimeout                 = 25 * time.Second
	prBodyMaxKB                  = 64
	maxConsultFileBytes    int64 = 256 * 1024
	ciLogsRelPath                = ".kratis/ci-logs"
	prPublishIntentHint          = "publishing is not a command: finish the report, stop all tool calls, and finish your response; a publish happens after your turn completes"
	prEndTurnIntentHint          = "there is no command to end the turn: stop all tool calls and finish your response; a publish happens after the turn completes"
)

// Streams grants straight from any control-plane replica to the sandbox; nothing is buffered.
var checkLogHTTP = &http.Client{Timeout: 10 * time.Minute}

type PrRequest struct {
	Type            string       `json:"type"`
	PrNumber        *int         `json:"prNumber,omitempty"`
	Cursor          *string      `json:"cursor,omitempty"`
	Limit           *int         `json:"limit,omitempty"`
	ItemID          string       `json:"itemId,omitempty"`
	IncludeOutdated bool         `json:"includeOutdated,omitempty"`
	UnresolvedOnly  bool         `json:"unresolvedOnly,omitempty"`
	IncludeLogs     bool         `json:"includeLogs,omitempty"`
	SavePath        string       `json:"savePath,omitempty"`
	FailedOnly      bool         `json:"failedOnly,omitempty"`
	ThreadID        string       `json:"threadId,omitempty"`
	CommentID       string       `json:"commentId,omitempty"`
	General         bool         `json:"general,omitempty"`
	Body            string       `json:"body,omitempty"`
	Message         string       `json:"message,omitempty"`
	Questions       []PrQuestion `json:"questions,omitempty"`
}

type PrQuestion struct {
	ID          string           `json:"id"`
	Title       string           `json:"title"`
	Description string           `json:"description,omitempty"`
	ReplyTarget *HitlReplyTarget `json:"replyTarget,omitempty"`
	Options     []PrOption       `json:"options"`
	Required    bool             `json:"required,omitempty"`
}

type PrOption struct {
	ID          string           `json:"id"`
	Label       string           `json:"label"`
	Description string           `json:"description,omitempty"`
	Kind        string           `json:"kind,omitempty"`
	Reply       *HitlReplyTarget `json:"reply,omitempty"`
	Action      string           `json:"action,omitempty"`
	Body        string           `json:"body,omitempty"`
}

type PrResponse struct {
	OK      bool            `json:"ok"`
	Data    json.RawMessage `json:"data,omitempty"`
	Error   string          `json:"error,omitempty"`
	Warning string          `json:"warning,omitempty"`
}

func (c *Client) handlePrRequest(req PrRequest) PrResponse {
	execID := c.currentExecutionIDString()
	if execID == "" {
		return PrResponse{OK: false, Error: "no active execution to inspect"}
	}
	switch req.Type {
	case "status":
		return c.handlePrStatus(execID, req)
	case "activity":
		params := PrActivityParams{
			ExecutionID: execID, PrNumber: req.PrNumber, Cursor: req.Cursor, Limit: req.Limit,
			UnresolvedOnly: &req.UnresolvedOnly, IncludeOutdated: &req.IncludeOutdated,
			FailedOnly: &req.FailedOnly,
		}
		rpcResp, err := c.sendRequestWithTimeout("env.pr_activity", params, prRpcTimeout)
		return prRawResult(rpcResp, err, "pr_activity")
	case "show":
		if strings.TrimSpace(req.ItemID) == "" {
			return PrResponse{OK: false, Error: "show requires an item id (see `kratis-pr activity`)"}
		}
		rpcResp, err := c.sendRequestWithTimeout("env.pr_activity_item", PrActivityItemParams{
			ExecutionID: execID, PrNumber: req.PrNumber, ItemID: req.ItemID,
			IncludeLogs: &req.IncludeLogs,
		}, prRpcTimeout)
		resp := prRawResult(rpcResp, err, "pr_activity_item")
		if !resp.OK || !req.IncludeLogs {
			return resp
		}
		return c.saveCheckLogTail(req.ItemID, req.SavePath, resp.Data)
	case "consult":
		return c.handlePrConsult(execID, req)
	default:
		return PrResponse{OK: false, Error: fmt.Sprintf("unknown PR command %q", req.Type)}
	}
}

func (c *Client) handlePrStatus(execID string, req PrRequest) PrResponse {
	one := 1
	rpcResp, err := c.sendRequestWithTimeout("env.pr_activity", PrActivityParams{
		ExecutionID: execID, PrNumber: req.PrNumber, Limit: &one,
	}, prRpcTimeout)
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	if rpcResp.Error != nil {
		return PrResponse{OK: false, Error: rpcResp.Error.Message}
	}
	var activity PrActivityResult
	if err := json.Unmarshal(rpcResp.Result, &activity); err != nil {
		return PrResponse{OK: false, Error: "invalid pr_activity result: " + err.Error()}
	}
	status := map[string]any{
		"prNumber": activity.PrNumber, "state": activity.State, "url": activity.URL,
		"headBranch": activity.HeadBranch, "baseBranch": activity.BaseBranch,
		"headSha": activity.HeadSHA, "checksState": activity.OverallState, "totalItems": activity.TotalItems,
	}
	data, err := json.Marshal(status)
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	return PrResponse{OK: true, Data: data}
}

func (c *Client) handlePrConsult(execID string, req PrRequest) PrResponse {
	message := strings.TrimSpace(req.Message)
	if message == "" {
		return PrResponse{OK: false, Error: "consult requires --message"}
	}
	if len(req.Body) > prBodyMaxKB*1024 {
		return PrResponse{OK: false, Error: fmt.Sprintf("reply body exceeds %d KiB", prBodyMaxKB)}
	}
	questions, err := translateConsultQuestions(req)
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	result, err := c.requestHitlWithTimeout(HitlActivityParams{
		ActionID:    newHitlID(),
		Message:     message,
		Kind:        HitlQuestion,
		ExecutionID: execID,
		Title:       "PR feedback consultation",
		Questions:   questions,
	}, prConsultTimeout)
	if err != nil {
		return PrResponse{OK: false, Error: "consultation ended without a decision: " + err.Error()}
	}
	if result.Response != HitlAnswered {
		return PrResponse{OK: false, Error: "the user declined or cancelled the consultation"}
	}
	data, err := json.Marshal(result.Content)
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	return PrResponse{OK: true, Data: data}
}

func prRawResult(rpcResp *JsonRpcResponse, err error, label string) PrResponse {
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	if rpcResp == nil {
		return PrResponse{OK: false, Error: "empty " + label + " response"}
	}
	if rpcResp.Error != nil {
		return PrResponse{OK: false, Error: rpcResp.Error.Message}
	}
	return PrResponse{OK: true, Data: rpcResp.Result}
}

func RunPrCLI(args []string, stdout, stderr io.Writer) int {
	subcmd, rest, socket := splitCliSubcommand(args)
	if subcmd == "" || subcmd == "-h" || subcmd == "--help" || subcmd == "help" {
		printPrUsage(stderr)
		if subcmd == "" {
			return 2
		}
		return 0
	}
	if socket != "" {
		rest = append(append([]string(nil), rest...), "--socket", socket)
	}
	switch subcmd {
	case "status":
		return runPrStatusCLI(rest, stdout, stderr)
	case "activity":
		return runPrActivityCLI(rest, stdout, stderr)
	case "show":
		return runPrShowCLI(rest, stdout, stderr)
	case "consult":
		return runPrConsultCLI(rest, stdout, stderr)
	default:
		_, _ = fmt.Fprintf(stderr, "kratis-pr: unknown subcommand %q\n", subcmd)
		if hint, ok := prIntentHint(subcmd); ok {
			_, _ = fmt.Fprintf(stderr, "kratis-pr: %s\n", hint)
		}
		printPrUsage(stderr)
		return 2
	}
}

// prIntentHint names the supported consult flow for subcommands agents try
// when they want to interact with the PR but no direct command exists.
func prIntentHint(subcmd string) (string, bool) {
	hints := map[string]string{
		"reply":    "posting replies is done through consult: build a form with one `kind: \"reply\"` option per thread and run `kratis-pr consult --message TEXT --form-file FORM.json`; the user approves and the control plane posts the replies",
		"comment":  "posting comments is done through consult: build a form with `kind: \"reply\"` options whose `reply` object carries `generalComment: true` for top-level comments and run `kratis-pr consult --message TEXT --form-file FORM.json`",
		"respond":  "responding to PR feedback is done through consult: run `kratis-pr consult --message TEXT --form-file FORM.json` with one question per thread",
		"publish":  prPublishIntentHint,
		"push":     prPublishIntentHint,
		"end-turn": prEndTurnIntentHint,
		"exit":     prEndTurnIntentHint,
	}
	if hint, ok := hints[subcmd]; ok {
		return hint, true
	}
	return "", false
}

func printPrUsage(w io.Writer) {
	_, _ = fmt.Fprintln(w, "Usage: kratis-pr <status|activity|show|consult> [flags]")
	_, _ = fmt.Fprintln(w, "  status    Show pull request state and CI summary")
	_, _ = fmt.Fprintln(w, "  activity  List the pull request activity feed (threads, comments, reviews, CI), most recent first")
	_, _ = fmt.Fprintln(w, "  show      Show one activity item; --save-logs streams its failure log to .kratis/ci-logs/")
	_, _ = fmt.Fprintln(w, "  consult   Respond to PR feedback: propose and confirm how to reply (one form covering all threads with --message and --form-file; approved replies are posted by the control plane)")
	_, _ = fmt.Fprintln(w, "  Publishing is not a command. A publish happens after your turn completes.")
}

type prFlags struct {
	set        *flag.FlagSet
	socket     *string
	pr         *int
	json       *bool
	unresolved *bool
	outdated   *bool
	logs       *bool
	saveLogs   *bool
	save       *string
	failed     *bool
	thread     *string
	comment    *string
	general    *bool
	body       *string
	bodyFile   *string
	message    *string
	formFile   *string
	cursor     *string
	limit      *int
}

func newPrFlags(name string, stderr io.Writer) *prFlags {
	fs := flag.NewFlagSet("kratis-pr "+name, flag.ContinueOnError)
	fs.SetOutput(stderr)
	return &prFlags{
		set: fs, socket: fs.String("socket", "", "Sidecar Unix socket path"),
		pr:         fs.Int("pr", 0, "Pull request number (defaults to the latest published change set)"),
		json:       fs.Bool("json", false, "Emit JSON"),
		unresolved: fs.Bool("unresolved", false, "Only unresolved review threads"),
		outdated:   fs.Bool("include-outdated", false, "Include outdated review threads"),
		logs:       fs.Bool("logs", false, "Saved failure log tail (alias of --save-logs)"),
		saveLogs:   fs.Bool("save-logs", false, "Save the failing check's log to .kratis/ci-logs/ and return the file path"),
		save:       fs.String("save", "", "Explicit path for the saved log tail (requires --logs or --save-logs)"),
		failed:     fs.Bool("failed-only", false, "Only failed checks"),
		thread:     fs.String("thread-id", "", "Default review thread id"),
		comment:    fs.String("comment-id", "", "Default review comment id"),
		general:    fs.Bool("general", false, "Target top-level pull request discussion by default"),
		body:       fs.String("body", "", "Default reply body"),
		bodyFile:   fs.String("body-file", "", "Read default reply body from file (- for stdin)"),
		message:    fs.String("message", "", "What the PR feedback asks and your assessment/evidence"),
		formFile:   fs.String("form-file", "", "JSON file containing questions and options"),
		cursor:     fs.String("cursor", "", "Pagination cursor from a previous activity call"),
		limit:      fs.Int("limit", 0, "Max activity items to return (server default 25, max 100)"),
	}
}

func (f *prFlags) prNumber() *int {
	if f.pr == nil || *f.pr == 0 {
		return nil
	}
	return f.pr
}

func runPrStatusCLI(args []string, stdout, stderr io.Writer) int {
	f := newPrFlags("status", stderr)
	if err := f.set.Parse(args); err != nil {
		return 2
	}
	return runPrSocketCommand(f, PrRequest{Type: "status", PrNumber: f.prNumber()}, stdout, stderr)
}

func runPrActivityCLI(args []string, stdout, stderr io.Writer) int {
	f := newPrFlags("activity", stderr)
	if err := f.set.Parse(args); err != nil {
		return 2
	}
	req := PrRequest{
		Type: "activity", PrNumber: f.prNumber(), IncludeOutdated: *f.outdated, UnresolvedOnly: *f.unresolved,
		FailedOnly: *f.failed,
	}
	if *f.cursor != "" {
		req.Cursor = f.cursor
	}
	if *f.limit > 0 {
		req.Limit = f.limit
	}
	return runPrSocketCommand(f, req, stdout, stderr)
}

func isPrValueFlag(fs *flag.FlagSet, arg string) bool {
	if !strings.HasPrefix(arg, "-") || strings.Contains(arg, "=") {
		return false
	}
	name := strings.TrimPrefix(strings.TrimPrefix(arg, "-"), "-")
	f := fs.Lookup(name)
	if f == nil {
		return false
	}
	bf, ok := f.Value.(interface{ IsBoolFlag() bool })
	return !ok || !bf.IsBoolFlag()
}

func runPrShowCLI(args []string, stdout, stderr io.Writer) int {
	// The item id is positional and may appear before or after flags; flags that take a value
	// consume the following token so it is never mistaken for the id.
	f := newPrFlags("show", stderr)
	var positional []string
	rest := make([]string, 0, len(args))
	consumeValue := false
	for _, arg := range args {
		if consumeValue {
			rest = append(rest, arg)
			consumeValue = false
			continue
		}
		if isPrValueFlag(f.set, arg) {
			rest = append(rest, arg)
			consumeValue = true
			continue
		}
		if strings.HasPrefix(arg, "-") {
			rest = append(rest, arg)
			continue
		}
		positional = append(positional, arg)
	}
	if err := f.set.Parse(rest); err != nil {
		return 2
	}
	if f.set.NArg() > 0 || len(positional) != 1 {
		_, _ = fmt.Fprintln(stderr, "kratis-pr show: exactly one item id argument is required (from `kratis-pr activity`)")
		return 2
	}
	wantLogs := *f.logs || *f.saveLogs
	if *f.save != "" && !wantLogs {
		_, _ = fmt.Fprintln(stderr, "kratis-pr show: --save requires --save-logs (or --logs)")
		return 2
	}
	return runPrSocketCommand(f, PrRequest{
		Type: "show", PrNumber: f.prNumber(), ItemID: positional[0], IncludeLogs: wantLogs, SavePath: *f.save,
	}, stdout, stderr)
}

func runPrConsultCLI(args []string, stdout, stderr io.Writer) int {
	f := newPrFlags("consult", stderr)
	if err := f.set.Parse(args); err != nil {
		return 2
	}
	if strings.TrimSpace(*f.message) == "" {
		_, _ = fmt.Fprintln(stderr, "kratis-pr consult: --message is required")
		return 2
	}
	body, err := resolvePrBody(*f.body, *f.bodyFile)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-pr consult: %v\n", err)
		return 2
	}
	questions, err := readPrForm(*f.formFile)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-pr consult: %v\n", err)
		return 2
	}
	return runPrSocketCommand(f, PrRequest{
		Type: "consult", PrNumber: f.prNumber(), ThreadID: *f.thread, CommentID: *f.comment,
		General: *f.general, Body: body, Message: strings.TrimSpace(*f.message), Questions: questions,
	}, stdout, stderr)
}

func readBoundedFile(path string, maxBytes int64) ([]byte, error) {
	if path == "-" {
		return io.ReadAll(io.LimitReader(os.Stdin, maxBytes+1))
	}
	info, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	if info.Size() > maxBytes {
		return nil, fmt.Errorf("file exceeds %d KiB", maxBytes/1024)
	}
	return os.ReadFile(path) //nolint:gosec // local agent-supplied consultation form
}

func readPrForm(path string) ([]PrQuestion, error) {
	if path == "" {
		return nil, fmt.Errorf("--form-file is required")
	}
	data, err := readBoundedFile(path, maxConsultFileBytes)
	if err != nil {
		return nil, fmt.Errorf("cannot read form: %w", err)
	}
	if int64(len(data)) > maxConsultFileBytes {
		return nil, fmt.Errorf("form file exceeds %d KiB", maxConsultFileBytes/1024)
	}
	var questions []PrQuestion
	if err := json.Unmarshal(data, &questions); err != nil {
		return nil, fmt.Errorf("invalid form JSON: %w", err)
	}
	return questions, nil
}

func resolvePrBody(body, bodyFile string) (string, error) {
	if body != "" {
		return body, nil
	}
	if bodyFile == "" {
		return "", nil
	}
	data, err := readBoundedFile(bodyFile, prBodyMaxKB*1024)
	if err != nil {
		return "", err
	}
	if len(data) > prBodyMaxKB*1024 {
		return "", fmt.Errorf("body file exceeds %d KiB", prBodyMaxKB)
	}
	return string(data), nil
}

func runPrSocketCommand(f *prFlags, req PrRequest, stdout, stderr io.Writer) int {
	socketPath := resolveCliSocket(*f.socket, PrSocketEnvVar)
	if socketPath == "" {
		printSocketMissingError(stderr, "kratis-pr", PrSocketEnvVar)
		return 1
	}
	timeout := cliSocketTimeout
	if req.Type == "consult" {
		timeout = prConsultTimeout + prConsultResponseSlack
	}
	resp, err := sendCliSocketRequest(socketPath, CliSocketRequest{
		Domain: "pr",
		Pr:     &req,
	}, timeout)
	if err != nil {
		_, _ = fmt.Fprintf(stderr, "kratis-pr: %v\n", err)
		return 1
	}
	if !resp.OK {
		_, _ = fmt.Fprintf(stderr, "kratis-pr: %s\n", resp.Error)
		return 1
	}
	if resp.Warning != "" {
		_, _ = fmt.Fprintf(stderr, "kratis-pr: %s\n", resp.Warning)
	}
	if *f.json {
		_, _ = fmt.Fprintln(stdout, string(resp.Data))
	} else {
		_, _ = fmt.Fprintln(stdout, formatPrData(resp.Data))
	}
	return 0
}

// saveCheckLogTail streams the granted log into the workspace and returns the result with the
// grant stripped, so the log never enters the agent context. Bytes write straight to a temp file
// that renames into place only after the upstream finished cleanly.
func (c *Client) saveCheckLogTail(itemID, savePath string, data []byte) PrResponse {
	var result PrActivityItemResult
	if err := json.Unmarshal(data, &result); err != nil {
		return PrResponse{OK: false, Error: "unexpected show response: " + err.Error()}
	}
	if result.LogDownload == nil || result.LogDownload.Path == "" || result.LogDownload.Token == "" {
		// Non-failed (or non-CI) items still deserve their full item back; logs just do not exist.
		return PrResponse{OK: true, Data: data, Warning: "no log is available for this item"}
	}
	path := strings.TrimSpace(savePath)
	if path == "" {
		path = filepath.Join(c.workspace, ciLogsRelPath, sanitizeLogFileName(itemID))
	}
	if dir := filepath.Dir(path); dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o700); err != nil { //nolint:gosec // sandbox workspace log dir
			return PrResponse{OK: false, Error: "cannot create " + dir + ": " + err.Error()}
		}
	}
	if err := c.streamCheckLogTo(result.LogDownload, path); err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	out, err := json.Marshal(prShowOutput{
		Type: result.Type, PrNumber: result.PrNumber, Item: result.Item, LogPath: path,
	})
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	return PrResponse{OK: true, Data: out}
}

// streamCheckLogTo writes the granted log to dest atomically: byte-for-byte to dest.part, renamed
// after a clean finish, so neither RAM buffering nor interrupted downloads leave a plausible file.
func (c *Client) streamCheckLogTo(grant *PrLogDownload, dest string) error {
	req, err := http.NewRequest(http.MethodGet, c.httpBase()+grant.Path, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+grant.Token)
	resp, err := checkLogHTTP.Do(req)
	if err != nil {
		return fmt.Errorf("log download failed: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		_, _ = io.Copy(io.Discard, resp.Body)
		return errors.New(logDownloadError(resp.StatusCode))
	}
	partPath := dest + ".part"
	part, err := os.OpenFile(partPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600) //nolint:gosec // path built from the workspace log dir
	if err != nil {                                                               //nolint:gosec // workspace log path
		return fmt.Errorf("cannot write %s: %w", partPath, err)
	}
	if _, err := io.Copy(part, resp.Body); err != nil {
		_ = part.Close()
		_ = os.Remove(partPath)
		return fmt.Errorf("log download interrupted: %w", err)
	}
	if err := part.Close(); err != nil {
		_ = os.Remove(partPath)
		return fmt.Errorf("cannot finish %s: %w", partPath, err)
	}
	if err := os.Rename(partPath, dest); err != nil {
		_ = os.Remove(partPath)
		return fmt.Errorf("cannot finalize %s: %w", dest, err)
	}
	return nil
}

func (c *Client) httpBase() string {
	base := strings.TrimSuffix(c.serverURL, "/ws/env")
	switch {
	case strings.HasPrefix(base, "wss://"):
		return "https://" + strings.TrimPrefix(base, "wss://")
	case strings.HasPrefix(base, "ws://"):
		return "http://" + strings.TrimPrefix(base, "ws://")
	default:
		return base
	}
}

func logDownloadError(status int) string {
	switch status {
	case http.StatusUnauthorized:
		return "download token expired; rerun kratis-pr show"
	case http.StatusForbidden:
		return "the token lacks permission to read this log"
	case http.StatusNotFound:
		return "no log is available for this check"
	default:
		return fmt.Sprintf("control plane returned %d", status)
	}
}

func sanitizeLogFileName(itemID string) string {
	var b strings.Builder
	for _, r := range itemID {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '-', r == '_', r == '.':
			b.WriteRune(r)
		default:
			b.WriteByte('-')
		}
	}
	return strings.Trim(b.String(), "-") + "-logs.txt"
}

// prShowOutput is the CLI-facing envelope of a saved log show; logPath is sidecar-local and never
// travels the control-plane protocol.
type prShowOutput struct {
	Type     PrActivityItemResultType `json:"type"`
	PrNumber int                      `json:"prNumber,omitempty"`
	Item     PrActivityItem           `json:"item"`
	LogPath  string                   `json:"logPath,omitempty"`
}

func formatPrData(data json.RawMessage) string {
	var value any
	if err := json.Unmarshal(data, &value); err != nil {
		return string(data)
	}
	pretty, err := json.MarshalIndent(value, "", "  ")
	if err != nil {
		return string(data)
	}
	return string(pretty)
}
