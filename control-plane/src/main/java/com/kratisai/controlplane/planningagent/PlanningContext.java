package com.kratisai.controlplane.planningagent;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ToolContext;

/**
 * Per-turn planning state. The message ID identifies the assistant message that this turn streams to
 * the client. A null {@code continuationDirective} means a normal user turn; otherwise the turn
 * continues a paused run and the directive is injected into history without being persisted.
 */
public record PlanningContext(
        UUID teamId,
        UUID chatId,
        String messageId,
        @Nullable String continuationDirective,
        int maxIterations) {

    public static PlanningContext user(UUID teamId, UUID chatId, int maxIterations) {
        return new PlanningContext(teamId, chatId, UUID.randomUUID().toString(), null, maxIterations);
    }

    public static PlanningContext continuation(
            UUID teamId, UUID chatId, String continuationDirective, int maxIterations) {
        return new PlanningContext(
                teamId,
                chatId,
                UUID.randomUUID().toString(),
                Objects.requireNonNull(continuationDirective, "continuationDirective is required"),
                maxIterations);
    }

    public ToolContext toToolContext() {
        return new ToolContext(Map.of("teamId", teamId, "chatId", chatId));
    }
}
