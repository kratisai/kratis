package com.kratisai.controlplane.service;

import com.kratisai.controlplane.config.PullRequestStatusProperties;
import com.kratisai.controlplane.git.provider.PullRequestActivity;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.PullRequestSnapshot;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Periodically reconciles open published pull requests with their upstream host so merged or
 * closed PRs and CI check states update the execution timeline and trigger optional steering.
 */
@Service
public class PrStatusPoller {

    private static final Logger logger = LoggerFactory.getLogger(PrStatusPoller.class);

    private final PrStatusRefresher refresher;
    private final PullRequestStatusProperties properties;
    private final CiFailureSteeringService ciFailureSteeringService;

    public PrStatusPoller(
            PrStatusRefresher refresher,
            PullRequestStatusProperties properties,
            CiFailureSteeringService ciFailureSteeringService) {
        this.refresher = Objects.requireNonNull(refresher);
        this.properties = Objects.requireNonNull(properties);
        this.ciFailureSteeringService = Objects.requireNonNull(ciFailureSteeringService);
    }

    @Scheduled(fixedDelayString = "${kratis.pull-request-status.poll-interval:60s}")
    public void pollOpenPullRequests() {
        if (!properties.isEnabled()) {
            return;
        }
        Instant cutoff = Instant.now().minus(properties.getMaxExecutionAge());
        List<UUID> ids = refresher.findCandidateIds(cutoff);
        for (UUID id : ids) {
            refresh(id);
        }
    }

    public void refresh(UUID changeSetId) {
        PrStatusRefresher.PollTarget target = null;
        try {
            target = refresher.load(changeSetId).orElse(null);
            if (target == null || !target.provider().supportsPullRequests()) {
                return;
            }
            PullRequestSnapshot snapshot =
                    target.provider().getPullRequest(target.repository(), target.auth(), target.prNumber());
            if (snapshot == null) {
                return;
            }
            PublishedPrStatus observed = toPublishedStatus(snapshot.state());
            if (observed != target.currentStatus()) {
                refresher.apply(changeSetId, observed, snapshot.mergedAt());
            }

            if (observed == PublishedPrStatus.OPEN
                    && snapshot.headSha() != null
                    && !snapshot.headSha().isBlank()) {
                List<PullRequestActivityItem> activity = target.provider()
                        .listPullRequestActivity(
                                target.repository(), target.auth(), target.prNumber(), snapshot.headSha(), true);
                PrChecksState overall = PullRequestActivity.checksState(activity);
                boolean newlyFailed = refresher.applyChecks(changeSetId, overall);
                if (newlyFailed) {
                    List<PullRequestActivityItem> failedChecks = activity.stream()
                            .filter(item -> item.state() == PullRequestActivityItem.State.FAILURE)
                            .toList();
                    ciFailureSteeringService.handleDetectedFailures(changeSetId, failedChecks);
                }
            }
        } catch (Exception e) {
            logger.warn(
                    "PR status poll failed for changeSet {} (PR #{}): {}",
                    changeSetId,
                    target != null ? target.prNumber() : null,
                    e.getMessage(),
                    e);
        }
    }

    private static PublishedPrStatus toPublishedStatus(PullRequestSnapshot.PullRequestState state) {
        return switch (state) {
            case OPEN -> PublishedPrStatus.OPEN;
            case MERGED -> PublishedPrStatus.MERGED;
            case CLOSED -> PublishedPrStatus.CLOSED;
        };
    }
}
