package com.kratisai.controlplane.model.event;

import java.util.UUID;

/**
 * Event published when a sidecar execution environment is ready to reconcile: either an
 * agentless registration ({@code hasActiveAgent=false}) or a sandbox whose reconnection barrier
 * just opened ({@code hasActiveAgent=true}), so stale replay frames can no longer race a
 * dispatch. {@code hasActiveAgent} drives whether executions are re-driven or left to the
 * sidecar's own chains; {@code hasWorkspaceRepo} is populated on agentless registrations from
 * {@code .git} presence on disk (false on barrier opens, where it is unused).
 */
public record EnvironmentRegisteredEvent(UUID environmentId, boolean hasActiveAgent, boolean hasWorkspaceRepo) {}
