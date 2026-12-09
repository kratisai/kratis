package rpc

import (
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"
	"time"
)

const (
	prConsultTimeout             = 30*time.Minute + 15*time.Second
	prConsultResponseSlack       = 30 * time.Second
	prRpcTimeout                 = 25 * time.Second
	prBodyMaxKB                  = 64
	maxConsultFileBytes    int64 = 256 * 1024
)

type PrRequest struct {
	Type            string       `json:"type"`
	PrNumber        *int         `json:"prNumber,omitempty"`
	Cursor          *string      `json:"cursor,omitempty"`
	Limit           *int         `json:"limit,omitempty"`
	ItemID          string       `json:"itemId,omitempty"`
	IncludeOutdated bool         `json:"includeOutdated,omitempty"`
	UnresolvedOnly  bool         `json:"unresolvedOnly,omitempty"`
	IncludeLogs     bool         `json:"includeLogs,omitempty"`
	FailedOnly      bool         `json:"failedOnly,omitempty"`
	ThreadID        string       `json:"threadId,omitempty"`
	CommentID       string       `json:"commentId,omitempty"`
	General         bool         `json:"general,omitempty"`
	Body            string       `json:"body,omitempty"`
	Summary         string       `json:"summary,omitempty"`
	Assessment      string       `json:"assessment,omitempty"`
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
	OK    bool            `json:"ok"`
	Data  json.RawMessage `json:"data,omitempty"`
	Error string          `json:"error,omitempty"`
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
			ExecutionID: execID, PrNumber: req.PrNumber, ItemID: req.ItemID, IncludeLogs: &req.IncludeLogs,
		}, prRpcTimeout)
		return prRawResult(rpcResp, err, "pr_activity_item")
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
	if strings.TrimSpace(req.Summary) == "" || strings.TrimSpace(req.Assessment) == "" || len(req.Questions) == 0 {
		return PrResponse{OK: false, Error: "consult requires --summary, --assessment, and --form-file"}
	}
	if len(req.Body) > prBodyMaxKB*1024 {
		return PrResponse{OK: false, Error: fmt.Sprintf("reply body exceeds %d KiB", prBodyMaxKB)}
	}
	questions, err := translateConsultQuestions(req)
	if err != nil {
		return PrResponse{OK: false, Error: err.Error()}
	}
	message := "PR feedback: " + req.Summary + "\n\nAgent assessment: " + req.Assessment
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
		printPrUsage(stderr)
		return 2
	}
}

func printPrUsage(w io.Writer) {
	_, _ = fmt.Fprintln(w, "Usage: kratis-pr <status|activity|show|consult> [flags]")
	_, _ = fmt.Fprintln(w, "  status    Show pull request state and CI summary")
	_, _ = fmt.Fprintln(w, "  activity  List the pull request activity feed (threads, comments, reviews, CI), most recent first")
	_, _ = fmt.Fprintln(w, "  show      Show one activity item with its full body (kratis-pr show <id> [--logs])")
	_, _ = fmt.Fprintln(w, "  consult   Ask the user how to act on PR feedback")
}

type prFlags struct {
	set        *flag.FlagSet
	socket     *string
	pr         *int
	json       *bool
	unresolved *bool
	outdated   *bool
	logs       *bool
	failed     *bool
	thread     *string
	comment    *string
	general    *bool
	body       *string
	bodyFile   *string
	summary    *string
	assessment *string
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
		logs:       fs.Bool("logs", false, "Include bounded failure log tails"),
		failed:     fs.Bool("failed-only", false, "Only failed checks"),
		thread:     fs.String("thread-id", "", "Default review thread id"),
		comment:    fs.String("comment-id", "", "Default review comment id"),
		general:    fs.Bool("general", false, "Target top-level pull request discussion by default"),
		body:       fs.String("body", "", "Default reply body"),
		bodyFile:   fs.String("body-file", "", "Read default reply body from file (- for stdin)"),
		summary:    fs.String("summary", "", "Summary of PR feedback"),
		assessment: fs.String("assessment", "", "Agent assessment and evidence"),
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
	return runPrSocketCommand(f, PrRequest{
		Type: "show", PrNumber: f.prNumber(), ItemID: positional[0], IncludeLogs: *f.logs,
	}, stdout, stderr)
}

func runPrConsultCLI(args []string, stdout, stderr io.Writer) int {
	f := newPrFlags("consult", stderr)
	if err := f.set.Parse(args); err != nil {
		return 2
	}
	if strings.TrimSpace(*f.summary) == "" || strings.TrimSpace(*f.assessment) == "" {
		_, _ = fmt.Fprintln(stderr, "kratis-pr consult: --summary and --assessment are required")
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
		General: *f.general, Body: body, Summary: *f.summary, Assessment: *f.assessment, Questions: questions,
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
	if *f.json {
		_, _ = fmt.Fprintln(stdout, string(resp.Data))
		return 0
	}
	_, _ = fmt.Fprintln(stdout, formatPrData(resp.Data))
	return 0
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
