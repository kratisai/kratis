package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class PendingHitlTimeoutService {

    private static final Logger logger = LoggerFactory.getLogger(PendingHitlTimeoutService.class);
    public static final Duration TIMEOUT = Duration.ofMinutes(30);

    private final SandboxExecutionActivityRepository activityRepository;
    private final SandboxExecutionRepository executionRepository;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final ApplicationEventPublisher eventPublisher;
    private final SandboxExecutionService sandboxExecutionService;

    public PendingHitlTimeoutService(
            SandboxExecutionActivityRepository activityRepository,
            SandboxExecutionRepository executionRepository,
            ExecutionActivityPersistenceService activityPersistenceService,
            ApplicationEventPublisher eventPublisher,
            SandboxExecutionService sandboxExecutionService) {
        this.activityRepository = activityRepository;
        this.executionRepository = executionRepository;
        this.activityPersistenceService = activityPersistenceService;
        this.eventPublisher = eventPublisher;
        this.sandboxExecutionService = sandboxExecutionService;
    }

    @Scheduled(fixedRate = 60000)
    @Transactional
    public void cleanupExpiredHitl() {
        Instant cutoff = Instant.now().minus(TIMEOUT);
        releaseStaleResolutionClaims(cutoff);
        List<SandboxExecutionActivity> expired =
                activityRepository.findByStatusAndUpdatedAtBefore(ActivityStatus.PENDING, cutoff);

        for (SandboxExecutionActivity activity : expired) {
            ActivityDetail detail = activityPersistenceService.detailOrNull(activity);
            if (detail == null || detail.hitl() == null || detail.hitl().state() != HitlState.AWAITING_HUMAN) {
                continue;
            }

            UUID executionId = activity.getExecutionId();
            UUID teamId = executionRepository
                    .findById(executionId)
                    .map(execution -> execution.getChat().getTeam().getId())
                    .orElse(null);
            if (teamId == null) {
                logger.warn("Skipping HITL timeout for missing execution {}", executionId);
                continue;
            }

            ActivityHitl hitl = detail.hitl();
            HitlKind kind = hitl != null && hitl.kind() != null ? hitl.kind() : HitlKind.APPROVAL;
            String message = hitl != null && hitl.message() != null ? hitl.message() : activity.getDescription();

            logger.info(
                    "Timing out pending HITL request for execution {} (actionId='{}', kind={}, team={})",
                    executionId,
                    activity.getActionId(),
                    kind,
                    teamId);

            if (HitlKind.APPROVAL == kind && hitl != null && hitl.skillWrite() != null) {
                eventPublisher.publishEvent(
                        new SandboxExecutionStagedSkillWriteDecidedEvent(teamId, executionId, activity.getActionId()));
            }
            eventPublisher.publishEvent(new SandboxExecutionHitlResolvedEvent(
                    teamId,
                    new HitlResolution(
                            executionId,
                            activity.getActionId(),
                            kind,
                            HitlResponse.CANCELLED,
                            null,
                            null,
                            HitlResolver.timeout())));

            if (shouldSteerOnTimeout(detail.hitl())) {
                String prompt = timeoutPrompt(kind, message);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            sandboxExecutionService.dispatchSystemSteering(executionId, prompt);
                        } catch (Exception e) {
                            logger.warn("Failed to dispatch timeout steering for execution {}", executionId, e);
                        }
                    }
                });
            }
        }
    }

    /**
     * Releases resolution claims abandoned by a crashed or failed resolve. Only structured-question
     * activities awaiting a human are claimed this way, so an IN_PROGRESS question whose
     * {@code updated_at} is older than the timeout can safely return to PENDING for retry.
     */
    private void releaseStaleResolutionClaims(Instant cutoff) {
        for (SandboxExecutionActivity activity :
                activityRepository.findByStatusAndUpdatedAtBefore(ActivityStatus.IN_PROGRESS, cutoff)) {
            ActivityDetail detail = activityPersistenceService.detailOrNull(activity);
            if (detail == null
                    || detail.hitl() == null
                    || detail.hitl().kind() != HitlKind.QUESTION
                    || detail.hitl().state() != HitlState.AWAITING_HUMAN) {
                continue;
            }
            int released = activityRepository.releaseStaleClaim(
                    activity.getId(), ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING, Instant.now(), cutoff);
            if (released == 1) {
                logger.warn(
                        "Released stale HITL resolution claim for execution {} (actionId='{}')",
                        activity.getExecutionId(),
                        activity.getActionId());
            }
        }
    }

    private static boolean shouldSteerOnTimeout(ActivityHitl hitl) {
        if (hitl.kind() != HitlKind.QUESTION) {
            return true;
        }
        boolean isSuggestion =
                hitl.form() != null && Boolean.TRUE.equals(hitl.form().get("x-kratis-suggestion"));
        if (isSuggestion) {
            return true;
        }
        // In-band structured questions unblock synchronously via env.hitl_resolved(CANCELLED);
        // out-of-band steering would race session/cancel on the active turn.
        return hitl.questions() == null || hitl.questions().isEmpty();
    }

    static String timeoutPrompt(HitlKind kind, String message) {
        String subject = kind == HitlKind.QUESTION ? "question" : "approval";
        String quoted = message == null || message.isBlank() ? "" : " (\"" + abbreviate(message, 200) + "\")";
        return ("System notice: the %s request%s timed out because no response was received; nobody was available "
                        + "to answer, so this is not a rejection. Continue the task without performing that action, "
                        + "or choose a safe alternative if it was essential.")
                .formatted(subject, quoted);
    }

    private static String abbreviate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
