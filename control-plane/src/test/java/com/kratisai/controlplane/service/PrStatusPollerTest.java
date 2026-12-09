package com.kratisai.controlplane.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.config.PullRequestStatusProperties;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.PullRequestSnapshot;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.Repository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PrStatusPollerTest {

    private final PrStatusRefresher refresher = mock(PrStatusRefresher.class);
    private final RepoProvider provider = mock(RepoProvider.class);
    private final Repository repository = mock(Repository.class);
    private final GitAuthMaterial auth = GitAuthMaterial.ofToken("token");
    private final UUID changeSetId = UUID.randomUUID();

    private PrStatusPoller poller;

    private final CiFailureSteeringService ciFailureSteeringService = mock(CiFailureSteeringService.class);

    @BeforeEach
    void setUp() {
        poller = new PrStatusPoller(refresher, new PullRequestStatusProperties(), ciFailureSteeringService);
        when(refresher.findCandidateIds(any(Instant.class))).thenReturn(List.of(changeSetId));
        when(provider.supportsPullRequests()).thenReturn(true);
    }

    @Test
    void skipsWritesWhenTheOpenStatusIsUnchanged() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));

        poller.pollOpenPullRequests();

        verify(refresher, never()).apply(any(), any(), any());
    }

    @Test
    void returnsWhenProviderNoLongerFindsThePullRequest() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L)).thenReturn(null);

        poller.refresh(changeSetId);

        verify(provider, never()).listPullRequestActivity(any(), any(), eq(42L), any(), anyBoolean());
        verify(refresher, never()).apply(any(), any(), any());
    }

    @Test
    void appliesAMergeTransition() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.MERGED));

        poller.pollOpenPullRequests();

        verify(refresher).apply(changeSetId, PublishedPrStatus.MERGED, null);
    }

    @Test
    void passesObservedMergeTimestampToRefresher() {
        Instant mergedAt = Instant.parse("2026-05-01T10:00:00Z");
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(new PullRequestSnapshot(
                        42,
                        PullRequestSnapshot.PullRequestState.MERGED,
                        "https://example.test/pr/42",
                        "feature",
                        "main",
                        "sha",
                        mergedAt));

        poller.pollOpenPullRequests();

        verify(refresher).apply(changeSetId, PublishedPrStatus.MERGED, mergedAt);
    }

    @Test
    void appliesChecksAndRequestsSteeringWhenTransitionedToFailed() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));
        PullRequestActivityItem failedCheck = failedCheckItem("check:1", "build");
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", true))
                .thenReturn(List.of(failedCheck));
        when(refresher.applyChecks(changeSetId, PrChecksState.FAILED)).thenReturn(true);

        poller.pollOpenPullRequests();

        verify(ciFailureSteeringService).handleDetectedFailures(changeSetId, List.of(failedCheck));
    }

    @Test
    void doesNotSteerWhenAlreadyFailed() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));
        PullRequestActivityItem passedCheck = new PullRequestActivityItem(
                "check:1",
                "ci",
                Instant.EPOCH,
                Instant.EPOCH,
                PullRequestActivityItem.State.SUCCESS,
                "build",
                null,
                null,
                null,
                false,
                null,
                0,
                0,
                "",
                "",
                List.of(),
                null,
                List.of());
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", true))
                .thenReturn(List.of(passedCheck));
        when(refresher.applyChecks(changeSetId, PrChecksState.PASSED)).thenReturn(false);

        poller.pollOpenPullRequests();

        verify(ciFailureSteeringService, never()).handleDetectedFailures(any(), any());
    }

    @Test
    void pollsLegacyRowsWithoutAStoredStatus() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(null)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));

        poller.pollOpenPullRequests();

        verify(refresher).apply(changeSetId, PublishedPrStatus.OPEN, null);
    }

    @Test
    void continuesWithRemainingChangeSetsAfterOneFails() {
        UUID otherId = UUID.randomUUID();
        when(refresher.findCandidateIds(any(Instant.class))).thenReturn(List.of(changeSetId, otherId));
        when(refresher.load(changeSetId)).thenThrow(new IllegalStateException("provider unavailable"));
        when(refresher.load(otherId))
                .thenReturn(Optional.of(
                        new PrStatusRefresher.PollTarget(43L, PublishedPrStatus.OPEN, repository, provider, auth)));
        when(provider.getPullRequest(repository, auth, 43L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.CLOSED));

        poller.pollOpenPullRequests();

        verify(refresher).apply(otherId, PublishedPrStatus.CLOSED, null);
    }

    @Test
    void skipsProvidersWithoutPullRequestSupport() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN)));
        when(provider.supportsPullRequests()).thenReturn(false);

        poller.pollOpenPullRequests();

        verify(provider, never()).getPullRequest(any(), any(), eq(42L));
        verify(refresher, never()).apply(any(), any(), any());
    }

    private static PullRequestActivityItem failedCheckItem(String id, String name) {
        return new PullRequestActivityItem(
                id,
                "ci",
                Instant.parse("2026-12-08T10:00:00Z"),
                Instant.parse("2026-12-08T10:00:00Z"),
                PullRequestActivityItem.State.FAILURE,
                name,
                null,
                null,
                null,
                false,
                null,
                0,
                0,
                "boom",
                "boom",
                List.of(),
                null,
                List.of());
    }

    private PrStatusRefresher.PollTarget target(PublishedPrStatus status) {
        return new PrStatusRefresher.PollTarget(42L, status, repository, provider, auth);
    }

    private PullRequestSnapshot snapshot(PullRequestSnapshot.PullRequestState state) {
        return new PullRequestSnapshot(42, state, "https://example.test/pr/42", "feature", "main", "sha", null);
    }
}
