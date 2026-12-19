package com.kratisai.controlplane.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityKind;
import com.kratisai.controlplane.api.wsdto.ActivityLocation;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.api.wsdto.StopReason;
import com.kratisai.controlplane.model.AgentHarness;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionCompleteEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlRequiredEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class ExecutionActivityPersistenceService {
    private static final Logger logger = LoggerFactory.getLogger(ExecutionActivityPersistenceService.class);

    private static final String ERROR_ACTION_ID = "execution-error";
    private static final String PURGED_ACTION_ID = "sandbox-purged";
    private static final int MAX_ERROR_DESCRIPTION = 2000;

    private final SandboxExecutionActivityRepository repository;
    private final SandboxExecutionRepository executionRepository;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    public ExecutionActivityPersistenceService(
            SandboxExecutionActivityRepository repository,
            SandboxExecutionRepository executionRepository,
            ObjectMapper objectMapper,
            ApplicationEventPublisher eventPublisher) {
        this.repository = repository;
        this.executionRepository = executionRepository;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    public SandboxExecutionActivity recordActivity(
            UUID executionId,
            ActivityType activityType,
            String description,
            String actionId,
            ActivityStatus status,
            ActivityDetail detail) {
        ActivityDetail lifecycle = detail != null ? detail.withHitl(null) : null;
        if (actionId == null || actionId.isBlank()) {
            return insert(executionId, activityType, description, null, status, lifecycle);
        }
        if (activityType == ActivityType.PUBLISH) {
            return insert(executionId, activityType, description, actionId, status, lifecycle);
        }
        return repository
                .findByExecutionIdAndActionId(executionId, actionId)
                .map(existing -> merge(existing, activityType, description, status, lifecycle))
                .orElseGet(() -> insert(executionId, activityType, description, actionId, status, lifecycle));
    }

    public List<SandboxExecutionActivity> getActivities(UUID executionId) {
        return repository.findByExecutionIdOrderBySequenceAsc(executionId);
    }

    public boolean hasApprovalRequest(UUID executionId, String actionId) {
        return repository
                .findByExecutionIdAndActionId(executionId, actionId)
                .map(this::detailOf)
                .map(detail -> detail.hitl() != null && detail.hitl().kind() == HitlKind.APPROVAL)
                .orElse(false);
    }

    public boolean hasPendingHitl(UUID executionId, String actionId) {
        return repository
                .findByExecutionIdAndActionId(executionId, actionId)
                .filter(activity -> activity.getStatus() == ActivityStatus.PENDING)
                .map(this::detailOf)
                .map(detail -> detail.hitl() != null && detail.hitl().state() == HitlState.AWAITING_HUMAN)
                .orElse(false);
    }

    public String serializeDetail(ActivityDetail detail) {
        return toJson(detail);
    }

    public ActivityDetail detailOf(SandboxExecutionActivity activity) {
        String detail = activity.getDetail();
        if (detail == null || detail.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(detail, ActivityDetail.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored activity detail is not valid JSON", e);
        }
    }

    public void settleOpenActivities(UUID executionId, int exitCode, boolean unexpectedProcessExit) {
        List<SandboxExecutionActivity> candidates = repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING));
        List<SandboxExecutionActivity> toSettle = new ArrayList<>();
        for (SandboxExecutionActivity activity : candidates) {
            ActivityDetail detail = detailOrNull(activity);
            if (activity.getStatus() == ActivityStatus.PENDING
                    && detail != null
                    && detail.hitl() != null
                    && detail.hitl().state() == HitlState.AWAITING_HUMAN) {
                continue;
            }
            if (activity.getActivityType() == ActivityType.COMMAND && unexpectedProcessExit) {
                activity.setStatus(ActivityStatus.FAILED);
                ActivityDetail updated = (detail != null ? detail.toBuilder() : ActivityDetail.builder())
                        .exitCode(exitCode)
                        .build();
                activity.setDetail(toJson(updated));
            } else {
                activity.setStatus(ActivityStatus.COMPLETED);
            }
            toSettle.add(activity);
        }
        if (toSettle.isEmpty()) {
            return;
        }
        repository.saveAll(toSettle);
        teamIdFor(executionId).ifPresent(teamId -> toSettle.forEach(activity -> publishActivity(teamId, activity)));
    }

    /**
     * Settlement must not wedge on one malformed legacy detail row: treat unparseable detail as
     * absent so the activity can still be settled.
     */
    public ActivityDetail detailOrNull(SandboxExecutionActivity activity) {
        try {
            return detailOf(activity);
        } catch (IllegalStateException e) {
            logger.warn(
                    "Ignoring malformed detail for activity {} of execution {}",
                    activity.getActionId(),
                    activity.getExecutionId(),
                    e);
            return null;
        }
    }

    @Transactional
    public void cancelPendingActivities(UUID executionId, String reason, HitlResolver resolver) {
        List<SandboxExecutionActivity> pending =
                repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING);
        if (pending.isEmpty()) {
            return;
        }
        Optional<UUID> teamId = teamIdFor(executionId);
        for (SandboxExecutionActivity activity : pending) {
            ActivityDetail detail = detailOf(activity);
            if (detail != null && detail.hitl() != null && detail.hitl().state() == HitlState.AWAITING_HUMAN) {
                cancelActivity(activity, reason, resolver, teamId.orElse(null));
            }
        }
    }

    @Transactional
    public void cancelActivity(SandboxExecutionActivity activity, String reason, HitlResolver resolver) {
        if (activity.getStatus() != ActivityStatus.PENDING) {
            return;
        }
        ActivityDetail detail = detailOf(activity);
        if (detail == null || detail.hitl() == null || detail.hitl().state() != HitlState.AWAITING_HUMAN) {
            return;
        }
        cancelActivity(
                activity, reason, resolver, teamIdFor(activity.getExecutionId()).orElse(null));
    }

    private void cancelActivity(SandboxExecutionActivity activity, String reason, HitlResolver resolver, UUID teamId) {
        ActivityDetail detail = detailOf(activity);
        ActivityHitl hitl = detail != null ? detail.hitl() : null;
        if (hitl == null || hitl.state() != HitlState.AWAITING_HUMAN) {
            return;
        }
        HitlKind kind = hitl.kind() != null ? hitl.kind() : HitlKind.APPROVAL;
        HitlResolution resolution = new HitlResolution(
                activity.getExecutionId(), activity.getActionId(), kind, HitlResponse.CANCELLED, null, null, resolver);
        activity.setStatus(ActivityStatus.FAILED);
        activity.setDetail(toJson(detail.withHitl(hitl.withResolution(resolution))));
        repository.save(activity);
        logger.info(
                "Cancelled pending HITL activity {} for execution {}: {}",
                activity.getActionId(),
                activity.getExecutionId(),
                reason);
        if (teamId != null) {
            publishActivity(teamId, activity);
            if (hitl.skillWrite() != null) {
                // A cancelled staged write never reaches its approval: tell the consumer so the
                // staged archive is drained instead of lingering in the connector state root.
                eventPublisher.publishEvent(new SandboxExecutionStagedSkillWriteDecidedEvent(
                        teamId, activity.getExecutionId(), activity.getActionId()));
            }
        }
    }

    private Optional<UUID> teamIdFor(UUID executionId) {
        return executionRepository
                .findById(executionId)
                .map(execution -> execution.getChat().getTeam().getId());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onHitlRequired(SandboxExecutionHitlRequiredEvent event) {
        if (event.result().kind() == HitlKind.APPROVAL) {
            onApprovalRequired(event);
        } else {
            onQuestionRequired(event);
        }
    }

    private void onApprovalRequired(SandboxExecutionHitlRequiredEvent event) {
        HitlRequestSnapshot request = event.result();
        applyApproval(
                event.teamId(), request, ActivityHitl.from(request, HitlState.AWAITING_HUMAN), ActivityStatus.PENDING);
    }

    @Transactional
    public void recordAutoResolved(UUID teamId, HitlRequestSnapshot request, HitlResolution resolution) {
        ActivityStatus status =
                resolution.response() == HitlResponse.APPROVED ? ActivityStatus.IN_PROGRESS : ActivityStatus.FAILED;
        applyApproval(
                teamId,
                request,
                ActivityHitl.from(request, HitlState.AWAITING_HUMAN).withResolution(resolution),
                status);
    }

    private void applyApproval(UUID teamId, HitlRequestSnapshot request, ActivityHitl hitl, ActivityStatus status) {
        SandboxExecutionActivity row = repository
                .findByExecutionIdAndActionId(request.executionId(), request.actionId())
                .map(existing -> {
                    ActivityDetail detail = detailOf(existing);
                    existing.setStatus(status);
                    if (ActivityKind.isCommandLike(request.toolKind())
                            && request.command() != null
                            && !request.command().isBlank()) {
                        existing.setDescription(request.command());
                    }
                    existing.setDetail(toJson((detail != null ? detail : emptyDetail()).withHitl(hitl)));
                    repository.save(existing);
                    return existing;
                })
                .orElseGet(() -> {
                    logger.warn(
                            "Approval {} has no activity row for execution {}; inserting placeholder",
                            request.actionId(),
                            request.executionId());
                    return insert(
                            request.executionId(),
                            placeholderType(request.toolKind()),
                            request.command() != null ? request.command() : request.message(),
                            request.actionId(),
                            status,
                            placeholderDetail(request).withHitl(hitl));
                });
        publishActivity(teamId, row);
    }

    private void onQuestionRequired(SandboxExecutionHitlRequiredEvent event) {
        HitlRequestSnapshot request = event.result();
        SandboxExecutionActivity row = insert(
                request.executionId(),
                ActivityType.ELICITATION,
                request.message(),
                request.actionId(),
                ActivityStatus.PENDING,
                emptyDetail().withHitl(ActivityHitl.from(request, HitlState.AWAITING_HUMAN)));
        publishActivity(event.teamId(), row);
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onHitlResolved(SandboxExecutionHitlResolvedEvent event) {
        if (event.result().kind() == HitlKind.APPROVAL) {
            onApprovalResolved(event);
        } else {
            onQuestionResolved(event);
        }
    }

    private void onApprovalResolved(SandboxExecutionHitlResolvedEvent event) {
        HitlResolution resolution = event.result();
        repository
                .findByExecutionIdAndActionId(resolution.executionId(), resolution.actionId())
                .ifPresent(activity -> {
                    boolean approved = resolution.response() == HitlResponse.APPROVED;
                    activity.setStatus(approved ? ActivityStatus.IN_PROGRESS : ActivityStatus.FAILED);
                    ActivityDetail detail = detailOf(activity);
                    if (detail != null && detail.hitl() != null) {
                        activity.setDetail(toJson(detail.withHitl(detail.hitl().withResolution(resolution))));
                    }
                    repository.save(activity);
                    publishActivity(event.teamId(), activity);
                });
    }

    private void onQuestionResolved(SandboxExecutionHitlResolvedEvent event) {
        HitlResolution resolution = event.result();
        repository
                .findFirstByExecutionIdAndActionIdOrderBySequenceDesc(resolution.executionId(), resolution.actionId())
                .ifPresent(activity -> {
                    ActivityDetail detail = detailOf(activity);
                    ActivityHitl answered = detail != null && detail.hitl() != null
                            ? detail.hitl().withResolution(resolution)
                            : ActivityHitl.from(resolution);
                    ActivityDetail resolved = detail != null
                            ? detail.withHitl(answered)
                            : emptyDetail().withHitl(answered);
                    activity.setDetail(toJson(resolved));
                    activity.setStatus(
                            resolution.response() == HitlResponse.ANSWERED
                                            || resolution.response() == HitlResponse.APPROVED
                                    ? ActivityStatus.COMPLETED
                                    : ActivityStatus.FAILED);
                    repository.save(activity);
                    publishActivity(event.teamId(), activity);
                });
    }

    private static ActivityDetail emptyDetail() {
        return ActivityDetail.empty();
    }

    private static ActivityDetail placeholderDetail(HitlRequestSnapshot request) {
        ActivityKind kind = ActivityKind.fromWireValue(request.toolKind()).orElse(null);
        List<ActivityLocation> locations = request.locations();
        if (locations == null && request.diff() != null && request.diff().path() != null) {
            locations = List.of(new ActivityLocation(request.diff().path(), null));
        }
        return ActivityDetail.builder()
                .kind(kind)
                .title(request.title())
                .locations(locations)
                .diff(request.diff())
                .build();
    }

    private static ActivityType placeholderType(String toolKind) {
        return ActivityKind.isCommandLike(toolKind) ? ActivityType.COMMAND : ActivityType.EDITED;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void onExecutionComplete(SandboxExecutionCompleteEvent event) {
        settleOpenActivities(event.executionId(), event.exitCode(), event.unexpectedProcessExit());
        cancelPendingActivities(event.executionId(), "Execution completed", HitlResolver.system());
    }

    @Transactional
    public void recordSteeringUserMessage(UUID executionId, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        ActivityDetail detail =
                ActivityDetail.builder().role(MessageRole.USER.getValue()).build();
        SandboxExecutionActivity row =
                recordActivity(executionId, ActivityType.MESSAGE, text, null, ActivityStatus.COMPLETED, detail);
        executionRepository
                .findById(executionId)
                .map(execution -> execution.getChat().getTeam().getId())
                .ifPresent(teamId -> publishActivity(teamId, row));
    }

    @Transactional
    public void recordTurnComplete(UUID executionId, StopReason stopReason) {
        settleOpenActivities(executionId, 0, false);
        String description = "Agent turn complete (" + (stopReason != null ? stopReason.getValue() : "unknown") + ")";
        SandboxExecutionActivity row =
                recordActivity(executionId, ActivityType.END_TURN, description, null, ActivityStatus.COMPLETED, null);
        executionRepository
                .findById(executionId)
                .map(execution -> execution.getChat().getTeam().getId())
                .ifPresent(teamId -> publishActivity(teamId, row));
    }

    @Transactional
    public void recordHarnessSleep(UUID executionId) {
        SandboxExecution execution = executionRepository.findById(executionId).orElse(null);
        if (execution == null) {
            return;
        }
        AgentHarness harness = execution.getHarness();
        String description = (harness != null ? harness.getName() : "Agent") + " has gone to sleep";
        SandboxExecutionActivity row =
                recordActivity(executionId, ActivityType.SLEEP, description, null, ActivityStatus.COMPLETED, null);
        publishActivity(execution.getChat().getTeam().getId(), row);
    }

    @Transactional
    public void recordHarnessResume(UUID executionId) {
        SandboxExecution execution = executionRepository.findById(executionId).orElse(null);
        if (execution == null) {
            return;
        }
        AgentHarness harness = execution.getHarness();
        String description = (harness != null ? harness.getName() : "Agent") + " has resumed";
        SandboxExecutionActivity row =
                recordActivity(executionId, ActivityType.RESUME, description, null, ActivityStatus.COMPLETED, null);
        publishActivity(execution.getChat().getTeam().getId(), row);
    }

    @Transactional
    public void recordSandboxPurged(UUID executionId) {
        SandboxExecution execution = executionRepository.findById(executionId).orElse(null);
        if (execution == null) {
            return;
        }
        String description = "Sandbox resources found to have been unexpectedly purged";
        SandboxExecutionActivity row = recordActivity(
                executionId, ActivityType.ERROR, description, PURGED_ACTION_ID, ActivityStatus.FAILED, null);
        publishActivity(execution.getChat().getTeam().getId(), row);
    }

    @Transactional
    public void recordExecutionError(UUID executionId, String reason, Integer exitCode) {
        String description = reason != null && !reason.isBlank()
                ? truncate(reason)
                : "Execution failed (exit code " + exitCode + ")";
        ActivityDetail detail = ActivityDetail.builder().exitCode(exitCode).build();

        SandboxExecutionActivity row = recordActivity(
                executionId, ActivityType.ERROR, description, ERROR_ACTION_ID, ActivityStatus.FAILED, detail);

        Optional<UUID> teamId = executionRepository
                .findById(executionId)
                .map(execution -> execution.getChat().getTeam().getId());
        teamId.ifPresent(uuid -> publishActivity(uuid, row));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordExecutionWarning(UUID executionId, String reason, String actionId) {
        String description = reason != null && !reason.isBlank() ? truncate(reason) : "Execution warning";
        SandboxExecutionActivity row = recordActivity(
                executionId, ActivityType.WARNING, description, actionId, ActivityStatus.COMPLETED, null);

        Optional<UUID> teamId = executionRepository
                .findById(executionId)
                .map(execution -> execution.getChat().getTeam().getId());
        teamId.ifPresent(uuid -> publishActivity(uuid, row));
    }

    private static String truncate(String value) {
        String trimmed = value.strip();
        return trimmed.length() <= MAX_ERROR_DESCRIPTION ? trimmed : trimmed.substring(0, MAX_ERROR_DESCRIPTION);
    }

    private SandboxExecutionActivity insert(
            UUID executionId,
            ActivityType activityType,
            String description,
            String actionId,
            ActivityStatus status,
            ActivityDetail detail) {
        if (activityType == ActivityType.END_TURN || activityType == ActivityType.PUBLISH) {
            executionRepository
                    .findById(executionId)
                    .orElseThrow(() -> new IllegalStateException("Execution not found: " + executionId));
        }
        SandboxExecutionActivity row = new SandboxExecutionActivity(
                executionId,
                repository.nextSequence(executionId),
                actionId,
                activityType,
                status,
                description,
                toJson(detail));
        if (activityType == ActivityType.END_TURN || activityType == ActivityType.PUBLISH) {
            Instant createdAt = Instant.now();
            row.setCreatedAt(createdAt);
            row.setUpdatedAt(createdAt);
        }
        repository.save(row);
        return row;
    }

    private void publishActivity(UUID teamId, SandboxExecutionActivity row) {
        eventPublisher.publishEvent(new SandboxExecutionActivityEvent(
                teamId,
                row.getExecutionId(),
                row.getActivityType(),
                row.getDescription(),
                row.getActionId(),
                row.getStatus(),
                detailOrNull(row),
                row.getCreatedAt()));
    }

    private SandboxExecutionActivity merge(
            SandboxExecutionActivity existing,
            ActivityType activityType,
            String description,
            ActivityStatus status,
            ActivityDetail detail) {
        existing.setActivityType(activityType);
        existing.setDescription(description);
        ActivityDetail current = detailOf(existing);
        boolean awaitingHuman =
                current != null && current.hitl() != null && current.hitl().state() == HitlState.AWAITING_HUMAN;
        // An approval awaiting the human owns the status until resolution; ACP lifecycle updates
        // must not reopen or close it, or the resolve endpoint rejects the decision.
        if (!awaitingHuman) {
            existing.setStatus(status);
        }
        if (detail != null) {
            boolean keepApproval = current != null && current.hitl() != null;
            existing.setDetail(toJson(keepApproval ? detail.withHitl(current.hitl()) : detail));
        } else if (current != null && current.hitl() != null) {
            existing.setDetail(toJson(emptyDetail().withHitl(current.hitl())));
        }
        repository.save(existing);
        return existing;
    }

    private String toJson(ActivityDetail detail) {
        if (detail == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Activity detail cannot be serialized", e);
        }
    }
}
