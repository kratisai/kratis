package rpc

import (
	"encoding/json"

	"kratis-connector/acp"
	"kratis-connector/runner"
)

// JsonRpcRequest represents a JSON-RPC 2.0 request or notification.
type JsonRpcRequest struct {
	JsonRPC string      `json:"jsonrpc"`
	Method  string      `json:"method"`
	Params  interface{} `json:"params,omitempty"`
	ID      interface{} `json:"id,omitempty"`
}

// JsonRpcResponse represents a JSON-RPC 2.0 response.
type JsonRpcResponse struct {
	JsonRPC string          `json:"jsonrpc"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *JsonRpcError   `json:"error,omitempty"`
	ID      interface{}     `json:"id"`
}

// JsonRpcError represents a JSON-RPC 2.0 error object.
type JsonRpcError struct {
	Code    int         `json:"code"`
	Message string      `json:"message"`
	Data    interface{} `json:"data,omitempty"`
}

// ActivityType aliases the acp package's closed set of env.activity activityType values.
type ActivityType = acp.ActivityType

// ActivityStatus aliases the acp package's closed set of env.activity status values.
type ActivityStatus = acp.ActivityStatus

// StopReason is the closed set of ACP session/prompt stop reasons.
type StopReason string

const (
	StopReasonEndTurn         StopReason = "end_turn"
	StopReasonMaxTokens       StopReason = "max_tokens"
	StopReasonMaxTurnRequests StopReason = "max_turn_requests"
	StopReasonRefusal         StopReason = "refusal"
	StopReasonCancelled       StopReason = "cancelled"
)

// ValidStopReasons is the set of accepted ACP stop reasons.
var ValidStopReasons = map[StopReason]bool{
	StopReasonEndTurn:         true,
	StopReasonMaxTokens:       true,
	StopReasonMaxTurnRequests: true,
	StopReasonRefusal:         true,
	StopReasonCancelled:       true,
}

// OutputStream is stdout, stderr, or agent for env.output.
type OutputStream string

const (
	StreamStdout OutputStream = "stdout"
	StreamStderr OutputStream = "stderr"
	StreamAgent  OutputStream = runner.AgentStream
)

// CheckoutStatus is the closed set of env.checkout_complete status values.
type CheckoutStatus string

const (
	CheckoutSuccess CheckoutStatus = "success"
	CheckoutFailed  CheckoutStatus = "failed"
)

// ExecStatus is the closed set of env.exec result status values.
type ExecStatus string

const (
	ExecCompleted ExecStatus = "completed"
	ExecFailed    ExecStatus = "failed"
)

// LaunchStatus is the closed set of env.launch_acp_agent result status values.
type LaunchStatus string

const (
	LaunchLaunched LaunchStatus = "launched"
	LaunchFailed   LaunchStatus = "failed"
)

// PromptStatus is the closed set of env.acp_prompt result status values.
// PromptAccepted acknowledges that the sidecar has taken ownership of the turn.
type PromptStatus string

const (
	PromptAccepted  PromptStatus = "accepted"
	PromptCompleted PromptStatus = "completed"
	PromptFailed    PromptStatus = "failed"
)

// CancelAgentStatus is the closed set of env.cancel_agent result status values.
type CancelAgentStatus string

const (
	CancelAgentCompleted CancelAgentStatus = "completed"
	CancelAgentCancelled CancelAgentStatus = "cancelled"
)

// ApplySkillsStatus is the closed set of env.apply_skills result status values.
type ApplySkillsStatus string

const (
	ApplySkillsApplied ApplySkillsStatus = "applied"
	ApplySkillsFailed  ApplySkillsStatus = "failed"
)

// RegisterResultType is the discriminator for the env.register result payload.
type RegisterResultType string

const RegisterResultTypeEnvRegister RegisterResultType = "env_register"

// RegisterStatus is the closed set of env.register result status values.
type RegisterStatus string

const (
	RegisterStatusRegistered  RegisterStatus = "registered"
	RegisterStatusReconnected RegisterStatus = "reconnected"
)

// HeartbeatResultType is the discriminator for the env.heartbeat result payload.
type HeartbeatResultType string

const HeartbeatResultTypeEnvHeartbeat HeartbeatResultType = "env_heartbeat"

// HeartbeatStatus is the only valid env.heartbeat result status.
type HeartbeatStatus string

const HeartbeatStatusOK HeartbeatStatus = "ok"

// GitAuthStatus is the only valid env.registerGitAuth and env.registerGitIdentity result status.
type GitAuthStatus string

const GitAuthStatusSuccess GitAuthStatus = "success"

// CredentialType is the closed set of credential types for env.registerGitAuth.
type CredentialType string

const (
	CredentialTypeGitHubApp CredentialType = "GITHUB_APP" //nolint:gosec // G101 false positive: protocol type discriminator, not a credential
	CredentialTypePAT       CredentialType = "PAT"
	CredentialTypeSSHKey    CredentialType = "SSH_KEY"
)

type RegisterParams struct {
	Token              string   `json:"token"`
	IsReconnect        bool     `json:"isReconnect,omitempty"`
	ActiveAcpSessionID string   `json:"activeAcpSessionId,omitempty"`
	HasActiveAgent     bool     `json:"hasActiveAgent,omitempty"`
	HasWorkspaceRepo   bool     `json:"hasWorkspaceRepo,omitempty"`
	LastEventSequence  int64    `json:"lastEventSequence,omitempty"`
	PendingHitlIDs     []string `json:"pendingHitlIds,omitempty"`
	ProtocolVersion    int      `json:"protocolVersion,omitempty"`
	ConnectorVersion   string   `json:"connectorVersion,omitempty"`
}

// RegisterResult is the success result payload for the env.register method.
type RegisterResult struct {
	Type          RegisterResultType `json:"type"`
	Status        RegisterStatus     `json:"status"`
	EnvironmentID string             `json:"environmentId"`
}

// HeartbeatParams is the parameters payload for the env.heartbeat method.
type HeartbeatParams struct{}

// HeartbeatResult is the success result payload for the env.heartbeat method.
type HeartbeatResult struct {
	Type   HeartbeatResultType `json:"type"`
	Status HeartbeatStatus     `json:"status"`
}

// GitTokenParams is the parameters payload for the env.git_token method.
type GitTokenParams struct{}

// GitTokenResult is the success result payload for the env.git_token method.
type GitTokenResult struct {
	Token string `json:"token"`
}

// ExecParams is the payload sent from server to execute a shell command.
type ExecParams struct {
	Command     string `json:"command"`
	PersistEnv  bool   `json:"persistEnv,omitempty"`
	ExecutionID string `json:"executionId"`
}

// ExecResult is the success response payload for env.exec.
type ExecResult struct {
	Status   ExecStatus `json:"status"`
	ExitCode int        `json:"exitCode"`
	Error    string     `json:"error,omitempty"`
}

// PermissionOption is one selectable option offered to the user for a HITL
// approval request.
// ApprovalOptionKind is the closed set of ACP PermissionOptionKind values.
type ApprovalOptionKind string

const (
	ApprovalAllowOnce    ApprovalOptionKind = "allow_once"
	ApprovalAllowAlways  ApprovalOptionKind = "allow_always"
	ApprovalRejectOnce   ApprovalOptionKind = "reject_once"
	ApprovalRejectAlways ApprovalOptionKind = "reject_always"
)

type PermissionOption struct {
	OptionID string             `json:"optionId"`
	Name     string             `json:"name"`
	Kind     ApprovalOptionKind `json:"kind"`
}

// HitlKind discriminates a HITL request: a command/tool approval or a
// structured question (form).
type HitlKind string

const (
	HitlApproval HitlKind = "approval"
	HitlQuestion HitlKind = "question"
)

// QuestionOptionKind classifies what selecting a HITL question option does.
type QuestionOptionKind string

const (
	QuestionOptionDecision QuestionOptionKind = "decision"
	QuestionOptionReply    QuestionOptionKind = "reply"
	QuestionOptionCustom   QuestionOptionKind = "custom"
)

// HitlReplyTarget carries PR reply metadata attached to a reply-kind option.
type HitlReplyTarget struct {
	PrNumber       *int64 `json:"prNumber,omitempty"`
	ThreadID       string `json:"threadId,omitempty"`
	CommentID      string `json:"commentId,omitempty"`
	GeneralComment bool   `json:"generalComment,omitempty"`
	Body           string `json:"body,omitempty"`
}

// QuestionOption is one selectable choice in a structured HITL question.
type QuestionOption struct {
	ID          string             `json:"id"`
	Label       string             `json:"label"`
	Description string             `json:"description,omitempty"`
	Kind        QuestionOptionKind `json:"kind"`
	Reply       *HitlReplyTarget   `json:"reply,omitempty"`
}

// Question is one structured prompt in a HITL question request.
type Question struct {
	ID          string           `json:"id"`
	Title       string           `json:"title"`
	Description string           `json:"description,omitempty"`
	Required    *bool            `json:"required,omitempty"`
	Options     []QuestionOption `json:"options"`
}

// HitlActivityParams is the unified human-in-the-loop request from the sidecar
// (was env.request_permission and env.create_elicitation). kind=approval asks
// the user to authorize a command; kind=question asks a structured question
// with a form schema or a list of structured questions.
type HitlActivityParams struct {
	ActionID    string   `json:"actionId"`
	Message     string   `json:"message"`
	Kind        HitlKind `json:"kind"`
	ExecutionID string   `json:"executionId"`

	// kind=approval
	Command    string                 `json:"command,omitempty"`
	Title      string                 `json:"title,omitempty"`
	ToolKind   string                 `json:"toolKind,omitempty"`
	Options    []PermissionOption     `json:"options,omitempty"`
	Diff       *acp.ActivityDiff      `json:"diff,omitempty"`
	Locations  []acp.ActivityLocation `json:"locations,omitempty"`
	SkillWrite *SkillWriteStaged      `json:"skillWrite,omitempty"`

	// kind=question
	Form      map[string]any `json:"form,omitempty"`
	Questions []Question     `json:"questions,omitempty"`
}

// SkillWriteStaged is present on an approval HITL request that gates a team-skill
// write the connector already staged in its state root. The control plane reads the
// staged archive back only after the approval, verifies SHA-256 and size against this
// snapshot, and persists it. The sidecar never receives the approval decision.
type SkillWriteStaged struct {
	Path        string `json:"path"`
	Sha256      string `json:"sha256"`
	SizeBytes   int    `json:"sizeBytes"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

// HitlResponse is the user's answer to a HITL request.
type HitlResponse string

const (
	HitlApproved  HitlResponse = "approved"
	HitlAnswered  HitlResponse = "answered"
	HitlDeclined  HitlResponse = "declined"
	HitlCancelled HitlResponse = "cancelled"
)

// HitlActivityResult is the user's response to a HITL request: response=approved
// carries the selected optionId; response=answered carries the submitted form
// content.
type HitlActivityResult struct {
	Response HitlResponse   `json:"response"`
	OptionID string         `json:"optionId,omitempty"`
	Content  map[string]any `json:"content,omitempty"`
}

// HitlResolvedParams is the control plane's asynchronous answer to a HITL
// request. The sidecar matches it to the waiting request by actionId.
type HitlResolvedParams struct {
	ActionID string         `json:"actionId"`
	Response HitlResponse   `json:"response"`
	OptionID string         `json:"optionId,omitempty"`
	Content  map[string]any `json:"content,omitempty"`
}

// OutputParams is sent by the sidecar to stream stdout/stderr lines in real-time.
type OutputParams struct {
	Line        string       `json:"line"`
	Stream      OutputStream `json:"stream"`
	ExecutionID string       `json:"executionId"`
}

// SidecarErrorKind is the closed set of connector-reported error kinds.
type SidecarErrorKind string

const (
	// SidecarErrorConnectionClosed reports an unexpected control-plane close
	// (message carries the close code/reason).
	SidecarErrorConnectionClosed SidecarErrorKind = "connection_closed"
	// SidecarErrorFrameDropped reports an outbound frame dropped by the
	// transport size guard (message carries method and byte size).
	SidecarErrorFrameDropped SidecarErrorKind = "frame_dropped"
)

// SidecarErrorParams reports a connector-side failure to the control plane.
type SidecarErrorParams struct {
	Kind        SidecarErrorKind `json:"kind"`
	Message     string           `json:"message"`
	ExecutionID string           `json:"executionId,omitempty"`
	CloseCode   *int             `json:"closeCode,omitempty"`
	CloseReason string           `json:"closeReason,omitempty"`
}

// CompleteParams is sent by the sidecar upon execution completion.
type CompleteParams struct {
	ExitCode    int    `json:"exitCode"`
	ExecutionID string `json:"executionId"`
	Reason      string `json:"reason,omitempty"`
	Terminated  bool   `json:"terminated,omitempty"`
}

// RegisterGitAuthParams is the parameters payload for the env.registerGitAuth method.
type RegisterGitAuthParams struct {
	CredentialType CredentialType `json:"credentialType"`
	PrivateKey     string         `json:"privateKey,omitempty"`
}

type RegisterGitAuthResult struct {
	Status GitAuthStatus `json:"status"`
}

// RegisterGitIdentityParams is the parameters payload for the env.registerGitIdentity method.
type RegisterGitIdentityParams struct {
	UserName  string `json:"userName"`
	UserEmail string `json:"userEmail"`
}

type RegisterGitIdentityResult struct {
	Status GitAuthStatus `json:"status"`
}

// CheckoutParams is the parameters payload for the env.checkout method.
type CheckoutParams struct {
	URL         string            `json:"url"`
	Branch      string            `json:"branch,omitempty"`
	Env         map[string]string `json:"env,omitempty"`
	ExecutionID string            `json:"executionId"`
}

// CheckoutCompleteParams is sent by the sidecar upon checkout completion.
type CheckoutCompleteParams struct {
	Status      CheckoutStatus `json:"status"`
	Error       string         `json:"error,omitempty"`
	CommitHash  string         `json:"commitHash,omitempty"`
	ExecutionID string         `json:"executionId"`
}

// LaunchAcpAgentParams is the parameters payload for the env.launch_acp_agent method.
type LaunchAcpAgentParams struct {
	AgentCommand  string   `json:"agentCommand"`
	ModelName     string   `json:"modelName,omitempty"`
	AgentLogFiles []string `json:"agentLogFiles,omitempty"`
	ExecutionID   string   `json:"executionId"`
}

// LaunchAcpAgentResult is the success response payload for env.launch_acp_agent.
type LaunchAcpAgentResult struct {
	Status       LaunchStatus `json:"status"`
	SessionID    string       `json:"sessionId,omitempty"`
	AgentName    string       `json:"agentName,omitempty"`
	AgentVersion string       `json:"agentVersion,omitempty"`
	Error        string       `json:"error,omitempty"`
}

// AcpPromptParams is the parameters payload for the env.acp_prompt method.
type AcpPromptParams struct {
	TaskPrompt  string `json:"taskPrompt"`
	ExecutionID string `json:"executionId"`
}

// AcpPromptResult is the success response payload for env.acp_prompt.
type AcpPromptResult struct {
	Status     PromptStatus `json:"status"`
	StopReason StopReason   `json:"stopReason,omitempty"`
	Error      string       `json:"error,omitempty"`
}

// SteerParams is the parameters payload for the env.steer method.
type SteerParams struct {
	TaskPrompt  string `json:"taskPrompt"`
	ExecutionID string `json:"executionId"`
}

// SteerResult is the success response payload for env.steer.
type SteerResult struct {
	Status PromptStatus `json:"status"`
	Error  string       `json:"error,omitempty"`
}

// ApplySkill is one resolved skill row of the env.apply_skills catalog.
type ApplySkill struct {
	Name             string `json:"name"`
	Description      string `json:"description"`
	RelativeDocsPath string `json:"relativeDocsPath"`
}

// ApplySkillsParams is the parameters payload for the env.apply_skills method.
type ApplySkillsParams struct {
	ExecutionID string       `json:"executionId"`
	Skills      []ApplySkill `json:"skills"`
}

// ApplySkillsResult is the success response payload for env.apply_skills.
type ApplySkillsResult struct {
	Status ApplySkillsStatus `json:"status"`
	Error  string            `json:"error,omitempty"`
}

// CancelAgentParams is the parameters payload for the env.cancel_agent method.
type CancelAgentParams struct {
	// Empty - session is identified by the WebSocket connection
}

// CancelAgentResult is the success response payload for env.cancel_agent.
type CancelAgentResult struct {
	Status   CancelAgentStatus `json:"status"`
	ExitCode int               `json:"exitCode"`
	Error    string            `json:"error,omitempty"`
}

// GitDiffStatus represents file change status in diff summary.
type GitDiffStatus string

const (
	GitDiffModified GitDiffStatus = "MODIFIED"
	GitDiffAdded    GitDiffStatus = "ADDED"
	GitDiffDeleted  GitDiffStatus = "DELETED"
	GitDiffRenamed  GitDiffStatus = "RENAMED"
)

// GitDiffSummaryFile represents one changed file in a diff summary.
type GitDiffSummaryFile struct {
	Path                 string        `json:"path"`
	Status               GitDiffStatus `json:"status"`
	Additions            int           `json:"additions"`
	Deletions            int           `json:"deletions"`
	IsCollapsedByDefault bool          `json:"isCollapsedByDefault"`
	IsImage              bool          `json:"isImage,omitempty"`
	MimeType             string        `json:"mimeType,omitempty"`
}

// GitDiffSummaryResult is the internal summary used to build diff manifests.
type GitDiffSummaryResult struct {
	BaseCommit     string               `json:"baseCommit"`
	HeadCommit     string               `json:"headCommit"`
	TotalAdditions int                  `json:"totalAdditions"`
	TotalDeletions int                  `json:"totalDeletions"`
	Files          []GitDiffSummaryFile `json:"files"`
}

// GitDiffManifestFile represents one file's summary and its diff section digest.
type GitDiffManifestFile struct {
	Path                 string        `json:"path"`
	Status               GitDiffStatus `json:"status"`
	Additions            int           `json:"additions"`
	Deletions            int           `json:"deletions"`
	IsCollapsedByDefault bool          `json:"isCollapsedByDefault"`
	Sha                  string        `json:"sha"`
	Size                 int           `json:"size"`
	IsImage              bool          `json:"isImage,omitempty"`
	MimeType             string        `json:"mimeType,omitempty"`
	OldImageSha          string        `json:"oldImageSha,omitempty"`
	NewImageSha          string        `json:"newImageSha,omitempty"`
}

// DiffManifestParams is the parameters payload for env.diff_manifest.
type DiffManifestParams struct {
	ExecutionID        string                `json:"executionId"`
	BaseCommit         string                `json:"baseCommit"`
	HeadCommit         string                `json:"headCommit"`
	TotalAdditions     int                   `json:"totalAdditions"`
	TotalDeletions     int                   `json:"totalDeletions"`
	ManifestDigest     string                `json:"manifestDigest"`
	HasUnpushedChanges bool                  `json:"hasUnpushedChanges"`
	Files              []GitDiffManifestFile `json:"files"`
}

type DiffManifestResultType string

const DiffManifestResultTypeEnvDiffManifest DiffManifestResultType = "env_diff_manifest"

type DiffManifestStatus string

const (
	DiffManifestStatusCommitted  DiffManifestStatus = "committed"
	DiffManifestStatusIncomplete DiffManifestStatus = "incomplete"
)

type DiffManifestResult struct {
	Type    DiffManifestResultType `json:"type"`
	Status  DiffManifestStatus     `json:"status"`
	Missing []string               `json:"missing"`
}

// DiffSectionPart represents a chunk of a single file's unified diff.
type DiffSectionPart struct {
	Sha       string `json:"sha"`
	PartIndex int    `json:"partIndex"`
	PartCount int    `json:"partCount"`
	Data      string `json:"data"`
	Encoding  string `json:"encoding,omitempty"`
}

// DiffSectionsParams is the parameters payload for env.diff_sections.
type DiffSectionsParams struct {
	ExecutionID    string            `json:"executionId"`
	ManifestDigest string            `json:"manifestDigest"`
	Parts          []DiffSectionPart `json:"parts"`
}

type DiffSectionsResultType string

const DiffSectionsResultTypeEnvDiffSections DiffSectionsResultType = "env_diff_sections"

type DiffSectionsStatus string

const DiffSectionsStatusStored DiffSectionsStatus = "stored"

type DiffSectionsResult struct {
	Type    DiffSectionsResultType `json:"type"`
	Status  DiffSectionsStatus     `json:"status"`
	Missing []string               `json:"missing"`
}

// ReadFileSliceParams is the parameters payload for env.read_file_slice.
type ReadFileSliceParams struct {
	Path        string `json:"path"`
	StartLine   int    `json:"startLine"`
	EndLine     int    `json:"endLine"`
	ExecutionID string `json:"executionId,omitempty"`
}

// ReadFileSliceResult is the success response payload for env.read_file_slice.
type ReadFileSliceResult struct {
	Path      string   `json:"path"`
	StartLine int      `json:"startLine"`
	Lines     []string `json:"lines"`
}

// ReadFileBytesParams is the parameters payload for env.read_file_bytes. The
// control plane reads raw bytes of a file staged in the connector's state root.
type ReadFileBytesParams struct {
	Path            string `json:"path"`
	MaxBytes        int    `json:"maxBytes"`
	ExecutionID     string `json:"executionId,omitempty"`
	DeleteAfterRead bool   `json:"deleteAfterRead,omitempty"`
}

// ReadFileBytesEncoding is the closed set of env.read_file_bytes result encodings.
type ReadFileBytesEncoding string

const ReadFileBytesEncodingBase64 ReadFileBytesEncoding = "base64"

// ReadFileBytesResult is the success response payload for env.read_file_bytes.
type ReadFileBytesResult struct {
	Path      string                `json:"path"`
	SizeBytes int                   `json:"sizeBytes"`
	Encoding  ReadFileBytesEncoding `json:"encoding"`
	Data      string                `json:"data"`
}

// GetLogsParams is the parameters payload for env.get_logs.
type GetLogsParams struct {
	TailLines int `json:"tailLines"`
}

// GetLogsResult is the success response payload for env.get_logs.
type GetLogsResult struct {
	Lines []string `json:"lines"`
}

// GitPushParams is the parameters payload for env.git_push.
type GitPushParams struct {
	BranchName              string `json:"branchName"`
	CreateBranch            bool   `json:"createBranch,omitempty"`
	ExpectedHeadSha         string `json:"expectedHeadSha,omitempty"`
	DefaultBranch           string `json:"defaultBranch,omitempty"`
	TargetBranch            string `json:"targetBranch,omitempty"`
	ExpectedChangeSetDigest string `json:"expectedChangeSetDigest,omitempty"`
	Squash                  bool   `json:"squash,omitempty"`
	Force                   bool   `json:"force,omitempty"`
	CommitMessage           string `json:"commitMessage,omitempty"`
	ExecutionID             string `json:"executionId,omitempty"`
}

// GitPushResult is the success response payload for env.git_push.
type GitPushResult struct {
	CommitSha            string `json:"commitSha"`
	BranchName           string `json:"branchName"`
	RemoteRef            string `json:"remoteRef,omitempty"`
	Status               string `json:"status"`
	RequestedBranch      string `json:"requestedBranch,omitempty"`
	BranchCreated        bool   `json:"branchCreated,omitempty"`
	PreviousBranchMerged bool   `json:"previousBranchMerged,omitempty"`
}

// GitObservePublishParams is the parameters payload for env.git_observe_publish.
type GitObservePublishParams struct {
	ExecutionID  string `json:"executionId,omitempty"`
	HeadBranch   string `json:"headBranch,omitempty"`
	TargetBranch string `json:"targetBranch,omitempty"`
}

// GitChangeSetFile represents a single modified/added/deleted file in a change set.
type GitChangeSetFile struct {
	Path      string        `json:"path"`
	Status    GitDiffStatus `json:"status"`
	Additions int           `json:"additions"`
	Deletions int           `json:"deletions"`
}

// GitChangeSetStats holds the overall additions, deletions, file list, and content digest.
type GitChangeSetStats struct {
	Additions int                `json:"additions"`
	Deletions int                `json:"deletions"`
	Files     []GitChangeSetFile `json:"files"`
	Digest    string             `json:"digest"`
}

// RebaseVerdict is the read-only rebase simulation result for publish.
type RebaseVerdict string

const (
	RebaseVerdictNotNeeded  RebaseVerdict = "NOT_NEEDED"
	RebaseVerdictMechanical RebaseVerdict = "MECHANICAL"
	RebaseVerdictAgent      RebaseVerdict = "AGENT"
	RebaseVerdictUnknown    RebaseVerdict = "UNKNOWN"
)

// ValidRebaseVerdicts is the set of accepted rebase verdict values.
var ValidRebaseVerdicts = map[RebaseVerdict]bool{
	RebaseVerdictNotNeeded:  true,
	RebaseVerdictMechanical: true,
	RebaseVerdictAgent:      true,
	RebaseVerdictUnknown:    true,
}

// GitObservePublishResult is the success response payload for env.git_observe_publish.
type GitObservePublishResult struct {
	DefaultBranch           string            `json:"defaultBranch"`
	DefaultSha              string            `json:"defaultSha"`
	DefaultIsAncestorOfHead bool              `json:"defaultIsAncestorOfHead"`
	IncomingCommitCount     int               `json:"incomingCommitCount"`
	CommitCount             int               `json:"commitCount"`
	HasUncommittedChanges   bool              `json:"hasUncommittedChanges"`
	HasUnpushedChanges      bool              `json:"hasUnpushedChanges"`
	ChangeSet               GitChangeSetStats `json:"changeSet"`
	RebaseVerdict           RebaseVerdict     `json:"rebaseVerdict"`
	RebaseConflictPaths     []string          `json:"rebaseConflictPaths"`
	LocalCommitCount        int               `json:"localCommitCount"`
}

// GitRebaseParams is the parameters payload for env.git_rebase.
type GitRebaseParams struct {
	ExecutionID   string `json:"executionId,omitempty"`
	DefaultBranch string `json:"defaultBranch"`
}

// GitRebaseResult is the success response payload for env.git_rebase.
type GitRebaseResult struct {
	NewBaseSha string            `json:"newBaseSha"`
	ChangeSet  GitChangeSetStats `json:"changeSet"`
}

// GitSetRemoteParams is the parameters payload for env.git_set_remote.
type GitSetRemoteParams struct {
	RemoteURL     string `json:"remoteUrl"`
	DefaultBranch string `json:"defaultBranch"`
	ExecutionID   string `json:"executionId,omitempty"`
}

// GitSetRemoteResult is the success response payload for env.git_set_remote.
type GitSetRemoteResult struct {
	Status        string `json:"status"`
	DefaultBranch string `json:"defaultBranch"`
	SeedCommit    string `json:"seedCommit,omitempty"`
}

// AcpInitializedParams is sent by the sidecar when ACP handshake completes.
// With Reconnect set it is the reconnection barrier: all state replayed after
// env.register has been delivered. Omitted on the initial launch.
type AcpInitializedParams struct {
	SessionID    string `json:"sessionId"`
	AgentName    string `json:"agentName"`
	AgentVersion string `json:"agentVersion"`
	ExecutionID  string `json:"executionId"`
	Reconnect    bool   `json:"reconnect,omitempty"`
}

// AcpPromptCompleteParams is sent by the sidecar when the prompt chain settles;
// execution-scoped, one completion per chain.
type AcpPromptCompleteParams struct {
	SessionID   string     `json:"sessionId"`
	StopReason  StopReason `json:"stopReason"`
	ExecutionID string     `json:"executionId"`
}

// ActivityParams is sent by the sidecar to stream execution activity events.
// The status drives the lifecycle transition; detail carries the structured,
// accumulated tool/message state for the expandable activity record.
type ActivityParams struct {
	ActivityType ActivityType   `json:"activityType"`
	Description  string         `json:"description"`
	ExecutionID  string         `json:"executionId"`
	ActionID     string         `json:"actionId,omitempty"`
	Status       ActivityStatus `json:"status"`
	Detail       ActivityDetail `json:"detail"`
}

// ActivityDetail is the structured detail of an activity event, aliasing acp.ActivityDetail.
type ActivityDetail = acp.ActivityDetail

// ActivityLocation aliases acp.ActivityLocation.
type ActivityLocation = acp.ActivityLocation

// ActivityDiff aliases acp.ActivityDiff.
type ActivityDiff = acp.ActivityDiff

// PlanEntry aliases acp.PlanEntry.
type PlanEntry = acp.PlanEntry

// PlanEntryPriority aliases acp.PlanEntryPriority.
type PlanEntryPriority = acp.PlanEntryPriority

// PlanEntryStatus aliases acp.PlanEntryStatus.
type PlanEntryStatus = acp.PlanEntryStatus

// PreviewParams is the parameters payload for env.preview. The sidecar reports a
// sandbox-local port serving an application; the control plane owns the
// address translation and returns a user-openable URL.
type PreviewParams struct {
	ExecutionID string `json:"executionId,omitempty"`
	Port        int    `json:"port"`
	Label       string `json:"label"`
	Path        string `json:"path,omitempty"`
	Description string `json:"description,omitempty"`
}

// PreviewResultType is the wire "type" of an env.preview result.
type PreviewResultType string

const PreviewResultTypeEnvPreview PreviewResultType = "env_preview"

// PreviewStatus is the closed set of env.preview status values.
type PreviewStatus string

const PreviewStatusPublished PreviewStatus = "published"

// PreviewResult is the success response payload for env.preview.
type PreviewResult struct {
	Type       PreviewResultType `json:"type"`
	Status     PreviewStatus     `json:"status"`
	PreviewURL string            `json:"previewUrl"`
}

// AttachmentKind is the closed set of env.attachment kind values. Only images and
// markdown are supported initially; other types may be added later.
type AttachmentKind string

const (
	AttachmentKindImage    AttachmentKind = "image"
	AttachmentKindMarkdown AttachmentKind = "markdown"
)

// AttachmentParams is the parameters payload for env.attachment. ContentBase64 is
// the base64-encoded file content. The decoded size must not exceed the control
// plane's attachment size cap (10 MB); larger files are rejected before upload.
type AttachmentParams struct {
	ExecutionID   string         `json:"executionId,omitempty"`
	AttachmentID  string         `json:"attachmentId"`
	Kind          AttachmentKind `json:"kind"`
	Title         string         `json:"title"`
	ContentType   string         `json:"contentType"`
	ContentBase64 string         `json:"contentBase64"`
	Summary       string         `json:"summary,omitempty"`
}

// AttachmentResultType is the wire "type" of an env.attachment result.
type AttachmentResultType string

const AttachmentResultTypeEnvAttachment AttachmentResultType = "env_attachment"

// AttachmentStatus is the closed set of env.attachment status values.
type AttachmentStatus string

const AttachmentStatusPublished AttachmentStatus = "published"

// AttachmentResult is the success response payload for env.attachment.
type AttachmentResult struct {
	Type         AttachmentResultType `json:"type"`
	Status       AttachmentStatus     `json:"status"`
	AttachmentID string               `json:"attachmentId,omitempty"`
	ViewURL      string               `json:"viewUrl,omitempty"`
}

// TeamSkillListParams is the parameters payload for env.team_skill_list.
type TeamSkillListParams struct {
	ExecutionID string `json:"executionId,omitempty"`
}

// TeamSkillListResultType is the wire "type" of an env.team_skill_list result.
type TeamSkillListResultType string

const TeamSkillListResultTypeEnvTeamSkillList TeamSkillListResultType = "env_team_skill_list"

// TeamSkillSummary is one enabled team skill as reported by env.team_skill_list.
type TeamSkillSummary struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Enabled     bool   `json:"enabled"`
	UpdatedAt   string `json:"updatedAt,omitempty"`
}

// TeamSkillListResult is the success response payload for env.team_skill_list.
type TeamSkillListResult struct {
	Type   TeamSkillListResultType `json:"type"`
	Skills []TeamSkillSummary      `json:"skills"`
}

// TeamSkillShowParams is the parameters payload for env.team_skill_show.
type TeamSkillShowParams struct {
	ExecutionID string `json:"executionId,omitempty"`
	Name        string `json:"name"`
}

// TeamSkillShowResultType is the wire "type" of an env.team_skill_show result.
type TeamSkillShowResultType string

const TeamSkillShowResultTypeEnvTeamSkillShow TeamSkillShowResultType = "env_team_skill_show"

// TeamSkillShowResult is the success response payload for env.team_skill_show.
type TeamSkillShowResult struct {
	Type           TeamSkillShowResultType `json:"type"`
	Name           string                  `json:"name"`
	Description    string                  `json:"description"`
	Enabled        bool                    `json:"enabled"`
	ChecksumSha256 string                  `json:"checksumSha256"`
	CreatedAt      string                  `json:"createdAt,omitempty"`
	UpdatedAt      string                  `json:"updatedAt,omitempty"`
}

// PrActivityParams is the parameters payload for env.pr_activity. The sidecar
// asks the control plane to list the open pull request's activity feed, most
// recent first, paginated.
type PrActivityParams struct {
	ExecutionID     string  `json:"executionId"`
	PrNumber        *int    `json:"prNumber,omitempty"`
	Cursor          *string `json:"cursor,omitempty"`
	Limit           *int    `json:"limit,omitempty"`
	UnresolvedOnly  *bool   `json:"unresolvedOnly,omitempty"`
	IncludeOutdated *bool   `json:"includeOutdated,omitempty"`
	FailedOnly      *bool   `json:"failedOnly,omitempty"`
}

// PrActivityResultType is the wire "type" of an env.pr_activity result.
type PrActivityResultType string

const PrActivityResultTypeEnvPrActivity PrActivityResultType = "env_pr_activity"

// ChecksOverallState is the closed set of overall CI check states.
type ChecksOverallState string

const (
	ChecksOverallStateNone    ChecksOverallState = "NONE"
	ChecksOverallStatePending ChecksOverallState = "PENDING"
	ChecksOverallStatePassed  ChecksOverallState = "PASSED"
	ChecksOverallStateFailed  ChecksOverallState = "FAILED"
)

// PrActivityItemState is the closed set of per-item states on the activity feed.
type PrActivityItemState string

const (
	PrActivityItemStateSuccess  PrActivityItemState = "SUCCESS"
	PrActivityItemStateFailure  PrActivityItemState = "FAILURE"
	PrActivityItemStatePending  PrActivityItemState = "PENDING"
	PrActivityItemStateSkipped  PrActivityItemState = "SKIPPED"
	PrActivityItemStateResolved PrActivityItemState = "RESOLVED"
)

// PrActivityAnnotation is one finding attached to a CI check.
type PrActivityAnnotation struct {
	Level   string `json:"level,omitempty"`
	Path    string `json:"path,omitempty"`
	Line    *int   `json:"line,omitempty"`
	Title   string `json:"title,omitempty"`
	Message string `json:"message,omitempty"`
}

// PrActivityReply is one reply within a discussion thread.
type PrActivityReply struct {
	Author    string `json:"author,omitempty"`
	CreatedAt string `json:"createdAt,omitempty"`
	Body      string `json:"body,omitempty"`
}

// PrActivityItem is one normalized entry in the pull request activity feed.
// Body is populated only on the env.pr_activity_item detail call.
type PrActivityItem struct {
	ID             string                 `json:"id"`
	Author         string                 `json:"author,omitempty"`
	UpdatedAt      string                 `json:"updatedAt,omitempty"`
	CreatedAt      string                 `json:"createdAt,omitempty"`
	State          *PrActivityItemState   `json:"state,omitempty"`
	Title          string                 `json:"title,omitempty"`
	URL            string                 `json:"url,omitempty"`
	Path           string                 `json:"path,omitempty"`
	Line           *int                   `json:"line,omitempty"`
	Outdated       bool                   `json:"outdated"`
	ReplyThreadID  string                 `json:"replyThreadId,omitempty"`
	ReplyCommentID string                 `json:"replyCommentId,omitempty"`
	ReplyGeneral   bool                   `json:"replyGeneral"`
	ReplyCount     int                    `json:"replyCount"`
	BodyLength     int                    `json:"bodyLength"`
	Preview        string                 `json:"preview,omitempty"`
	Body           string                 `json:"body,omitempty"`
	Replies        []PrActivityReply      `json:"replies,omitempty"`
	Annotations    []PrActivityAnnotation `json:"annotations,omitempty"`
}

// PrLogDownload is a short-lived grant: GET the control-plane path with the bearer token to
// stream the failed check's log; the token is a single-purpose JWT valid for about a minute.
type PrLogDownload struct {
	Path  string `json:"path"`
	Token string `json:"token"`
}

// PrActivityResult is the success response payload for env.pr_activity.
type PrActivityResult struct {
	Type         PrActivityResultType `json:"type"`
	PrNumber     int                  `json:"prNumber,omitempty"`
	State        string               `json:"state,omitempty"`
	URL          string               `json:"url,omitempty"`
	HeadBranch   string               `json:"headBranch,omitempty"`
	BaseBranch   string               `json:"baseBranch,omitempty"`
	HeadSHA      string               `json:"headSha,omitempty"`
	OverallState ChecksOverallState   `json:"checksState"`
	TotalItems   int                  `json:"totalItems,omitempty"`
	NextCursor   string               `json:"nextCursor,omitempty"`
	Items        []PrActivityItem     `json:"items"`
}

// PrActivityItemParams is the parameters payload for env.pr_activity_item.
type PrActivityItemParams struct {
	ExecutionID string `json:"executionId"`
	PrNumber    *int   `json:"prNumber,omitempty"`
	ItemID      string `json:"itemId"`
	IncludeLogs *bool  `json:"includeLogs,omitempty"`
}

// PrActivityItemResultType is the wire "type" of an env.pr_activity_item result.
type PrActivityItemResultType string

const PrActivityItemResultTypeEnvPrActivityItem PrActivityItemResultType = "env_pr_activity_item"

// PrActivityItemResult is the success response payload for env.pr_activity_item.
type PrActivityItemResult struct {
	Type        PrActivityItemResultType `json:"type"`
	PrNumber    int                      `json:"prNumber,omitempty"`
	Item        PrActivityItem           `json:"item"`
	LogDownload *PrLogDownload           `json:"logDownload,omitempty"`
}
