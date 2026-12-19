package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlResolverKind;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.SkillWriteStaged;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Consumes HITL decisions for approvals that gate a staged team-skill write. The connector stages
 * the archive in its state root and never receives the decision; on approval this reads the archive
 * back via {@code env.read_file_bytes} (verified against the staged snapshot), persists it through
 * {@link TeamSkillService}, records a PUBLISH activity, and steers the agent.
 *
 * <p>Every non-approved outcome that reaches this consumer (decline, cancellation, or timeout) reads
 * the staged archive once with delete-after-read so the connector removes it. When the environment
 * is gone or the connector cannot be reached, the archive is left to the connector's stale-archive
 * prune. A timeout is already explained to the agent by {@link PendingHitlTimeoutService}, so this
 * consumer does not steer a second time.
 *
 * <p>Fresh decisions arrive as {@link SandboxExecutionStagedSkillWriteDecidedEvent}; replays of
 * already-resolved approvals never publish it.
 *
 * <p>The decision is consumed off the committing thread: the read-back is a connector round trip and
 * the writes run in their own transaction, so the HTTP reply, the connector reply, and the timeout
 * sweeper are never blocked and the writes never join the already-committed transaction.
 */
@Service
public class StagedTeamSkillWriteService {

    private static final Logger logger = LoggerFactory.getLogger(StagedTeamSkillWriteService.class);

    /** Matches the connector-side cap; 8 MiB decoded stays below the outbound frame budget. */
    private static final long MAX_ARCHIVE_BYTES = 8L * 1024 * 1024;

    private static final long READ_TIMEOUT_SECONDS = 15;

    private final SandboxExecutionActivityRepository activityRepository;
    private final SandboxExecutionRepository executionRepository;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final EnvironmentRpcClient environmentRpcClient;
    private final TeamSkillService teamSkillService;
    private final SandboxExecutionService sandboxExecutionService;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final Executor dispatchExecutor;

    public StagedTeamSkillWriteService(
            SandboxExecutionActivityRepository activityRepository,
            SandboxExecutionRepository executionRepository,
            ExecutionActivityPersistenceService activityPersistenceService,
            EnvironmentRpcClient environmentRpcClient,
            TeamSkillService teamSkillService,
            SandboxExecutionService sandboxExecutionService,
            ApplicationEventPublisher eventPublisher,
            PlatformTransactionManager transactionManager,
            @Qualifier("dispatchExecutor") Executor dispatchExecutor) {
        this.activityRepository = activityRepository;
        this.executionRepository = executionRepository;
        this.activityPersistenceService = activityPersistenceService;
        this.environmentRpcClient = environmentRpcClient;
        this.teamSkillService = teamSkillService;
        this.sandboxExecutionService = sandboxExecutionService;
        this.eventPublisher = eventPublisher;
        this.requiresNewTransactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.dispatchExecutor = dispatchExecutor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStagedSkillWriteDecided(SandboxExecutionStagedSkillWriteDecidedEvent event) {
        // The read-back waits on the connector: run it off the committing thread so the
        // resolution reply and the timeout sweeper are never held up by it.
        try {
            dispatchExecutor.execute(() -> {
                try {
                    consume(event.teamId(), event.executionId(), event.actionId());
                } catch (RuntimeException e) {
                    logger.error(
                            "Failed to consume staged skill write for execution {} (actionId='{}')",
                            event.executionId(),
                            event.actionId(),
                            e);
                }
            });
        } catch (RuntimeException e) {
            logger.error(
                    "Failed to schedule staged skill write consumption for execution {} (actionId='{}')",
                    event.executionId(),
                    event.actionId(),
                    e);
        }
    }

    /**
     * Reads the decision recorded on the activity row. APPROVED consumes the staged archive;
     * everything else discards it. Consumption drains the staged file, so a repeated event (which
     * the replay path never publishes) fails its read loudly.
     */
    void consume(UUID teamId, UUID executionId, String actionId) {
        StagedDecision decision = readDecision(executionId, actionId);
        if (decision == null) {
            return;
        }
        SkillWriteStaged staged = decision.staged();
        UUID environmentId =
                executionRepository.findEnvironmentIdByExecutionId(executionId).orElse(null);
        if (environmentId == null) {
            if (decision.response() == HitlResponse.APPROVED) {
                recordFailure(executionId, teamId, actionId, staged, "the execution environment is gone");
            } else {
                steerNotApproved(executionId, decision);
            }
            return;
        }
        if (decision.response() == HitlResponse.APPROVED) {
            persistAfterApproval(teamId, executionId, environmentId, actionId, decision);
            return;
        }
        discardStagedArchive(environmentId, executionId, staged);
        steerNotApproved(executionId, decision);
    }

    /** Steers a non-approved outcome, except a timeout that PendingHitlTimeoutService already steers. */
    private void steerNotApproved(UUID executionId, StagedDecision decision) {
        if (decision.resolverKind() == HitlResolverKind.TIMEOUT) {
            return;
        }
        dispatchSteering(executionId, notApprovedNotice(decision));
    }

    private StagedDecision readDecision(UUID executionId, String actionId) {
        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(executionId, actionId)
                .orElse(null);
        if (activity == null) {
            logger.warn(
                    "Staged skill write decision for execution {} (actionId='{}') has no activity row; ignoring",
                    executionId,
                    actionId);
            return null;
        }
        ActivityDetail detail = activityPersistenceService.detailOrNull(activity);
        ActivityHitl hitl = detail != null ? detail.hitl() : null;
        SkillWriteStaged staged = hitl != null ? hitl.skillWrite() : null;
        if (staged == null) {
            logger.warn(
                    "Staged skill write decision for execution {} (actionId='{}') carries no staged archive; ignoring",
                    executionId,
                    actionId);
            return null;
        }
        HitlResolverKind resolverKind =
                hitl.resolvedBy() != null ? hitl.resolvedBy().kind() : null;
        return new StagedDecision(hitl.response(), resolverKind, staged);
    }

    private void persistAfterApproval(
            UUID teamId, UUID executionId, UUID environmentId, String actionId, StagedDecision decision) {
        SkillWriteStaged staged = decision.staged();
        byte[] archive;
        try {
            archive = readStagedArchive(environmentId, executionId, staged);
        } catch (StagedArchiveException e) {
            // The read failed, so the connector may still hold the archive: drain it before
            // reporting the failure.
            discardStagedArchive(environmentId, executionId, staged);
            recordFailure(executionId, teamId, actionId, staged, e.getMessage());
            return;
        }
        TeamSkillWriteResult result;
        try {
            result = requiresNewTransactionTemplate.execute(status -> {
                TeamSkillWriteResult written = teamSkillService.writeSkillFromSandbox(teamId, archive);
                boolean created = written.status() == TeamSkillWriteResult.Status.CREATED;
                String description = (created ? "Created" : "Updated") + " team skill '" + written.name() + "'";
                recordPublish(
                        executionId,
                        teamId,
                        "team-skill:" + written.name(),
                        description,
                        ActivityStatus.COMPLETED,
                        !created);
                return written;
            });
        } catch (RuntimeException e) {
            String reason =
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            recordFailure(executionId, teamId, actionId, staged, "saving it failed: " + reason);
            return;
        }
        if (result == null) {
            recordFailure(executionId, teamId, actionId, staged, "saving it produced no result");
            return;
        }
        dispatchSteering(
                executionId,
                "System notice: The user approved the team skill write you requested. Team skill '" + result.name()
                        + "' was saved to the team catalog (checksum " + result.checksumSha256()
                        + "). Do not write it again unless asked.");
        logger.info(
                "Staged skill write for execution {} (actionId='{}') {} team skill '{}'",
                executionId,
                actionId,
                result.status() == TeamSkillWriteResult.Status.CREATED ? "created" : "updated",
                result.name());
    }

    private byte[] readStagedArchive(UUID environmentId, UUID executionId, SkillWriteStaged staged) {
        EnvironmentConnectorResult.ReadFileBytes result;
        try {
            result = environmentRpcClient.request(
                    environmentId,
                    new EnvironmentRpcPayload.ReadFileBytes(
                            staged.path(), MAX_ARCHIVE_BYTES, executionId.toString(), true),
                    READ_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StagedArchiveException("reading the staged archive was interrupted");
        } catch (TimeoutException e) {
            throw new StagedArchiveException("reading the staged archive timed out; the sandbox did not respond");
        } catch (RuntimeException e) {
            String reason =
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            throw new StagedArchiveException("reading the staged archive failed: " + reason);
        }
        if (result == null) {
            throw new StagedArchiveException("the connector returned no archive bytes");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(result.data());
        } catch (IllegalArgumentException e) {
            throw new StagedArchiveException("the staged archive is not valid base64");
        }
        if (result.sizeBytes() != decoded.length) {
            throw new StagedArchiveException("the staged archive size mismatch (reported " + result.sizeBytes()
                    + ", decoded " + decoded.length + ")");
        }
        if (decoded.length != staged.sizeBytes()) {
            throw new StagedArchiveException("the staged archive changed size since staging (expected "
                    + staged.sizeBytes() + ", got " + decoded.length + ")");
        }
        if (!sha256Hex(decoded).equals(staged.sha256())) {
            throw new StagedArchiveException(
                    "the staged archive failed its integrity check (SHA-256 mismatch since staging)");
        }
        return decoded;
    }

    /** Approval granted or archive gone: record the outcome, fail loudly, steer the agent. */
    private void recordFailure(UUID executionId, UUID teamId, String actionId, SkillWriteStaged staged, String reason) {
        logger.warn(
                "Staged skill write for execution {} (actionId='{}') could not be consumed: {}",
                executionId,
                actionId,
                reason);
        requiresNewTransactionTemplate.executeWithoutResult(status -> recordPublish(
                executionId,
                teamId,
                "team-skill:" + staged.name(),
                "Team skill '" + staged.name() + "' was not saved: " + reason,
                ActivityStatus.FAILED,
                false));
        dispatchSteering(
                executionId,
                "System notice: The user approved saving the team skill '" + staged.name()
                        + "', but it could not be saved: " + reason
                        + ". The skill is not available in the team catalog; re-run the skill write if it is still wanted.");
    }

    /**
     * Reads the staged archive so the connector deletes it. Used for every outcome that does not
     * persist the skill; failures are logged because the connector's stale-archive prune removes
     * the file later.
     */
    private void discardStagedArchive(UUID environmentId, UUID executionId, SkillWriteStaged staged) {
        try {
            environmentRpcClient.request(
                    environmentId,
                    new EnvironmentRpcPayload.ReadFileBytes(
                            staged.path(), MAX_ARCHIVE_BYTES, executionId.toString(), true),
                    READ_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while discarding staged archive for execution {}", executionId);
        } catch (RuntimeException | TimeoutException e) {
            logger.warn(
                    "Could not discard staged archive {} for execution {}: {}",
                    staged.path(),
                    executionId,
                    e.toString());
        }
    }

    /** Words the outcome by who decided, so a rule decline is not reported as a user decline. */
    private String notApprovedNotice(StagedDecision decision) {
        String name = decision.staged().name();
        if (decision.response() == HitlResponse.DECLINED) {
            if (decision.resolverKind() == HitlResolverKind.RULE) {
                return "The team's approval rules declined the team skill write for '" + name
                        + "'. The staged archive was discarded; do not attempt this write again.";
            }
            return "The user declined the team skill write for '" + name
                    + "'. The staged archive was discarded; do not attempt this write again.";
        }
        // Cancelled without a human decision: align with the timeout guidance so the agent does
        // not read the cancellation as a rejection or retry blindly.
        return "System notice: the approval request for the team skill write of '" + name
                + "' was cancelled before a decision was made, so this is not a rejection of the skill itself."
                + " The staged archive was discarded; continue the task without performing that action, or choose a"
                + " safe alternative if it was essential.";
    }

    private void recordPublish(
            UUID executionId,
            UUID teamId,
            String recordActionId,
            String description,
            ActivityStatus status,
            boolean isUpdate) {
        ActivityDetail detail =
                ActivityDetail.builder().title(description).isUpdate(isUpdate).build();
        SandboxExecutionActivity row = activityPersistenceService.recordActivity(
                executionId, ActivityType.PUBLISH, description, recordActionId, status, detail);
        if (row != null) {
            eventPublisher.publishEvent(new SandboxExecutionActivityEvent(
                    teamId,
                    executionId,
                    ActivityType.PUBLISH,
                    description,
                    recordActionId,
                    status,
                    detail,
                    row.getCreatedAt()));
        }
        logger.debug(
                "Recorded PUBLISH activity for execution {} (actionId='{}'): {}",
                executionId,
                recordActionId,
                description);
    }

    private void dispatchSteering(UUID executionId, String prompt) {
        try {
            sandboxExecutionService.dispatchSystemSteering(executionId, prompt);
        } catch (RuntimeException e) {
            logger.warn("Failed to dispatch staged-skill-write steering for execution {}", executionId, e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** The recorded decision for one staged write. */
    private record StagedDecision(HitlResponse response, HitlResolverKind resolverKind, SkillWriteStaged staged) {}

    /** The staged archive could not be read or failed verification; the decision itself is final. */
    private static final class StagedArchiveException extends RuntimeException {
        private StagedArchiveException(String message) {
            super(message);
        }
    }
}
