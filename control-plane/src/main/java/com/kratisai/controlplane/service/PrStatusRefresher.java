package com.kratisai.controlplane.service;

import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.event.ExecutionStatusChangedEvent;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional persistence half of {@link PrStatusPoller}. Keeps DB locks out of remote HTTP
 * calls by loading the polling target in one short read-only transaction and applying the
 * observed PR / CI status in another.
 */
@Service
public class PrStatusRefresher {

    public record PollTarget(
            long prNumber,
            PublishedPrStatus currentStatus,
            Repository repository,
            RepoProvider provider,
            GitAuthMaterial auth) {}

    private final ChangeSetRepository changeSetRepository;
    private final GitCredentialResolver gitCredentialResolver;
    private final RepoProviderRegistry repoProviderRegistry;
    private final ApplicationEventPublisher eventPublisher;

    public PrStatusRefresher(
            ChangeSetRepository changeSetRepository,
            GitCredentialResolver gitCredentialResolver,
            RepoProviderRegistry repoProviderRegistry,
            ApplicationEventPublisher eventPublisher) {
        this.changeSetRepository = Objects.requireNonNull(changeSetRepository);
        this.gitCredentialResolver = Objects.requireNonNull(gitCredentialResolver);
        this.repoProviderRegistry = Objects.requireNonNull(repoProviderRegistry);
        this.eventPublisher = Objects.requireNonNull(eventPublisher);
    }

    @Transactional(readOnly = true)
    public List<UUID> findCandidateIds(Instant cutoff) {
        return changeSetRepository.findRecentOpenPullRequestIds(PublishedPrStatus.OPEN, cutoff);
    }

    @Transactional(readOnly = true)
    public Optional<PollTarget> load(UUID changeSetId) {
        Optional<ChangeSet> found = changeSetRepository.findWithPollingGraphById(changeSetId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ChangeSet changeSet = found.get();
        SandboxExecution execution = changeSet.getExecution();
        Repository repository = execution.getRepository();
        if (changeSet.getPrNumber() == null || repository == null) {
            return Optional.empty();
        }
        RepoProvider provider = repoProviderRegistry.getProvider(repository);
        if (!provider.supportsPullRequests()) {
            return Optional.empty();
        }
        GitAuthMaterial auth = gitCredentialResolver.resolve(repository);
        return Optional.of(
                new PollTarget(changeSet.getPrNumber(), changeSet.getPrStatus(), repository, provider, auth));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void apply(UUID changeSetId, PublishedPrStatus observedStatus, Instant mergedAt) {
        ChangeSet changeSet =
                changeSetRepository.findWithPollingGraphById(changeSetId).orElse(null);
        if (changeSet == null || observedStatus == null) {
            return;
        }
        PublishedPrStatus previous = changeSet.getPrStatus();
        boolean changed = previous != observedStatus;
        if (observedStatus == PublishedPrStatus.MERGED && changeSet.getPrMergedAt() == null) {
            changeSet.setPrMergedAt(mergedAt != null ? mergedAt : Instant.now());
            changed = true;
        }
        if (!changed) {
            return;
        }
        changeSet.setPrStatus(observedStatus);
        changeSetRepository.save(changeSet);
        SandboxExecution execution = changeSet.getExecution();
        eventPublisher.publishEvent(new ExecutionStatusChangedEvent(
                execution.getChat().getTeam().getId(), execution.getChat().getId(), execution.getId()));
    }

    /**
     * Persists the latest aggregated CI check state and returns {@code true} iff this call
     * atomically transitioned the change set into {@link PrChecksState#FAILED}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean applyChecks(UUID changeSetId, PrChecksState nextState) {
        if (nextState == null) {
            return false;
        }
        ChangeSet changeSet =
                changeSetRepository.findWithPollingGraphById(changeSetId).orElse(null);
        if (changeSet == null) {
            return false;
        }
        boolean transitionedToFailed = false;
        boolean changed = false;

        if (nextState == PrChecksState.FAILED) {
            transitionedToFailed =
                    changeSetRepository.transitionPrChecksStateToFailed(changeSetId, PrChecksState.FAILED) > 0;
            changed = transitionedToFailed;
        } else if (changeSet.getPrChecksState() != nextState) {
            changeSet.setPrChecksState(nextState);
            changeSetRepository.save(changeSet);
            changed = true;
        }

        if (changed) {
            SandboxExecution execution = changeSet.getExecution();
            eventPublisher.publishEvent(new ExecutionStatusChangedEvent(
                    execution.getChat().getTeam().getId(), execution.getChat().getId(), execution.getId()));
        }
        return transitionedToFailed;
    }
}
