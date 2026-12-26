package com.kratisai.controlplane.service;

import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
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
            GitAuthMaterial auth,
            boolean autoSteerEnabled) {}

    public record ThreadClaim(List<PullRequestActivityItem> threads, String previousKeys, String claimedKeys) {}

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
        boolean autoSteerEnabled =
                execution.getChat() != null && execution.getChat().isAutoSteerCiFailures();
        return Optional.of(new PollTarget(
                changeSet.getPrNumber(), changeSet.getPrStatus(), repository, provider, auth, autoSteerEnabled));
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

    /**
     * Atomically claims any newly opened or updated actionable review threads so concurrent polls
     * never steer twice for the same update.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ThreadClaim> claimNewReviewThreads(
            UUID changeSetId, List<PullRequestActivityItem> actionableThreads) {
        if (actionableThreads == null || actionableThreads.isEmpty()) {
            return Optional.empty();
        }
        ChangeSet changeSet =
                changeSetRepository.findWithPollingGraphById(changeSetId).orElse(null);
        if (changeSet == null) {
            return Optional.empty();
        }

        String previousKeys = changeSet.getPrSteeredThreadKeys();
        Set<String> seenKeys = parseThreadKeys(previousKeys);
        List<PullRequestActivityItem> newThreads = actionableThreads.stream()
                .filter(item -> !seenKeys.contains(threadKey(item)))
                .toList();
        if (newThreads.isEmpty()) {
            return Optional.empty();
        }

        // Keep the latest key per thread ID (including resolved threads) so superseded timestamps
        // do not accumulate and a degraded resolution lookup never re-steers an already-claimed thread.
        Map<String, String> latestByThreadId = new TreeMap<>();
        for (String existingKey : seenKeys) {
            String threadId = extractThreadId(existingKey);
            String current = latestByThreadId.get(threadId);
            if (current == null || extractEpochMillis(existingKey) >= extractEpochMillis(current)) {
                latestByThreadId.put(threadId, existingKey);
            }
        }
        for (PullRequestActivityItem item : newThreads) {
            latestByThreadId.put(item.id(), threadKey(item));
        }
        String nextKeys = String.join("\n", latestByThreadId.values());
        if (changeSetRepository.claimPrSteeredThreadKeys(changeSetId, previousKeys, nextKeys) == 0) {
            return Optional.empty();
        }
        return Optional.of(new ThreadClaim(newThreads, previousKeys, nextKeys));
    }

    static String threadKey(PullRequestActivityItem item) {
        long epochMillis = item.updatedAt() != null
                ? item.updatedAt().toEpochMilli()
                : (item.createdAt() != null ? item.createdAt().toEpochMilli() : 0L);
        return item.id() + "@" + epochMillis;
    }

    private static String extractThreadId(String key) {
        int sep = key.lastIndexOf('@');
        return sep > 0 ? key.substring(0, sep) : key;
    }

    private static long extractEpochMillis(String key) {
        int sep = key.lastIndexOf('@');
        if (sep < 0 || sep + 1 >= key.length()) {
            return 0L;
        }
        try {
            return Long.parseLong(key.substring(sep + 1));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static Set<String> parseThreadKeys(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashSet<>();
        }
        return Arrays.stream(raw.split("\\R"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
