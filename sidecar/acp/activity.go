package acp

// ActivityType is the closed set of env.activity activityType values.
type ActivityType string

const (
	ActivityTypeThinking    ActivityType = "THINKING"
	ActivityTypeResearch    ActivityType = "RESEARCH"
	ActivityTypeEdited      ActivityType = "EDITED"
	ActivityTypeCommand     ActivityType = "COMMAND"
	ActivityTypeMessage     ActivityType = "MESSAGE"
	ActivityTypeElicitation ActivityType = "ELICITATION"
	ActivityTypePlan        ActivityType = "PLAN"
	ActivityTypeWarning     ActivityType = "WARNING"
)

// ActivityTypes must equal the activityType enum in
// protocol/environment/schemas/requests/activity.schema.yaml; the protocol
// conformance test fails otherwise. CP-originated types (SLEEP, RESUME, END_TURN, PUBLISH,
// ATTACHMENT, PREVIEW) are intentionally absent: the control plane records them itself.
var ActivityTypes = []ActivityType{
	ActivityTypeThinking,
	ActivityTypeResearch,
	ActivityTypeEdited,
	ActivityTypeCommand,
	ActivityTypeMessage,
	ActivityTypeElicitation,
	ActivityTypePlan,
	ActivityTypeWarning,
}

// ActivityStatus is the closed set of env.activity status values, mirroring the
// ACP ToolCallStatus lifecycle (pending → in_progress → completed | failed).
type ActivityStatus string

const (
	ActivityPending    ActivityStatus = "pending"
	ActivityInProgress ActivityStatus = "in_progress"
	ActivityCompleted  ActivityStatus = "completed"
	ActivityFailed     ActivityStatus = "failed"
)

// ActivityStatuses must equal the status enum in
// protocol/environment/schemas/requests/activity.schema.yaml.
var ActivityStatuses = []ActivityStatus{
	ActivityPending,
	ActivityInProgress,
	ActivityCompleted,
	ActivityFailed,
}

// ActivityKind is the closed set of ACP ToolKind values.
type ActivityKind string

const (
	KindRead       ActivityKind = "read"
	KindEdit       ActivityKind = "edit"
	KindWrite      ActivityKind = "write"
	KindDelete     ActivityKind = "delete"
	KindMove       ActivityKind = "move"
	KindSearch     ActivityKind = "search"
	KindExecute    ActivityKind = "execute"
	KindThink      ActivityKind = "think"
	KindFetch      ActivityKind = "fetch"
	KindSwitchMode ActivityKind = "switch_mode"
	KindOther      ActivityKind = "other"
)

// ActivityKinds must equal the detail.kind enum in
// protocol/environment/schemas/requests/activity.schema.yaml.
var ActivityKinds = []ActivityKind{
	KindRead,
	KindEdit,
	KindWrite,
	KindDelete,
	KindMove,
	KindSearch,
	KindExecute,
	KindThink,
	KindFetch,
	KindSwitchMode,
	KindOther,
}

// ApprovalOptionKind is the closed set of ACP PermissionOptionKind values.
type ApprovalOptionKind string

const (
	ApprovalAllowOnce    ApprovalOptionKind = "allow_once"
	ApprovalAllowAlways  ApprovalOptionKind = "allow_always"
	ApprovalRejectOnce   ApprovalOptionKind = "reject_once"
	ApprovalRejectAlways ApprovalOptionKind = "reject_always"
)

// PlanEntryPriority is the closed set of ACP PlanEntryPriority values.
type PlanEntryPriority string

const (
	PlanPriorityHigh   PlanEntryPriority = "high"
	PlanPriorityMedium PlanEntryPriority = "medium"
	PlanPriorityLow    PlanEntryPriority = "low"
)

// PlanEntryStatus is the closed set of ACP PlanEntryStatus values.
type PlanEntryStatus string

const (
	PlanStatusPending    PlanEntryStatus = "pending"
	PlanStatusInProgress PlanEntryStatus = "in_progress"
	PlanStatusCompleted  PlanEntryStatus = "completed"
)

// PlanEntry is one task in the ACP execution plan. The plan is replace-all per
// update: every session/update plan carries the complete entry list.
type PlanEntry struct {
	Content  string            `json:"content"`
	Priority PlanEntryPriority `json:"priority"`
	Status   PlanEntryStatus   `json:"status"`
}

// Activity is one discrete activity-log event relayed to the control plane.
// Every event carries a status so the UI can drive lifecycle transitions; the
// detail carries the structured, accumulated tool/message state.
type Activity struct {
	ActivityType ActivityType
	Description  string
	ActionID     string
	Status       ActivityStatus
	Detail       ActivityDetail
}

// ActivityDetail is the structured detail of an activity event. Every field is
// optional and omitted when empty.
type ActivityDetail struct {
	Kind               ActivityKind        `json:"kind,omitempty"`
	Title              string              `json:"title,omitempty"`
	Locations          []ActivityLocation  `json:"locations,omitempty"`
	Output             string              `json:"output,omitempty"`
	Diff               *ActivityDiff       `json:"diff,omitempty"`
	ExitCode           *int                `json:"exitCode,omitempty"`
	Truncated          bool                `json:"truncated,omitempty"`
	MessageID          string              `json:"messageId,omitempty"`
	Role               string              `json:"role,omitempty"`
	Plan               []PlanEntry         `json:"plan,omitempty"`
	PreviewURL         string              `json:"previewUrl,omitempty"`
	PreviewLabel       string              `json:"previewLabel,omitempty"`
	PreviewActiveUntil string              `json:"previewActiveUntil,omitempty"`
	Attachment         *ActivityAttachment `json:"attachment,omitempty"`
}

// AttachmentKind is the closed set of detail.attachment.kind values.
type AttachmentKind string

const (
	AttachmentImage    AttachmentKind = "image"
	AttachmentMarkdown AttachmentKind = "markdown"
)

// AttachmentKinds must equal the detail.attachment.kind enum in
// protocol/environment/schemas/requests/activity.schema.yaml.
var AttachmentKinds = []AttachmentKind{
	AttachmentImage,
	AttachmentMarkdown,
}

// ActivityAttachment describes one uploaded artifact referenced by an activity.
type ActivityAttachment struct {
	ID          string         `json:"id"`
	Kind        AttachmentKind `json:"kind"`
	Title       string         `json:"title,omitempty"`
	ContentType string         `json:"contentType,omitempty"`
	ViewURL     string         `json:"viewUrl,omitempty"`
}

// ActivityLocation is one file location referenced by a tool call.
type ActivityLocation struct {
	Path string `json:"path,omitempty"`
	Line *int   `json:"line,omitempty"`
}

// ActivityDiff is the before/after text of an edit tool.
type ActivityDiff struct {
	OldText string `json:"oldText,omitempty"`
	NewText string `json:"newText,omitempty"`
	Path    string `json:"path,omitempty"`
}
