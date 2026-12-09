package com.kratisai.controlplane.service;

import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Answers whether an environment still has RUNNING or HITL-waiting executions. Execution status
 * changes only on agent turn boundaries and user actions, never on silence.
 */
@Service
@ConditionalOnProperty(value = "kratis.sandbox.lifecycle.enabled", havingValue = "true", matchIfMissing = true)
public class ExecutionLifecycleService {

    private static final List<SandboxExecutionStatus> ACTIVE_STATUSES =
            List.of(SandboxExecutionStatus.RUNNING, SandboxExecutionStatus.IDLE);

    private final SandboxExecutionRepository sandboxExecutionRepository;
    private final SandboxExecutionActivityRepository activityRepository;
    private final ChangeSetRepository changeSetRepository;

    public ExecutionLifecycleService(
            SandboxExecutionRepository sandboxExecutionRepository,
            SandboxExecutionActivityRepository activityRepository,
            ChangeSetRepository changeSetRepository) {
        this.sandboxExecutionRepository = Objects.requireNonNull(sandboxExecutionRepository);
        this.activityRepository = Objects.requireNonNull(activityRepository);
        this.changeSetRepository = Objects.requireNonNull(changeSetRepository);
    }

    public boolean hasRunningExecutions(UUID environmentId) {
        if (environmentId == null) {
            return false;
        }
        return sandboxExecutionRepository.existsByEnvironmentIdAndStatus(environmentId, SandboxExecutionStatus.RUNNING);
    }

    public boolean hasPendingHitl(UUID environmentId) {
        if (environmentId == null) {
            return false;
        }
        return activityRepository.existsPendingHitlForEnvironment(environmentId);
    }

    /**
     * True when the latest change set of an active execution on this environment has an open pull
     * request whose CI or review checks are still running.
     */
    public boolean hasActiveCiOrReviewChecks(UUID environmentId) {
        if (environmentId == null) {
            return false;
        }
        return changeSetRepository.existsActivePendingChecks(
                environmentId, PublishedPrStatus.OPEN, PrChecksState.PENDING, ACTIVE_STATUSES);
    }
}
