package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.kratisai.controlplane.api.wsprotocol.Direction;
import com.kratisai.controlplane.api.wsprotocol.MessageKind;
import com.kratisai.controlplane.model.CredentialType;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Sealed set of every connector ({@code /ws/env}) request/notification payload. The sealed
 * sub-interfaces encode the protocol metadata (message kind and direction) as defaults, so each
 * record declares only its fields and wire method name.
 */
public sealed interface EnvironmentRpcPayload extends RpcPayload
        permits EnvironmentRpcPayload.InboundRequestPayload,
                EnvironmentRpcPayload.InboundNotificationPayload,
                EnvironmentRpcPayload.OutboundRequestPayload,
                EnvironmentRpcPayload.OutboundNotificationPayload {

    /** Sidecar → control-plane requests that expect a response. */
    sealed interface InboundRequestPayload extends EnvironmentRpcPayload {

        @Override
        default MessageKind messageKind() {
            return MessageKind.REQUEST;
        }

        @Override
        default Direction direction() {
            return Direction.CONNECTOR_TO_CONTROL_PLANE;
        }
    }

    /** Sidecar → control-plane notifications (no response expected). */
    sealed interface InboundNotificationPayload extends EnvironmentRpcPayload {

        @Override
        default MessageKind messageKind() {
            return MessageKind.NOTIFICATION;
        }

        @Override
        default Direction direction() {
            return Direction.CONNECTOR_TO_CONTROL_PLANE;
        }
    }

    /** Control-plane → sidecar requests that expect a response. */
    sealed interface OutboundRequestPayload<R extends EnvironmentConnectorResult> extends EnvironmentRpcPayload {

        @Override
        default MessageKind messageKind() {
            return MessageKind.REQUEST;
        }

        @Override
        default Direction direction() {
            return Direction.CONTROL_PLANE_TO_CONNECTOR;
        }

        @JsonIgnore
        @SuppressWarnings("unchecked")
        default Class<R> resultType() {
            return (Class<R>)
                    switch (this) {
                        case Exec ignored -> EnvironmentConnectorResult.Exec.class;
                        case LaunchAcpAgent ignored -> EnvironmentConnectorResult.LaunchAcpAgent.class;
                        case AcpPrompt ignored -> EnvironmentConnectorResult.AcpPrompt.class;
                        case Steer ignored -> EnvironmentConnectorResult.Steer.class;
                        case ApplySkills ignored -> EnvironmentConnectorResult.ApplySkills.class;
                        case CancelAgent ignored -> EnvironmentConnectorResult.CancelAgent.class;
                        case RegisterGitAuth ignored -> EnvironmentConnectorResult.RegisterGitAuth.class;
                        case RegisterGitIdentity ignored -> EnvironmentConnectorResult.RegisterGitIdentity.class;
                        case ReadFileSlice ignored -> EnvironmentConnectorResult.ReadFileSlice.class;
                        case ReadFileBytes ignored -> EnvironmentConnectorResult.ReadFileBytes.class;
                        case GetLogs ignored -> EnvironmentConnectorResult.GetLogs.class;
                        case GitPush ignored -> EnvironmentConnectorResult.GitPush.class;
                        case GitSetRemote ignored -> EnvironmentConnectorResult.GitSetRemote.class;
                        case GitObservePublish ignored -> EnvironmentConnectorResult.GitObservePublish.class;
                        case GitRebase ignored -> EnvironmentConnectorResult.GitRebase.class;
                    };
        }
    }

    /** Completion is asynchronous. */
    sealed interface OutboundNotificationPayload extends EnvironmentRpcPayload {

        @Override
        default MessageKind messageKind() {
            return MessageKind.NOTIFICATION;
        }

        @Override
        default Direction direction() {
            return Direction.CONTROL_PLANE_TO_CONNECTOR;
        }
    }

    /** Authenticate and connect a sidecar. */
    record Register(
            @JsonProperty("token") String token,
            @JsonProperty("isReconnect") Boolean isReconnect,
            @JsonProperty("activeAcpSessionId") String activeAcpSessionId,
            @JsonProperty("hasActiveAgent") Boolean hasActiveAgent,
            @JsonProperty("hasWorkspaceRepo") Boolean hasWorkspaceRepo,
            @JsonProperty("lastEventSequence") Long lastEventSequence,
            @JsonProperty("pendingHitlIds") List<String> pendingHitlIds,
            @JsonProperty("protocolVersion") Integer protocolVersion,
            @JsonProperty("connectorVersion") String connectorVersion)
            implements InboundRequestPayload {
        public static final String METHOD = "env.register";

        @Override
        public String method() {
            return METHOD;
        }

        public Register {
            Objects.requireNonNull(token, "token is required");
        }
    }

    /** Sidecar keepalive. */
    record Heartbeat() implements InboundRequestPayload, NoParamsPayload {
        public static final String METHOD = "env.heartbeat";

        @Override
        public String method() {
            return METHOD;
        }
    }

    /** Ask the control plane for a fresh git credential token for this environment. */
    record GitToken() implements InboundRequestPayload, NoParamsPayload {
        public static final String METHOD = "env.git_token";

        @Override
        public String method() {
            return METHOD;
        }
    }

    /** Ask the control plane for a human decision: authorize a command or answer a structured question. */
    record HitlActivity(
            @JsonProperty("actionId") String actionId,
            @JsonProperty("message") String message,
            @JsonProperty("kind") HitlKind kind,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("command") String command,
            @JsonProperty("title") String title,
            @JsonProperty("toolKind") String toolKind,
            @JsonProperty("options") List<PermissionOption> options,
            @JsonProperty("diff") ActivityDiff diff,
            @JsonProperty("locations") List<ActivityLocation> locations,
            @JsonProperty("form") Map<String, Object> form,
            @JsonProperty("questions") List<HitlQuestion> questions,
            @JsonProperty("skillWrite") SkillWriteStaged skillWrite)
            implements InboundRequestPayload {
        public static final String METHOD = "env.hitl_activity";

        @Override
        public String method() {
            return METHOD;
        }

        public HitlActivity {
            Objects.requireNonNull(actionId, "actionId is required");
            Objects.requireNonNull(message, "message is required");
            Objects.requireNonNull(kind, "kind is required");
            Objects.requireNonNull(executionId, "executionId is required");
            questions = questions != null ? List.copyOf(questions) : null;
        }
    }

    /** Deliver a resolved HITL decision to the sidecar asynchronously. */
    record HitlResolved(
            @JsonProperty("actionId") String actionId,
            @JsonProperty("response") HitlResponse response,
            @JsonProperty("optionId") String optionId,
            @JsonProperty("content") Map<String, Object> content)
            implements OutboundNotificationPayload {
        public static final String METHOD = "env.hitl_resolved";

        @Override
        public String method() {
            return METHOD;
        }

        public HitlResolved {
            Objects.requireNonNull(actionId, "actionId is required");
            Objects.requireNonNull(response, "response is required");
        }
    }

    /** Stream a sandbox output line. */
    record Output(
            @JsonProperty("line") String line,
            @JsonProperty("stream") OutputStream stream,
            @JsonProperty("executionId") String executionId)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.output";

        @Override
        public String method() {
            return METHOD;
        }

        public Output(String line, OutputStream stream, String executionId) {
            this.line = Objects.requireNonNull(line, "line is required");
            this.stream = Objects.requireNonNull(stream, "stream is required");
            this.executionId = Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Report a connector-side failure (unexpected close, dropped frame) to the control plane. */
    record SidecarError(
            @JsonProperty("kind") SidecarErrorKind kind,
            @JsonProperty("message") String message,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("closeCode") Integer closeCode,
            @JsonProperty("closeReason") String closeReason)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.sidecar_error";

        @Override
        public String method() {
            return METHOD;
        }

        public SidecarError {
            Objects.requireNonNull(kind, "kind is required");
            Objects.requireNonNull(message, "message is required");
        }
    }

    /** Submit a git diff manifest with per-file SHA hashes and check for missing sections. */
    record DiffManifest(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("baseCommit") String baseCommit,
            @JsonProperty("headCommit") String headCommit,
            @JsonProperty("totalAdditions") int totalAdditions,
            @JsonProperty("totalDeletions") int totalDeletions,
            @JsonProperty("manifestDigest") String manifestDigest,
            @JsonProperty("hasUnpushedChanges") boolean hasUnpushedChanges,
            @JsonProperty("files") List<EnvironmentConnectorResult.GitDiffManifestFile> files)
            implements InboundRequestPayload {
        public static final String METHOD = "env.diff_manifest";

        @Override
        public String method() {
            return METHOD;
        }

        public DiffManifest {
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(baseCommit, "baseCommit is required");
            Objects.requireNonNull(headCommit, "headCommit is required");
            Objects.requireNonNull(manifestDigest, "manifestDigest is required");
            Objects.requireNonNull(files, "files is required");
            files = List.copyOf(files);
        }
    }

    /** Upload missing diff file section parts. */
    record DiffSections(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("manifestDigest") String manifestDigest,
            @JsonProperty("parts") List<EnvironmentConnectorResult.DiffSectionPart> parts)
            implements InboundRequestPayload {
        public static final String METHOD = "env.diff_sections";

        @Override
        public String method() {
            return METHOD;
        }

        public DiffSections {
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(manifestDigest, "manifestDigest is required");
            Objects.requireNonNull(parts, "parts is required");
            parts = List.copyOf(parts);
        }
    }

    /** Publish a sandbox application preview URL to the user. */
    record Preview(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("port") int port,
            @JsonProperty("label") String label,
            @JsonProperty("path") String path,
            @JsonProperty("description") String description)
            implements InboundRequestPayload {
        public static final String METHOD = "env.preview";

        @Override
        public String method() {
            return METHOD;
        }

        public Preview {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("port must be between 1 and 65535");
            }
            Objects.requireNonNull(label, "label is required");
        }
    }

    /** Publish an image or markdown attachment to the user. */
    record Attachment(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("attachmentId") String attachmentId,
            @JsonProperty("kind") AttachmentKind kind,
            @JsonProperty("title") String title,
            @JsonProperty("contentType") String contentType,
            @JsonProperty("contentBase64") String contentBase64,
            @JsonProperty("summary") String summary)
            implements InboundRequestPayload {
        public static final String METHOD = "env.attachment";

        @Override
        public String method() {
            return METHOD;
        }

        public Attachment {
            Objects.requireNonNull(attachmentId, "attachmentId is required");
            Objects.requireNonNull(kind, "kind is required");
            Objects.requireNonNull(title, "title is required");
            Objects.requireNonNull(contentType, "contentType is required");
            Objects.requireNonNull(contentBase64, "contentBase64 is required");
        }
    }

    /** List the enabled team skills of the session team. */
    record TeamSkillList(@JsonProperty("executionId") String executionId) implements InboundRequestPayload {
        public static final String METHOD = "env.team_skill_list";

        @Override
        public String method() {
            return METHOD;
        }
    }

    /** Fetch one team skill's metadata by name. */
    record TeamSkillShow(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("name") String name) implements InboundRequestPayload {
        public static final String METHOD = "env.team_skill_show";

        private static final Pattern NAME_PATTERN = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");

        @Override
        public String method() {
            return METHOD;
        }

        public TeamSkillShow {
            Objects.requireNonNull(name, "name is required");
            if (name.length() > 64 || !NAME_PATTERN.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid skill name: " + name);
            }
        }
    }

    /** List the normalized pull request activity feed (threads, comments, reviews, checks), most recent first. */
    record PrActivity(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("prNumber") Long prNumber,
            @JsonProperty("cursor") String cursor,
            @JsonProperty("limit") Integer limit,
            @JsonProperty("unresolvedOnly") Boolean unresolvedOnly,
            @JsonProperty("includeOutdated") Boolean includeOutdated,
            @JsonProperty("failedOnly") Boolean failedOnly)
            implements InboundRequestPayload {
        public static final String METHOD = "env.pr_activity";

        @Override
        public String method() {
            return METHOD;
        }

        public PrActivity {
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Fetch one activity item with full body and any check detail. */
    record PrActivityItem(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("prNumber") Long prNumber,
            @JsonProperty("itemId") String itemId,
            @JsonProperty("includeLogs") Boolean includeLogs)
            implements InboundRequestPayload {
        public static final String METHOD = "env.pr_activity_item";

        @Override
        public String method() {
            return METHOD;
        }

        public PrActivityItem {
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(itemId, "itemId is required");
        }
    }

    /** Report agent activity on an execution. */
    record Activity(
            @JsonProperty("activityType") ActivityType activityType,
            @JsonProperty("description") String description,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("actionId") String actionId,
            @JsonProperty("status") ActivityStatus status,
            @JsonProperty("detail") ActivityDetail detail)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.activity";

        @Override
        public String method() {
            return METHOD;
        }

        public Activity(
                ActivityType activityType,
                String description,
                String executionId,
                String actionId,
                ActivityStatus status,
                ActivityDetail detail) {
            this.activityType = Objects.requireNonNull(activityType, "activityType is required");
            this.description = Objects.requireNonNull(description, "description is required");
            this.executionId = Objects.requireNonNull(executionId, "executionId is required");
            this.actionId = actionId;
            this.status = Objects.requireNonNull(status, "status is required");
            this.detail = detail;
        }
    }

    /** Report sandbox command completion. */
    record Complete(
            @JsonProperty("exitCode") Integer exitCode,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("reason") String reason,
            @JsonProperty("terminated") Boolean terminated)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.complete";

        @Override
        public String method() {
            return METHOD;
        }

        public Complete(Integer exitCode, String executionId) {
            this(exitCode, executionId, null, null);
        }

        public Complete(Integer exitCode, String executionId, String reason) {
            this(exitCode, executionId, reason, null);
        }

        public Complete {
            Objects.requireNonNull(exitCode, "exitCode is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Report repository checkout completion. */
    record CheckoutComplete(
            @JsonProperty("status") CheckoutStatus status,
            @JsonProperty("error") String error,
            @JsonProperty("commitHash") String commitHash,
            @JsonProperty("executionId") String executionId)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.checkout_complete";

        @Override
        public String method() {
            return METHOD;
        }

        public CheckoutComplete(CheckoutStatus status, String error, String commitHash, String executionId) {
            this.status = Objects.requireNonNull(status, "status is required");
            this.error = error;
            this.commitHash = commitHash;
            this.executionId = Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /**
     * Report that the ACP agent session was initialized. With {@code reconnect=true} this is the
     * reconnection barrier: all state stored during the disconnect has been replayed, so the
     * control plane may treat the environment as {@code CONNECTED} only from this notification on.
     */
    record AcpInitialized(
            @JsonProperty("sessionId") String sessionId,
            @JsonProperty("agentName") String agentName,
            @JsonProperty("agentVersion") String agentVersion,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("reconnect") Boolean reconnect)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.acp_initialized";

        @Override
        public String method() {
            return METHOD;
        }

        public AcpInitialized {
            Objects.requireNonNull(sessionId, "sessionId is required");
            Objects.requireNonNull(agentName, "agentName is required");
            Objects.requireNonNull(agentVersion, "agentVersion is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Report that the ACP agent finished its turn; the sidecar serializes turns and sends one completion per dispatch chain. */
    record AcpPromptComplete(
            @JsonProperty("sessionId") String sessionId,
            @JsonProperty("stopReason") StopReason stopReason,
            @JsonProperty("executionId") String executionId)
            implements InboundNotificationPayload {
        public static final String METHOD = "env.acp_prompt_complete";

        @Override
        public String method() {
            return METHOD;
        }

        public AcpPromptComplete {
            Objects.requireNonNull(sessionId, "sessionId is required");
            Objects.requireNonNull(stopReason, "stopReason is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Run a shell command in the sandbox. */
    record Exec(
            @JsonProperty("command") String command,
            @JsonProperty("persistEnv") Boolean persistEnv,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.Exec> {
        public static final String METHOD = "env.exec";

        @Override
        public String method() {
            return METHOD;
        }

        public Exec {
            Objects.requireNonNull(command, "command is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Register git credentials with the sidecar. Tokens are resolved on-demand by the control plane. */
    record RegisterGitAuth(
            @JsonProperty("credentialType") String credentialType,
            @JsonProperty("privateKey") String privateKey)
            implements OutboundRequestPayload<EnvironmentConnectorResult.RegisterGitAuth> {
        public static final String METHOD = "env.registerGitAuth";

        private static final Set<String> SUPPORTED_TYPES =
                Set.of(CredentialType.GITHUB_APP.name(), CredentialType.PAT.name(), CredentialType.SSH_KEY.name());

        @Override
        public String method() {
            return METHOD;
        }

        public RegisterGitAuth {
            Objects.requireNonNull(credentialType, "credentialType is required");
            if (!SUPPORTED_TYPES.contains(credentialType)) {
                throw new IllegalArgumentException(
                        "Unsupported credentialType: " + credentialType + ". Expected one of " + SUPPORTED_TYPES);
            }
        }
    }

    /** Persist the git author identity in the sandbox, independently of credentials. */
    record RegisterGitIdentity(
            @JsonProperty("userName") String userName,
            @JsonProperty("userEmail") String userEmail)
            implements OutboundRequestPayload<EnvironmentConnectorResult.RegisterGitIdentity> {
        public static final String METHOD = "env.registerGitIdentity";

        @Override
        public String method() {
            return METHOD;
        }

        public RegisterGitIdentity {
            Objects.requireNonNull(userName, "userName is required");
            Objects.requireNonNull(userEmail, "userEmail is required");
        }
    }

    /** Completion arrives via {@code env.checkout_complete} — never via a response envelope. */
    record Checkout(
            @JsonProperty("url") String url,
            @JsonProperty("branch") String branch,
            @JsonProperty("env") Map<String, String> env,
            @JsonProperty("executionId") String executionId)
            implements OutboundNotificationPayload {
        public static final String METHOD = "env.checkout";

        @Override
        public String method() {
            return METHOD;
        }

        public Checkout(String url, String branch, Map<String, String> env, String executionId) {
            this.url = Objects.requireNonNull(url, "url is required");
            this.branch = branch;
            this.env = env;
            this.executionId = Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Launch an ACP agent session. */
    record LaunchAcpAgent(
            @JsonProperty("agentCommand") String agentCommand,
            @JsonProperty("modelName") String modelName,
            @JsonProperty("agentLogFiles") List<String> agentLogFiles,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.LaunchAcpAgent> {
        public static final String METHOD = "env.launch_acp_agent";

        @Override
        public String method() {
            return METHOD;
        }

        public LaunchAcpAgent(String agentCommand, String modelName, List<String> agentLogFiles, String executionId) {
            this.agentCommand = Objects.requireNonNull(agentCommand, "agentCommand is required");
            this.modelName = modelName;
            this.agentLogFiles = agentLogFiles == null ? List.of() : List.copyOf(agentLogFiles);
            this.executionId = Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Send the task prompt to an ACP agent session. */
    record AcpPrompt(
            @JsonProperty("taskPrompt") String taskPrompt,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.AcpPrompt> {
        public static final String METHOD = "env.acp_prompt";

        @Override
        public String method() {
            return METHOD;
        }

        public AcpPrompt {
            Objects.requireNonNull(taskPrompt, "taskPrompt is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** Log steering guidance into the sandbox ACTIVE_TASK.md and deliver it to a running agent turn. */
    record Steer(
            @JsonProperty("taskPrompt") String taskPrompt,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.Steer> {
        public static final String METHOD = "env.steer";

        @Override
        public String method() {
            return METHOD;
        }

        public Steer {
            Objects.requireNonNull(taskPrompt, "taskPrompt is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }
    }

    /** One resolved skill in the sandbox skill catalog. */
    record ApplySkill(
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("relativeDocsPath") String relativeDocsPath) {
        public ApplySkill {
            Objects.requireNonNull(name, "name is required");
            Objects.requireNonNull(description, "description is required");
            Objects.requireNonNull(relativeDocsPath, "relativeDocsPath is required");
        }
    }

    /** Replace the skills table inside the sandbox ACTIVE_TASK.md with this catalog. */
    record ApplySkills(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("skills") List<ApplySkill> skills)
            implements OutboundRequestPayload<EnvironmentConnectorResult.ApplySkills> {
        public static final String METHOD = "env.apply_skills";

        @Override
        public String method() {
            return METHOD;
        }

        public ApplySkills {
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(skills, "skills is required");
            skills = List.copyOf(skills);
        }
    }

    /** Cancel running agent execution process. */
    record CancelAgent() implements OutboundRequestPayload<EnvironmentConnectorResult.CancelAgent>, NoParamsPayload {
        public static final String METHOD = "env.cancel_agent";

        @Override
        public String method() {
            return METHOD;
        }
    }

    /** Read raw bytes of a file staged in the connector state root. */
    record ReadFileBytes(
            @JsonProperty("path") String path,
            @JsonProperty("maxBytes") long maxBytes,
            @JsonProperty("executionId") String executionId,
            @JsonProperty("deleteAfterRead") boolean deleteAfterRead)
            implements OutboundRequestPayload<EnvironmentConnectorResult.ReadFileBytes> {
        public static final String METHOD = "env.read_file_bytes";

        @Override
        public String method() {
            return METHOD;
        }

        public ReadFileBytes {
            Objects.requireNonNull(path, "path is required");
            if (path.isBlank()) {
                throw new IllegalArgumentException("path is required");
            }
            if (maxBytes < 1) {
                throw new IllegalArgumentException("maxBytes must be at least 1");
            }
        }
    }

    /** Read slice of lines from a workspace file for hunk expansion. */
    record ReadFileSlice(
            @JsonProperty("path") String path,
            @JsonProperty("startLine") int startLine,
            @JsonProperty("endLine") int endLine,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.ReadFileSlice> {
        public static final String METHOD = "env.read_file_slice";

        @Override
        public String method() {
            return METHOD;
        }

        public ReadFileSlice {
            Objects.requireNonNull(path, "path is required");
        }
    }

    /** Read the trailing lines of the sandbox terminal log. */
    record GetLogs(@JsonProperty("tailLines") int tailLines)
            implements OutboundRequestPayload<EnvironmentConnectorResult.GetLogs> {
        public static final String METHOD = "env.get_logs";

        @Override
        public String method() {
            return METHOD;
        }

        public GetLogs {
            if (tailLines < 1) {
                throw new IllegalArgumentException("tailLines must be at least 1");
            }
        }
    }

    /** Stage, commit, rebase, and push branch to remote origin. */
    record GitPush(
            @JsonProperty("branchName") String branchName,
            @JsonProperty("createBranch") Boolean createBranch,
            @JsonProperty("expectedHeadSha") String expectedHeadSha,
            @JsonProperty("defaultBranch") String defaultBranch,
            @JsonProperty("expectedChangeSetDigest") String expectedChangeSetDigest,
            @JsonProperty("commitMessage") String commitMessage,
            @JsonProperty("force") Boolean force,
            @JsonProperty("squash") Boolean squash,
            @JsonProperty("targetBranch") String targetBranch,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.GitPush> {
        public static final String METHOD = "env.git_push";

        @Override
        public String method() {
            return METHOD;
        }

        public GitPush {
            Objects.requireNonNull(branchName, "branchName is required");
        }
    }

    /** Attach a newly created remote as origin and seed its default branch. */
    record GitSetRemote(
            @JsonProperty("remoteUrl") String remoteUrl,
            @JsonProperty("defaultBranch") String defaultBranch,
            @JsonProperty("executionId") String executionId)
            implements OutboundRequestPayload<EnvironmentConnectorResult.GitSetRemote> {
        public static final String METHOD = "env.git_set_remote";

        @Override
        public String method() {
            return METHOD;
        }

        public GitSetRemote {
            Objects.requireNonNull(remoteUrl, "remoteUrl is required");
            Objects.requireNonNull(defaultBranch, "defaultBranch is required");
        }
    }

    /** Observe origin and local git state for publish preview. */
    record GitObservePublish(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("headBranch") String headBranch,
            @JsonProperty("targetBranch") String targetBranch)
            implements OutboundRequestPayload<EnvironmentConnectorResult.GitObservePublish> {
        public static final String METHOD = "env.git_observe_publish";

        @Override
        public String method() {
            return METHOD;
        }
    }

    /** Rebase workspace history onto repository default branch. */
    record GitRebase(
            @JsonProperty("executionId") String executionId,
            @JsonProperty("defaultBranch") String defaultBranch)
            implements OutboundRequestPayload<EnvironmentConnectorResult.GitRebase> {
        public static final String METHOD = "env.git_rebase";

        @Override
        public String method() {
            return METHOD;
        }

        public GitRebase {
            Objects.requireNonNull(defaultBranch, "defaultBranch is required");
        }
    }
}
