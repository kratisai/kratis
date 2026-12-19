package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Control-plane → connector result payloads. Connector → control-plane results live in
 * {@link EnvironmentConnectorResult}.
 */
public sealed interface EnvironmentResponsePayload
        permits EnvironmentResponsePayload.EnvironmentRegisterResult,
                EnvironmentResponsePayload.EnvironmentHeartbeatResult,
                EnvironmentResponsePayload.DiffManifestResult,
                EnvironmentResponsePayload.DiffSectionsResult,
                EnvironmentResponsePayload.HitlActivityResult,
                EnvironmentResponsePayload.GitTokenResult,
                EnvironmentResponsePayload.PreviewResult,
                EnvironmentResponsePayload.AttachmentResult,
                EnvironmentResponsePayload.TeamSkillListResult,
                EnvironmentResponsePayload.TeamSkillShowResult,
                EnvironmentResponsePayload.PrActivityResult,
                EnvironmentResponsePayload.PrActivityItemResult {

    record EnvironmentRegisterResult(EnvironmentResultType type, EnvironmentRegisterStatus status, String environmentId)
            implements EnvironmentResponsePayload {
        public EnvironmentRegisterResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(environmentId, "environmentId is required");
        }

        public EnvironmentRegisterResult(String environmentId) {
            this(EnvironmentResultType.ENV_REGISTER, EnvironmentRegisterStatus.REGISTERED, environmentId);
        }

        public static EnvironmentRegisterResult reconnected(String environmentId) {
            return new EnvironmentRegisterResult(
                    EnvironmentResultType.ENV_REGISTER, EnvironmentRegisterStatus.RECONNECTED, environmentId);
        }
    }

    record EnvironmentHeartbeatResult(EnvironmentResultType type, EnvironmentHeartbeatStatus status)
            implements EnvironmentResponsePayload {
        public EnvironmentHeartbeatResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
        }

        public EnvironmentHeartbeatResult() {
            this(EnvironmentResultType.ENV_HEARTBEAT, EnvironmentHeartbeatStatus.OK);
        }
    }

    record HitlActivityResult(
            @JsonProperty("response") HitlResponse response,
            @JsonProperty("optionId") String optionId,
            @JsonProperty("content") Map<String, Object> content)
            implements EnvironmentResponsePayload {
        public HitlActivityResult {
            Objects.requireNonNull(response, "response is required");
        }

        public static HitlActivityResult approved(String optionId) {
            return new HitlActivityResult(HitlResponse.APPROVED, optionId, null);
        }

        public static HitlActivityResult answered(Map<String, Object> content) {
            return new HitlActivityResult(HitlResponse.ANSWERED, null, content);
        }

        public static HitlActivityResult declined() {
            return new HitlActivityResult(HitlResponse.DECLINED, null, null);
        }

        public static HitlActivityResult cancelled() {
            return new HitlActivityResult(HitlResponse.CANCELLED, null, null);
        }
    }

    record GitTokenResult(@JsonProperty("token") String token) implements EnvironmentResponsePayload {
        public GitTokenResult {
            Objects.requireNonNull(token, "token is required");
        }
    }

    enum DiffManifestStatus {
        @JsonProperty("committed")
        COMMITTED,
        @JsonProperty("incomplete")
        INCOMPLETE
    }

    enum DiffSectionsStatus {
        @JsonProperty("stored")
        STORED
    }

    record DiffManifestResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("status") DiffManifestStatus status,
            @JsonProperty("missing") List<String> missing)
            implements EnvironmentResponsePayload {
        public DiffManifestResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(missing, "missing is required");
            missing = List.copyOf(missing);
        }

        public DiffManifestResult(DiffManifestStatus status, List<String> missing) {
            this(EnvironmentResultType.ENV_DIFF_MANIFEST, status, missing);
        }
    }

    record DiffSectionsResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("status") DiffSectionsStatus status,
            @JsonProperty("missing") List<String> missing)
            implements EnvironmentResponsePayload {
        public DiffSectionsResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(missing, "missing is required");
            missing = List.copyOf(missing);
        }

        public DiffSectionsResult(DiffSectionsStatus status, List<String> missing) {
            this(EnvironmentResultType.ENV_DIFF_SECTIONS, status, missing);
        }
    }

    enum PreviewStatus {
        @JsonProperty("published")
        PUBLISHED
    }

    enum AttachmentStatus {
        @JsonProperty("published")
        PUBLISHED
    }

    record PreviewResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("status") PreviewStatus status,
            @JsonProperty("previewUrl") String previewUrl)
            implements EnvironmentResponsePayload {
        public PreviewResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(previewUrl, "previewUrl is required");
        }

        public PreviewResult(String previewUrl) {
            this(EnvironmentResultType.ENV_PREVIEW, PreviewStatus.PUBLISHED, previewUrl);
        }
    }

    record AttachmentResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("status") AttachmentStatus status,
            @JsonProperty("attachmentId") String attachmentId,
            @JsonProperty("viewUrl") String viewUrl)
            implements EnvironmentResponsePayload {
        public AttachmentResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
        }

        public AttachmentResult(String attachmentId, String viewUrl) {
            this(EnvironmentResultType.ENV_ATTACHMENT, AttachmentStatus.PUBLISHED, attachmentId, viewUrl);
        }
    }

    /** One enabled team skill as listed for the session team. */
    record TeamSkillSummary(
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("updatedAt") String updatedAt) {
        public TeamSkillSummary {
            Objects.requireNonNull(name, "name is required");
            Objects.requireNonNull(description, "description is required");
        }
    }

    record TeamSkillListResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("skills") List<TeamSkillSummary> skills) implements EnvironmentResponsePayload {
        public TeamSkillListResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(skills, "skills is required");
            skills = List.copyOf(skills);
        }

        public TeamSkillListResult(List<TeamSkillSummary> skills) {
            this(EnvironmentResultType.ENV_TEAM_SKILL_LIST, skills);
        }
    }

    record TeamSkillShowResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("checksumSha256") String checksumSha256,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("updatedAt") String updatedAt)
            implements EnvironmentResponsePayload {
        public TeamSkillShowResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(name, "name is required");
            Objects.requireNonNull(description, "description is required");
            Objects.requireNonNull(checksumSha256, "checksumSha256 is required");
        }
    }

    record PrActivityItem(
            @JsonProperty("id") String id,
            @JsonProperty("author") String author,
            @JsonProperty("updatedAt") String updatedAt,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("state") ActivityItemState state,
            @JsonProperty("title") String title,
            @JsonProperty("url") String url,
            @JsonProperty("path") String path,
            @JsonProperty("line") Integer line,
            @JsonProperty("outdated") boolean outdated,
            @JsonProperty("replyThreadId") String replyThreadId,
            @JsonProperty("replyCommentId") String replyCommentId,
            @JsonProperty("replyGeneral") boolean replyGeneral,
            @JsonProperty("replyCount") int replyCount,
            @JsonProperty("bodyLength") int bodyLength,
            @JsonProperty("preview") String preview,
            @JsonProperty("body") String body,
            @JsonProperty("replies") List<PrActivityReply> replies,
            @JsonProperty("annotations") List<PrActivityAnnotation> annotations) {
        public PrActivityItem {
            Objects.requireNonNull(id, "id is required");
            replies = replies == null ? List.of() : List.copyOf(replies);
            annotations = annotations == null ? List.of() : List.copyOf(annotations);
        }
    }

    record LogDownload(
            @JsonProperty("path") String path,
            @JsonProperty("token") String token) {}

    record PrActivityReply(
            @JsonProperty("author") String author,
            @JsonProperty("createdAt") String createdAt,
            @JsonProperty("body") String body) {}

    record PrActivityAnnotation(
            @JsonProperty("level") String level,
            @JsonProperty("path") String path,
            @JsonProperty("line") Integer line,
            @JsonProperty("title") String title,
            @JsonProperty("message") String message) {}

    /** Execution outcome of a check/status (SUCCESS/FAILURE/...) or RESOLVED for a thread. */
    enum ActivityItemState {
        SUCCESS,
        FAILURE,
        PENDING,
        SKIPPED,
        RESOLVED
    }

    record PrActivityResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("prNumber") long prNumber,
            @JsonProperty("state") String state,
            @JsonProperty("url") String url,
            @JsonProperty("headBranch") String headBranch,
            @JsonProperty("baseBranch") String baseBranch,
            @JsonProperty("headSha") String headSha,
            @JsonProperty("checksState") ChecksOverallState checksState,
            @JsonProperty("totalItems") int totalItems,
            @JsonProperty("nextCursor") String nextCursor,
            @JsonProperty("items") List<PrActivityItem> items)
            implements EnvironmentResponsePayload {
        public PrActivityResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(checksState, "checksState is required");
            Objects.requireNonNull(items, "items is required");
            items = List.copyOf(items);
        }
    }

    record PrActivityItemResult(
            @JsonProperty("type") EnvironmentResultType type,
            @JsonProperty("prNumber") long prNumber,
            @JsonProperty("item") PrActivityItem item,
            @JsonProperty("logDownload") LogDownload logDownload)
            implements EnvironmentResponsePayload {
        public PrActivityItemResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(item, "item is required");
        }
    }

    enum ChecksOverallState {
        NONE,
        PENDING,
        PASSED,
        FAILED
    }
}
