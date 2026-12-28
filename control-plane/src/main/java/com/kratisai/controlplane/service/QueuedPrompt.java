package com.kratisai.controlplane.service;

import java.util.Objects;
import java.util.UUID;

/** A user prompt received while a turn is active; it becomes real only when dequeued. */
public record QueuedPrompt(UUID teamId, UUID providerId, String modelName, String message) {
    public QueuedPrompt {
        Objects.requireNonNull(teamId, "teamId is required");
        Objects.requireNonNull(providerId, "providerId is required");
        Objects.requireNonNull(modelName, "modelName is required");
        Objects.requireNonNull(message, "message is required");
    }
}
