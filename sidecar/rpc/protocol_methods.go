package rpc

// MessageKind mirrors x-kratis-message-kind in protocol/environment/openrpc.yaml.
type MessageKind string

const (
	Request      MessageKind = "request"
	Notification MessageKind = "notification"
)

// Direction mirrors x-kratis-direction in protocol/environment/openrpc.yaml.
type Direction string

const (
	ConnectorToControlPlane Direction = "connector-to-control-plane"
	ControlPlaneToConnector Direction = "control-plane-to-connector"
)

// MethodDef describes one environment JSON-RPC method. The closed set of records
// in this package is validated against protocol/environment/openrpc.yaml by
// ProtocolConformanceTest so any drift fails the build.
type MethodDef struct {
	Name string
	MessageKind
	Direction
	Params any
	Result any
}

// EnvironmentMethods is the closed collection of every env.* method.
var EnvironmentMethods = []MethodDef{
	{Name: "env.register", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &RegisterParams{}, Result: &RegisterResult{}},
	{Name: "env.heartbeat", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &HeartbeatParams{}, Result: &HeartbeatResult{}},
	{Name: "env.git_token", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &GitTokenParams{}, Result: &GitTokenResult{}},
	{Name: "env.output", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &OutputParams{}},
	{Name: "env.sidecar_error", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &SidecarErrorParams{}},
	{Name: "env.preview", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &PreviewParams{}, Result: &PreviewResult{}},
	{Name: "env.attachment", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &AttachmentParams{}, Result: &AttachmentResult{}},
	{Name: "env.team_skill_list", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &TeamSkillListParams{}, Result: &TeamSkillListResult{}},
	{Name: "env.team_skill_show", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &TeamSkillShowParams{}, Result: &TeamSkillShowResult{}},
	{Name: "env.pr_activity", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &PrActivityParams{}, Result: &PrActivityResult{}},
	{Name: "env.pr_activity_item", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &PrActivityItemParams{}, Result: &PrActivityItemResult{}},
	{Name: "env.diff_manifest", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &DiffManifestParams{}, Result: &DiffManifestResult{}},
	{Name: "env.diff_sections", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &DiffSectionsParams{}, Result: &DiffSectionsResult{}},
	{Name: "env.activity", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &ActivityParams{}},
	{Name: "env.complete", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &CompleteParams{}},
	{Name: "env.checkout_complete", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &CheckoutCompleteParams{}},
	{Name: "env.acp_initialized", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &AcpInitializedParams{}},
	{Name: "env.acp_prompt_complete", MessageKind: Notification, Direction: ConnectorToControlPlane, Params: &AcpPromptCompleteParams{}},
	{Name: "env.hitl_activity", MessageKind: Request, Direction: ConnectorToControlPlane, Params: &HitlActivityParams{}, Result: &HitlActivityResult{}},
	{Name: "env.hitl_resolved", MessageKind: Notification, Direction: ControlPlaneToConnector, Params: &HitlResolvedParams{}},
	{Name: "env.exec", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &ExecParams{}, Result: &ExecResult{}},
	{Name: "env.registerGitAuth", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &RegisterGitAuthParams{}, Result: &RegisterGitAuthResult{}},
	{Name: "env.registerGitIdentity", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &RegisterGitIdentityParams{}, Result: &RegisterGitIdentityResult{}},
	{Name: "env.checkout", MessageKind: Notification, Direction: ControlPlaneToConnector, Params: &CheckoutParams{}},
	{Name: "env.launch_acp_agent", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &LaunchAcpAgentParams{}, Result: &LaunchAcpAgentResult{}},
	{Name: "env.acp_prompt", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &AcpPromptParams{}, Result: &AcpPromptResult{}},
	{Name: "env.steer", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &SteerParams{}, Result: &SteerResult{}},
	{Name: "env.apply_skills", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &ApplySkillsParams{}, Result: &ApplySkillsResult{}},
	{Name: "env.cancel_agent", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &CancelAgentParams{}, Result: &CancelAgentResult{}},
	{Name: "env.read_file_bytes", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &ReadFileBytesParams{}, Result: &ReadFileBytesResult{}},
	{Name: "env.read_file_slice", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &ReadFileSliceParams{}, Result: &ReadFileSliceResult{}},
	{Name: "env.get_logs", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &GetLogsParams{}, Result: &GetLogsResult{}},
	{Name: "env.git_observe_publish", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &GitObservePublishParams{}, Result: &GitObservePublishResult{}},
	{Name: "env.git_rebase", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &GitRebaseParams{}, Result: &GitRebaseResult{}},
	{Name: "env.git_push", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &GitPushParams{}, Result: &GitPushResult{}},
	{Name: "env.git_set_remote", MessageKind: Request, Direction: ControlPlaneToConnector, Params: &GitSetRemoteParams{}, Result: &GitSetRemoteResult{}},
}
