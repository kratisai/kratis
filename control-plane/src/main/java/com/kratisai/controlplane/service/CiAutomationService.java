package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.restdto.PublishCapabilitiesDto;
import com.kratisai.controlplane.api.restdto.PublishPrRequestDto;
import com.kratisai.controlplane.config.PullRequestStatusProperties;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Owns the Auto-CI loop for a topic: reacts to newly detected upstream CI failures on open pull
 * requests and, when the topic opts into {@code autoSteerCiFailures}, publishes the agent's
 * fixes once its turn settles. With the toggle off both halves stay inert (a visible warning
 * activity for failures, no automatic publish or rebase).
 */
@Service
public class CiAutomationService {

    private static final Logger logger = LoggerFactory.getLogger(CiAutomationService.class);

    private static final String FALLBACK_PUBLISH_TITLE = "Kratis execution updates";

    private final ChangeSetRepository changeSetRepository;
    private final SandboxExecutionRepository sandboxExecutionRepository;
    private final SandboxExecutionService sandboxExecutionService;
    private final SandboxExecutionPublishService publishService;
    // Provider breaks the constructor cycle with PrStatusPoller, which owns this service.
    private final ObjectProvider<PrStatusPoller> prStatusPollerProvider;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final PullRequestStatusProperties pullRequestStatusProperties;
    private final TransactionTemplate readTemplate;
    private final TransactionTemplate writeTemplate;

    // Dedupes concurrent settles for one execution (same shape as SandboxExecutionService's
    // reconcileInFlight); scope-protected by try/finally, nothing to sweep later.
    private final Set<UUID> settleInFlight = ConcurrentHashMap.newKeySet();

    public CiAutomationService(
            PlatformTransactionManager transactionManager,
            ChangeSetRepository changeSetRepository,
            SandboxExecutionRepository sandboxExecutionRepository,
            SandboxExecutionService sandboxExecutionService,
            SandboxExecutionPublishService publishService,
            ObjectProvider<PrStatusPoller> prStatusPollerProvider,
            ExecutionActivityPersistenceService activityPersistenceService,
            PullRequestStatusProperties pullRequestStatusProperties) {
        this.changeSetRepository = Objects.requireNonNull(changeSetRepository);
        this.sandboxExecutionRepository = Objects.requireNonNull(sandboxExecutionRepository);
        this.sandboxExecutionService = Objects.requireNonNull(sandboxExecutionService);
        this.publishService = Objects.requireNonNull(publishService);
        this.prStatusPollerProvider = Objects.requireNonNull(prStatusPollerProvider);
        this.activityPersistenceService = Objects.requireNonNull(activityPersistenceService);
        this.pullRequestStatusProperties = Objects.requireNonNull(pullRequestStatusProperties);
        this.readTemplate = new TransactionTemplate(transactionManager);
        this.readTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTemplate.setReadOnly(true);
        this.writeTemplate = new TransactionTemplate(transactionManager);
        this.writeTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void handleDetectedFailures(UUID changeSetId, List<PullRequestActivityItem> failedChecks) {
        steerFeedback(changeSetId, failedChecks, null);
    }

    public void handleDetectedFeedback(
            UUID changeSetId, List<PullRequestActivityItem> failedChecks, PrStatusRefresher.ThreadClaim threadClaim) {
        steerFeedback(changeSetId, failedChecks != null ? failedChecks : List.of(), threadClaim);
    }

    private void steerFeedback(
            UUID changeSetId, List<PullRequestActivityItem> failedChecks, PrStatusRefresher.ThreadClaim threadClaim) {
        boolean hasFailures = failedChecks != null && !failedChecks.isEmpty();
        boolean hasThreads = threadClaim != null && !threadClaim.threads().isEmpty();
        boolean incrementedAttempt = false;
        try {
            SteeringTarget target = readTemplate.execute(status -> loadTarget(changeSetId));
            if (target == null) {
                return;
            }
            if (!target.autoSteerEnabled()) {
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(), summarizeWarning(failedChecks, threadClaim), null);
                return;
            }

            Integer incremented = writeTemplate.execute(status -> changeSetRepository.incrementCiAutoSteerCountIfBelow(
                    target.changeSetId(), pullRequestStatusProperties.getMaxAutoSteerAttempts()));
            if (incremented == null || incremented == 0) {
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(),
                        (hasFailures && !hasThreads
                                        ? "CI checks failed again"
                                        : hasThreads && !hasFailures
                                                ? "New review threads were posted"
                                                : "CI checks failed and review threads were posted")
                                + ", but the automatic steering limit of "
                                + pullRequestStatusProperties.getMaxAutoSteerAttempts()
                                + " attempts was reached for this change set.",
                        null);
                return;
            }
            incrementedAttempt = true;
            String prompt = CiSteeringPrompt.build(
                    hasFailures
                            ? failedChecks.stream()
                                    .map(item -> new CiSteeringPrompt.Failure(
                                            item.title() != null ? item.title() : item.id(), item.url()))
                                    .toList()
                            : List.of(),
                    hasThreads
                            ? threadClaim.threads().stream()
                                    .map(item -> new CiSteeringPrompt.ReviewThread(
                                            item.id(),
                                            item.author(),
                                            item.path(),
                                            item.line(),
                                            item.url(),
                                            item.preview()))
                                    .toList()
                            : List.of(),
                    true);
            SandboxExecutionService.SteerOutcome outcome =
                    sandboxExecutionService.steerOrWakeExecution(target.executionId(), prompt);
            if (outcome == SandboxExecutionService.SteerOutcome.SKIPPED) {
                // Terminal target (execution or environment gone for good): steering cannot be
                // delivered, so record it and leave the latches alone instead of retrying forever.
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(),
                        (hasThreads && !hasFailures ? "Open review threads detected" : "CI checks failed")
                                + ", but the execution is not available to steer; investigate manually.",
                        null);
                return;
            }
            if (outcome == SandboxExecutionService.SteerOutcome.WAKE_FAILED) {
                // The prompt is durably queued but nothing will wake the environment, so this
                // attempt never reached the agent: refund it and re-arm latches so a later poll
                // retries once the environment can wake.
                logger.warn(
                        "PR steering for change set {} could not wake the environment; will retry on a later poll",
                        changeSetId);
                activityPersistenceService.recordExecutionWarning(
                        target.executionId(),
                        (hasThreads && !hasFailures ? "Open review threads detected" : "CI checks failed")
                                + ", but the environment could not be woken to steer the agent; the prompt is queued and the attempt was refunded",
                        null);
            } else {
                return;
            }
        } catch (RuntimeException e) {
            logger.warn("Failed to steer PR feedback handling for change set {}", changeSetId, e);
        }
        // Transient failure or WAKE_FAILED: refund any consumed attempt and re-arm latches so a
        // later poll can retry instead of permanently losing this feedback episode.
        final boolean shouldRefund = incrementedAttempt;
        writeTemplate.executeWithoutResult(status -> {
            if (shouldRefund) {
                changeSetRepository.decrementCiAutoSteerCount(changeSetId);
            }
            if (hasFailures) {
                changeSetRepository.rearmPrChecksState(changeSetId, PrChecksState.PENDING, PrChecksState.FAILED);
            }
            if (threadClaim != null) {
                changeSetRepository.restorePrSteeredThreadKeys(
                        changeSetId, threadClaim.claimedKeys(), threadClaim.previousKeys());
            }
        });
        logger.info("PR steering for change set {} failed; will retry on a later poll", changeSetId);
    }

    private static String summarizeWarning(
            List<PullRequestActivityItem> failedChecks, PrStatusRefresher.ThreadClaim threadClaim) {
        boolean hasFailures = failedChecks != null && !failedChecks.isEmpty();
        boolean hasThreads = threadClaim != null && !threadClaim.threads().isEmpty();
        if (hasFailures && hasThreads) {
            return "CI checks failed: "
                    + summarize(failedChecks)
                    + "; open review threads: "
                    + threadClaim.threads().size();
        }
        if (hasThreads) {
            return "Open review threads detected: " + threadClaim.threads().size();
        }
        return "CI checks failed: " + summarize(failedChecks);
    }

    /**
     * Publishes the workspace of a settled agent turn when the topic opted into Auto CI. Runs on
     * the caller's (dispatch) thread so the per-execution latch covers the whole publish.
     */
    public void handleTurnSettled(UUID executionId) {
        if (!settleInFlight.add(executionId)) {
            logger.debug("Auto CI settle already in flight for execution {}", executionId);
            return;
        }
        try {
            SettleTarget target = readTemplate.execute(status -> loadSettleTarget(executionId));
            if (target == null) {
                return;
            }
            autoPublish(target);
        } catch (RuntimeException e) {
            logger.warn("Auto CI publish after the turn settled failed for execution {}", executionId, e);
        } finally {
            settleInFlight.remove(executionId);
        }
    }

    private void autoPublish(SettleTarget target) {
        boolean consumedAttempt = false;
        boolean steerDelivered = false;
        boolean published = false;
        try {
            PublishCapabilitiesDto capabilities =
                    publishService.getPublishCapabilities(target.userId(), target.chatId(), target.executionId());
            if (!capabilities.stats().hasChanges()) {
                logger.debug("Auto CI found nothing to publish for execution {}", target.executionId());
                return;
            }
            if (capabilities.rebaseVerdict() != PublishCapabilitiesDto.RebaseVerdict.NOT_NEEDED) {
                try {
                    // rebase() re-observes the workspace on its way out, so the post-rebase title,
                    // body, and digest come back with it; the pre-rebase digest would raise PLAN_CHANGED.
                    capabilities = publishService.rebase(target.userId(), target.chatId(), target.executionId());
                } catch (PublishException e) {
                    if (e.getErrorCode() == PublishException.ErrorCode.REBASE_CONFLICT) {
                        consumedAttempt = consumeSteerAttempt(target, capabilities.defaultBaseBranch());
                        if (consumedAttempt) {
                            SandboxExecutionService.SteerOutcome outcome =
                                    sandboxExecutionService.dispatchSystemSteering(
                                            target.executionId(),
                                            rebaseAndRetestPrompt(capabilities.defaultBaseBranch()));
                            // QUEUED counts as delivered: the prompt is committed on the execution
                            // and a later wake delivers it. WAKE_FAILED does not: the wake did not
                            // happen, so the prompt reaches the agent only if some later resume
                            // wakes the environment.
                            steerDelivered = outcome == SandboxExecutionService.SteerOutcome.DISPATCHED
                                    || outcome == SandboxExecutionService.SteerOutcome.QUEUED;
                            if (steerDelivered) {
                                warn(
                                        target.executionId(),
                                        "Auto CI hit a rebase conflict on origin/"
                                                + capabilities.defaultBaseBranch()
                                                + "; the agent was asked to rebase, resolve the conflicts, and re-run the tests.");
                            } else if (outcome == SandboxExecutionService.SteerOutcome.WAKE_FAILED) {
                                warn(
                                        target.executionId(),
                                        "Auto CI hit a rebase conflict on origin/"
                                                + capabilities.defaultBaseBranch()
                                                + ", but the environment could not be woken to hand the agent the conflict; the prompt is queued and will be delivered when the environment resumes.");
                            } else {
                                warn(
                                        target.executionId(),
                                        "Auto CI hit a rebase conflict on origin/"
                                                + capabilities.defaultBaseBranch()
                                                + ", but the execution is not available to steer; rebase and publish manually.");
                            }
                        }
                        return;
                    }
                    throw e;
                }
                if (!capabilities.stats().hasChanges()) {
                    logger.debug(
                            "Auto CI found nothing to publish after rebase for execution {}", target.executionId());
                    return;
                }
            }
            publishService.publishPullRequest(
                    target.userId(), target.chatId(), target.executionId(), toPublishRequest(target, capabilities));
            published = true;
        } catch (DataAccessException e) {
            logger.warn("Auto CI publish hit a transient database failure for execution {}", target.executionId(), e);
            warn(
                    target.executionId(),
                    "Auto CI could not publish the workspace: " + e.getMessage() + ". It will retry on a later turn.");
            rearmChecks(target);
        } catch (PublishException e) {
            warn(
                    target.executionId(),
                    "Auto CI could not publish the workspace (" + e.getErrorCode() + "): " + e.getMessage());
        } catch (ResponseStatusException e) {
            warn(target.executionId(), "Auto CI could not publish the workspace: " + e.getReason());
        } catch (RuntimeException e) {
            logger.warn("Auto CI publish failed for execution {}", target.executionId(), e);
            warn(target.executionId(), "Auto CI could not publish the workspace: " + e.getMessage());
        } finally {
            // An attempt consumed for a rebase-conflict steer that never reached the agent must not
            // burn the per-change-set budget.
            if (consumedAttempt && !steerDelivered) {
                refundAttempt(target);
            }
        }
        if (published) {
            refreshChecks(target.executionId());
        }
    }

    /**
     * Bounds rebase-conflict handling by the same per-change-set counter as CI steering so
     * conflicts cannot spin the loop forever.
     *
     * @return whether an attempt was consumed for this settle
     */
    private boolean consumeSteerAttempt(SettleTarget target, String baseBranch) {
        if (target.counterChangeSetId() == null) {
            warn(
                    target.executionId(),
                    "Auto CI could not rebase onto origin/"
                            + baseBranch
                            + " and has no change set to bound retries; rebase and publish manually.");
            return false;
        }
        Integer incremented = writeTemplate.execute(status -> changeSetRepository.incrementCiAutoSteerCountIfBelow(
                target.counterChangeSetId(), pullRequestStatusProperties.getMaxAutoSteerAttempts()));
        if (incremented == null || incremented == 0) {
            warn(
                    target.executionId(),
                    "Auto CI hit a rebase conflict on origin/"
                            + baseBranch
                            + ", but the automatic steering limit of "
                            + pullRequestStatusProperties.getMaxAutoSteerAttempts()
                            + " attempts was reached for this change set; rebase and publish manually.");
            return false;
        }
        return true;
    }

    public String rebaseAndRetestPrompt(String baseBranch) {
        return "The publish to the remote repository failed because your changes conflict with the latest commits on "
                + baseBranch
                + ". Rebase your branch onto origin/"
                + baseBranch
                + ", resolve the conflicts, re-run the tests, and make sure everything passes before the changes are"
                + " pushed again.";
    }

    private static PublishPrRequestDto toPublishRequest(SettleTarget target, PublishCapabilitiesDto capabilities) {
        String branchName = target.openBranchName() != null
                ? target.openBranchName()
                : capabilities.target().branchName();
        String title = capabilities.suggestedTitle();
        if (title == null || title.isBlank()) {
            // The LLM summary comes back empty when generation fails. Nobody fills the title in on
            // this path, and a new pull request cannot be created without one, so fall back to the
            // branch name rather than stalling the loop on a vague publish error.
            title = branchName != null && !branchName.isBlank() ? branchName : FALLBACK_PUBLISH_TITLE;
        }
        return new PublishPrRequestDto(
                branchName != null ? branchName : "",
                capabilities.defaultBaseBranch(),
                title,
                capabilities.suggestedBody(),
                false,
                capabilities.commitCount() > 1 || capabilities.hasUncommittedChanges(),
                null,
                null,
                null,
                null,
                null,
                capabilities.digest());
    }

    private void refreshChecks(UUID executionId) {
        try {
            UUID changeSetId = readTemplate.execute(
                    status -> changeSetRepository.findByExecutionIdOrderBySeqAsc(executionId).stream()
                            .filter(cs -> cs.getPrNumber() != null)
                            .reduce((first, second) -> second)
                            .map(ChangeSet::getId)
                            .orElse(null));
            if (changeSetId != null) {
                prStatusPollerProvider.ifAvailable(poller -> poller.refresh(changeSetId));
            }
        } catch (RuntimeException e) {
            // The push already happened, so this is not a publish failure and must not re-arm a
            // checks latch; the next poller tick picks the checks up.
            logger.warn("Auto CI could not refresh the checks after publishing for execution {}", executionId, e);
            warn(
                    executionId,
                    "Auto CI published the workspace but could not refresh the pull request checks; the next poll will pick them up.");
        }
    }

    private void rearmChecks(SettleTarget target) {
        if (target.counterChangeSetId() == null) {
            return;
        }
        UUID changeSetId = target.counterChangeSetId();
        writeTemplate.executeWithoutResult(status ->
                changeSetRepository.rearmPrChecksState(changeSetId, PrChecksState.PENDING, PrChecksState.FAILED));
    }

    private void refundAttempt(SettleTarget target) {
        if (target.counterChangeSetId() == null) {
            return;
        }
        UUID changeSetId = target.counterChangeSetId();
        writeTemplate.executeWithoutResult(status -> changeSetRepository.decrementCiAutoSteerCount(changeSetId));
    }

    private void warn(UUID executionId, String message) {
        try {
            activityPersistenceService.recordExecutionWarning(executionId, message, null);
        } catch (RuntimeException e) {
            logger.warn("Failed to record an Auto CI warning for execution {}", executionId, e);
        }
    }

    private SettleTarget loadSettleTarget(UUID executionId) {
        SandboxExecution execution =
                sandboxExecutionRepository.findById(executionId).orElse(null);
        if (execution == null) {
            return null;
        }
        ChatEntity chat = execution.getChat();
        if (chat == null || !chat.isAutoSteerCiFailures() || chat.getUser() == null) {
            logger.debug("Auto CI is off for execution {}", executionId);
            return null;
        }
        if (execution.getStatus() != SandboxExecutionStatus.IDLE) {
            logger.debug("Skipping Auto CI publish for execution {} in status {}", executionId, execution.getStatus());
            return null;
        }
        ExecutionEnvironment environment = execution.getEnvironment();
        if (environment == null || environment.getStatus() != EnvironmentStatus.CONNECTED) {
            logger.debug("Skipping Auto CI publish for execution {}: environment is not connected", executionId);
            return null;
        }
        if (execution.getRepository() == null) {
            // Auto CI never creates a remote repository; a new-repo execution stays user-driven.
            logger.debug("Skipping Auto CI publish for new-repo execution {}", executionId);
            return null;
        }
        List<ChangeSet> changeSets = changeSetRepository.findByExecutionIdOrderBySeqAsc(executionId);
        ChangeSet latestPullRequestChangeSet = changeSets.stream()
                .filter(cs -> cs.getPrNumber() != null)
                .reduce((first, second) -> second)
                .orElse(null);
        ChangeSet openPullRequestChangeSet = changeSets.stream()
                .filter(cs -> cs.getPrNumber() != null
                        && (cs.getPrStatus() == null || cs.getPrStatus() == PublishedPrStatus.OPEN))
                .reduce((first, second) -> second)
                .orElse(null);
        ChangeSet counterChangeSet = latestPullRequestChangeSet != null
                ? latestPullRequestChangeSet
                : changeSets.isEmpty() ? null : changeSets.getLast();
        return new SettleTarget(
                executionId,
                chat.getId(),
                chat.getUser().getId(),
                openPullRequestChangeSet != null ? openPullRequestChangeSet.getBranchName() : null,
                counterChangeSet != null ? counterChangeSet.getId() : null);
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

    private record SettleTarget(
            UUID executionId, UUID chatId, UUID userId, String openBranchName, UUID counterChangeSetId) {}
}
