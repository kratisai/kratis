package com.kratisai.controlplane.service;

import com.kratisai.controlplane.config.PullRequestStatusProperties;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reacts to newly detected upstream CI failures on open pull requests. When a topic opts into
 * {@code autoSteerCiFailures}, wakes or steers the agent once per transition into FAILED;
 * otherwise records a visible warning activity.
 */
@Service
public class CiFailureSteeringService {

    private static final Logger logger = LoggerFactory.getLogger(CiFailureSteeringService.class);

    private final ChangeSetRepository changeSetRepository;
    private final SandboxExecutionService sandboxExecutionService;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final PullRequestStatusProperties pullRequestStatusProperties;
    private final TransactionTemplate readTemplate;
    private final TransactionTemplate writeTemplate;

    public CiFailureSteeringService(
            PlatformTransactionManager transactionManager,
            ChangeSetRepository changeSetRepository,
            SandboxExecutionService sandboxExecutionService,
            ExecutionActivityPersistenceService activityPersistenceService,
            PullRequestStatusProperties pullRequestStatusProperties) {
        this.changeSetRepository = Objects.requireNonNull(changeSetRepository);
        this.sandboxExecutionService = Objects.requireNonNull(sandboxExecutionService);
        this.activityPersistenceService = Objects.requireNonNull(activityPersistenceService);
        this.pullRequestStatusProperties = Objects.requireNonNull(pullRequestStatusProperties);
        this.readTemplate = new TransactionTemplate(transactionManager);
        this.readTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTemplate.setReadOnly(true);
        this.writeTemplate = new TransactionTemplate(transactionManager);
        this.writeTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void handleDetectedFailures(UUID changeSetId, List<PullRequestActivityItem> failedChecks) {
        boolean incrementedAttempt = false;
        try {
            SteeringTarget target = readTemplate.execute(status -> loadTarget(changeSetId));
            if (target == null) {
                return;
            }
            if (!target.autoSteerEnabled()) {
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(), "CI checks failed: " + summarize(failedChecks), null);
                return;
            }

            Integer incremented = writeTemplate.execute(status -> changeSetRepository.incrementCiAutoSteerCountIfBelow(
                    target.changeSetId(), pullRequestStatusProperties.getMaxAutoSteerAttempts()));
            if (incremented == null || incremented == 0) {
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(),
                        "CI checks failed again, but the automatic steering limit of "
                                + pullRequestStatusProperties.getMaxAutoSteerAttempts()
                                + " attempts was reached for this change set.",
                        null);
                return;
            }
            incrementedAttempt = true;
            String prompt = CiSteeringPrompt.build(failedChecks.stream()
                    .map(item ->
                            new CiSteeringPrompt.Failure(item.title() != null ? item.title() : item.id(), item.url()))
                    .toList());
            SandboxExecutionService.SteerOutcome outcome =
                    sandboxExecutionService.steerOrWakeExecution(target.executionId(), prompt);
            if (outcome == SandboxExecutionService.SteerOutcome.SKIPPED) {
                // Terminal target (execution or environment gone for good): steering cannot be
                // delivered, so record it and leave the FAILED latch alone instead of retrying forever.
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(),
                        "CI checks failed, but the execution is not available to steer; investigate the failure manually.",
                        null);
                return;
            }
            if (outcome != null) {
                return;
            }
        } catch (RuntimeException e) {
            logger.warn("Failed to steer CI failure handling for change set {}", changeSetId, e);
        }
        // Transient failure (e.g. database hiccup): refund any consumed attempt and re-arm the
        // FAILED latch so a later poll can retry instead of permanently losing this failure episode.
        final boolean shouldRefund = incrementedAttempt;
        writeTemplate.executeWithoutResult(status -> {
            if (shouldRefund) {
                changeSetRepository.decrementCiAutoSteerCount(changeSetId);
            }
            changeSetRepository.rearmPrChecksState(changeSetId, PrChecksState.PENDING, PrChecksState.FAILED);
        });
        logger.info("CI steering for change set {} failed; will retry on a later poll", changeSetId);
    }

    private SteeringTarget loadTarget(UUID changeSetId) {
        ChangeSet changeSet =
                changeSetRepository.findWithSteeringGraphById(changeSetId).orElse(null);
        if (changeSet == null) {
            return null;
        }
        SandboxExecution execution = changeSet.getExecution();
        if (execution.getEnvironment() == null
                || (execution.getStatus() != SandboxExecutionStatus.IDLE
                        && execution.getStatus() != SandboxExecutionStatus.RUNNING)) {
            return null;
        }
        ChatEntity chat = execution.getChat();
        return new SteeringTarget(execution.getId(), changeSet.getId(), chat.isAutoSteerCiFailures());
    }

    private static String summarize(List<PullRequestActivityItem> failures) {
        if (failures == null || failures.isEmpty()) {
            return "CI check failed";
        }
        return failures.stream()
                .map(item -> item.title() != null ? item.title() : item.id())
                .distinct()
                .collect(Collectors.joining(", "));
    }

    private record SteeringTarget(UUID executionId, UUID changeSetId, boolean autoSteerEnabled) {}
}
