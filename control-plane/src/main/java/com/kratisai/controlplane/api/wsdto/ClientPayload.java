package com.kratisai.controlplane.api.wsdto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.model.event.UserEntityType;
import com.kratisai.controlplane.planningagent.telemetry.TelemetryEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public sealed interface ClientPayload {

    sealed interface ChatStreamPayload extends ClientPayload {}

    sealed interface ChatHistoryPayload extends ClientPayload {}

    record AuthResult(ClientPayloadType type, AuthStatus status, String userId) implements ClientPayload {
        public AuthResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(userId, "userId is required");
        }

        public AuthResult(String userId) {
            this(ClientPayloadType.AUTH, AuthStatus.AUTHENTICATED, userId);
        }
    }

    record PingResult(ClientPayloadType type, PingStatus status) implements ClientPayload {
        public PingResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
        }

        public PingResult() {
            this(ClientPayloadType.PING, PingStatus.PONG);
        }
    }

    record MessageResult(
            ClientPayloadType type, String content, UUID chatId, String messageId, MessageRole role, String timestamp)
            implements ClientPayload, ChatStreamPayload, ChatHistoryPayload {

        public MessageResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(content, "content is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(messageId, "messageId is required");
            Objects.requireNonNull(role, "role is required");
            Objects.requireNonNull(timestamp, "timestamp is required");
        }

        public static MessageResult replay(
                UUID chatId, String messageId, MessageRole role, String content, String timestamp) {
            return new MessageResult(ClientPayloadType.MESSAGE, content, chatId, messageId, role, timestamp);
        }
    }

    record MessageChunkResult(
            ClientPayloadType type,
            String content,
            UUID chatId,
            String messageId,
            MessageRole role,
            int attempt,
            String timestamp)
            implements ClientPayload, ChatStreamPayload {

        public MessageChunkResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(content, "content is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(messageId, "messageId is required");
            Objects.requireNonNull(role, "role is required");
            if (attempt < 1) {
                throw new IllegalArgumentException("attempt must be >= 1");
            }
            Objects.requireNonNull(timestamp, "timestamp is required");
        }

        public MessageChunkResult(UUID chatId, String messageId, int attempt, String content) {
            this(
                    ClientPayloadType.MESSAGE_CHUNK,
                    content,
                    chatId,
                    messageId,
                    MessageRole.ASSISTANT,
                    attempt,
                    Instant.now().toString());
        }
    }

    record TelemetryResult(ClientPayloadType type, UUID chatId, int attempt, TelemetryEvent event)
            implements ClientPayload, ChatStreamPayload {
        public TelemetryResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(chatId, "chatId is required");
            if (attempt < 1) {
                throw new IllegalArgumentException("attempt must be >= 1");
            }
            Objects.requireNonNull(event, "event is required");
        }

        public TelemetryResult(UUID chatId, int attempt, TelemetryEvent event) {
            this(ClientPayloadType.TELEMETRY, chatId, attempt, event);
        }
    }

    record MessageRetractResult(ClientPayloadType type, UUID chatId, String messageId, int attempt)
            implements ClientPayload, ChatStreamPayload {
        public MessageRetractResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(messageId, "messageId is required");
            if (attempt < 1) {
                throw new IllegalArgumentException("attempt must be >= 1");
            }
        }

        public MessageRetractResult(UUID chatId, String messageId, int attempt) {
            this(ClientPayloadType.MESSAGE_RETRACT, chatId, messageId, attempt);
        }
    }

    record CompleteResult(ClientPayloadType type, String messageId, UUID chatId, int messageCount, Boolean turnActive)
            implements ClientPayload, ChatStreamPayload, ChatHistoryPayload {

        public CompleteResult {
            Objects.requireNonNull(type, "type is required");
        }

        public CompleteResult(UUID chatId, String messageId) {
            this(chatId, messageId, null);
        }

        public CompleteResult(UUID chatId, String messageId, Boolean turnActive) {
            this(
                    ClientPayloadType.COMPLETE,
                    Objects.requireNonNull(messageId, "messageId is required"),
                    Objects.requireNonNull(chatId, "chatId is required"),
                    0,
                    turnActive);
        }

        public CompleteResult(UUID chatId, int messageCount) {
            this(chatId, messageCount, null);
        }

        public CompleteResult(UUID chatId, int messageCount, Boolean turnActive) {
            this(ClientPayloadType.COMPLETE, null, chatId, messageCount, turnActive);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ChatErrorResult(
            ClientPayloadType type, UUID chatId, String messageId, int code, String message, Boolean turnActive)
            implements ClientPayload, ChatStreamPayload {
        public ChatErrorResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(messageId, "messageId is required");
            Objects.requireNonNull(message, "message is required");
        }

        public ChatErrorResult(UUID chatId, String messageId, int code, String message) {
            this(ClientPayloadType.CHAT_ERROR, chatId, messageId, code, message, null);
        }

        public ChatErrorResult(UUID chatId, String messageId, int code, String message, Boolean turnActive) {
            this(ClientPayloadType.CHAT_ERROR, chatId, messageId, code, message, turnActive);
        }
    }

    record CanvasResult(ClientPayloadType type, CanvasEvent event)
            implements ClientPayload, ChatStreamPayload, ChatHistoryPayload {
        public CanvasResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(event, "event is required");
        }

        public CanvasResult(CanvasEvent event) {
            this(ClientPayloadType.CANVAS, event);
        }
    }

    record IngestionResult(ClientPayloadType type, IngestionEvent event) implements ClientPayload {
        public IngestionResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(event, "event is required");
        }

        public IngestionResult(IngestionEvent event) {
            this(ClientPayloadType.INGESTION, event);
        }
    }

    record TeamEntityChangedResult(ClientPayloadType type, UUID teamId, TeamEntityType entity)
            implements ClientPayload {
        public TeamEntityChangedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(teamId, "teamId is required");
            Objects.requireNonNull(entity, "entity is required");
        }

        public TeamEntityChangedResult(UUID teamId, TeamEntityType entity) {
            this(ClientPayloadType.TEAM_ENTITY_CHANGED, teamId, entity);
        }
    }

    record UserEntityChangedResult(ClientPayloadType type, UUID userId, UserEntityType entity)
            implements ClientPayload {
        public UserEntityChangedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(userId, "userId is required");
            Objects.requireNonNull(entity, "entity is required");
        }

        public UserEntityChangedResult(UUID userId, UserEntityType entity) {
            this(ClientPayloadType.USER_ENTITY_CHANGED, userId, entity);
        }
    }

    record SubscriptionResult(ClientPayloadType type, String channel, String message) implements ClientPayload {
        public SubscriptionResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(channel, "channel is required");
            Objects.requireNonNull(message, "message is required");
        }

        public SubscriptionResult(String channel, String message) {
            this(ClientPayloadType.SUBSCRIPTION, channel, message);
        }
    }

    record ExecutionOutputResult(ClientPayloadType type, UUID executionId, String line, OutputStream stream)
            implements ClientPayload {
        public ExecutionOutputResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(line, "line is required");
            Objects.requireNonNull(stream, "stream is required");
        }

        public ExecutionOutputResult(UUID executionId, String line, OutputStream stream) {
            this(ClientPayloadType.EXECUTION_OUTPUT, executionId, line, stream);
        }
    }

    record ChatUsageChangedResult(ClientPayloadType type, UUID teamId, UUID chatId) implements ClientPayload {
        public ChatUsageChangedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(teamId, "teamId is required");
            Objects.requireNonNull(chatId, "chatId is required");
        }

        public ChatUsageChangedResult(UUID teamId, UUID chatId) {
            this(ClientPayloadType.CHAT_USAGE_CHANGED, teamId, chatId);
        }
    }

    record ExecutionStatusChangedResult(ClientPayloadType type, UUID teamId, UUID chatId, UUID executionId)
            implements ClientPayload {
        public ExecutionStatusChangedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(teamId, "teamId is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }

        public ExecutionStatusChangedResult(UUID teamId, UUID chatId, UUID executionId) {
            this(ClientPayloadType.EXECUTION_STATUS_CHANGED, teamId, chatId, executionId);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ExecutionActivityResult(
            ClientPayloadType type,
            UUID executionId,
            ActivityType activityType,
            String description,
            String actionId,
            ActivityStatus status,
            ActivityDetail detail,
            String createdAt)
            implements ClientPayload {
        public ExecutionActivityResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(activityType, "activityType is required");
            Objects.requireNonNull(description, "description is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(createdAt, "createdAt is required");
        }

        public ExecutionActivityResult(
                UUID executionId,
                ActivityType activityType,
                String description,
                String actionId,
                ActivityStatus status,
                ActivityDetail detail,
                String createdAt) {
            this(
                    ClientPayloadType.EXECUTION_ACTIVITY,
                    executionId,
                    activityType,
                    description,
                    actionId,
                    status,
                    detail,
                    createdAt);
        }
    }

    record ExecutionSubscriptionResult(ClientPayloadType type, String status, UUID executionId)
            implements ClientPayload {
        public ExecutionSubscriptionResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(executionId, "executionId is required");
        }

        public ExecutionSubscriptionResult(String status, UUID executionId) {
            this(ClientPayloadType.EXECUTION_SUBSCRIPTION, status, executionId);
        }
    }

    record ExecutionLogsResult(
            ClientPayloadType type, UUID executionId, UUID environmentId, EnvironmentStatus status, List<String> lines)
            implements ClientPayload {
        public ExecutionLogsResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(environmentId, "environmentId is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(lines, "lines is required");
            lines = List.copyOf(lines);
        }

        public ExecutionLogsResult(UUID executionId, UUID environmentId, EnvironmentStatus status, List<String> lines) {
            this(ClientPayloadType.EXECUTION_LOGS, executionId, environmentId, status, lines);
        }
    }

    record ChatSubscriptionResult(ClientPayloadType type, String status, UUID chatId) implements ClientPayload {
        public ChatSubscriptionResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(status, "status is required");
            Objects.requireNonNull(chatId, "chatId is required");
        }

        public ChatSubscriptionResult(String status, UUID chatId) {
            this(ClientPayloadType.CHAT_SUBSCRIPTION, status, chatId);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ExecutionAcpInitializedResult(
            ClientPayloadType type, UUID executionId, String sessionId, String agentName, String agentVersion)
            implements ClientPayload {
        public ExecutionAcpInitializedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(sessionId, "sessionId is required");
            Objects.requireNonNull(agentName, "agentName is required");
            Objects.requireNonNull(agentVersion, "agentVersion is required");
        }

        public ExecutionAcpInitializedResult(
                UUID executionId, String sessionId, String agentName, String agentVersion) {
            this(ClientPayloadType.EXECUTION_ACP_INITIALIZED, executionId, sessionId, agentName, agentVersion);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ExecutionDiffChangedResult(ClientPayloadType type, UUID executionId, UUID chatId, UUID teamId)
            implements ClientPayload {
        public ExecutionDiffChangedResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(executionId, "executionId is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(teamId, "teamId is required");
        }

        public ExecutionDiffChangedResult(UUID executionId, UUID chatId, UUID teamId) {
            this(ClientPayloadType.EXECUTION_DIFF_CHANGED, executionId, chatId, teamId);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PlanningStatusResult(
            ClientPayloadType type,
            UUID chatId,
            String status,
            String reason,
            Map<String, Object> metadata,
            Boolean turnActive)
            implements ClientPayload, ChatStreamPayload, ChatHistoryPayload {
        public PlanningStatusResult {
            Objects.requireNonNull(type, "type is required");
            Objects.requireNonNull(chatId, "chatId is required");
            Objects.requireNonNull(status, "status is required");
            if (metadata == null) {
                metadata = Map.of();
            }
        }

        public PlanningStatusResult(UUID chatId, String status, String reason, Map<String, Object> metadata) {
            this(
                    ClientPayloadType.PLANNING_STATUS,
                    chatId,
                    status,
                    reason,
                    metadata != null ? metadata : Map.of(),
                    null);
        }

        public PlanningStatusResult(
                UUID chatId, String status, String reason, Map<String, Object> metadata, Boolean turnActive) {
            this(
                    ClientPayloadType.PLANNING_STATUS,
                    chatId,
                    status,
                    reason,
                    metadata != null ? metadata : Map.of(),
                    turnActive);
        }
    }
}
