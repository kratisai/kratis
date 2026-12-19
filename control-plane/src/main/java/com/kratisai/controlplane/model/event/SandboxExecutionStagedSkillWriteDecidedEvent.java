package com.kratisai.controlplane.model.event;

import java.util.UUID;

/**
 * A HITL approval that gated a staged team-skill archive has been freshly decided (user, timeout,
 * or auto-resolve). AFTER_COMMIT: the staged-write consumer reads the archive back or discards it.
 * Replays of already-resolved approvals never publish this event.
 */
public record SandboxExecutionStagedSkillWriteDecidedEvent(UUID teamId, UUID executionId, String actionId) {}
