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

    private final CiAutomationService ciAutomationService = mock(CiAutomationService.class);

    @BeforeEach
    void setUp() {
        poller = new PrStatusPoller(refresher, new PullRequestStatusProperties(), ciAutomationService);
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

        verify(ciAutomationService).handleDetectedFailures(changeSetId, List.of(failedCheck));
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
                List.of());
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", true))
                .thenReturn(List.of(passedCheck));
        when(refresher.applyChecks(changeSetId, PrChecksState.PASSED)).thenReturn(false);

        poller.pollOpenPullRequests();

        verify(ciAutomationService, never()).handleDetectedFailures(any(), any());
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
                .thenReturn(Optional.of(new PrStatusRefresher.PollTarget(
                        43L, PublishedPrStatus.OPEN, repository, provider, auth, false)));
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

    @Test
    void pollsFullActivityAndSteersOnNewReviewThreadsWhenAutoSteerIsEnabled() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN, true)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));
        PullRequestActivityItem thread = reviewThreadItem("thread:10", "reviewer", null, false);
        PullRequestActivityItem resolved =
                reviewThreadItem("thread:11", "reviewer", PullRequestActivityItem.State.RESOLVED, false);
        PullRequestActivityItem outdated = reviewThreadItem("thread:12", "reviewer", null, true);
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", false))
                .thenReturn(List.of(thread, resolved, outdated));
        when(refresher.applyChecks(changeSetId, PrChecksState.NONE)).thenReturn(false);
        PrStatusRefresher.ThreadClaim claim =
                new PrStatusRefresher.ThreadClaim(List.of(thread), null, "thread:10@1765188000000");
        when(refresher.claimNewReviewThreads(changeSetId, List.of(thread))).thenReturn(Optional.of(claim));

        poller.pollOpenPullRequests();

        verify(ciAutomationService).handleDetectedFeedback(changeSetId, List.of(), claim);
        verify(ciAutomationService, never()).handleDetectedFailures(any(), any());
    }

    @Test
    void stillSteersFailedChecksWhenClaimNewReviewThreadsThrows() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN, true)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));
        PullRequestActivityItem failedCheck = failedCheckItem("check:1", "build");
        PullRequestActivityItem thread = reviewThreadItem("thread:10", "reviewer", null, false);
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", false))
                .thenReturn(List.of(failedCheck, thread));
        when(refresher.applyChecks(changeSetId, PrChecksState.FAILED)).thenReturn(true);
        when(refresher.claimNewReviewThreads(changeSetId, List.of(thread)))
                .thenThrow(new RuntimeException("transient db error"));

        poller.pollOpenPullRequests();

        verify(ciAutomationService).handleDetectedFailures(changeSetId, List.of(failedCheck));
        verify(ciAutomationService, never()).handleDetectedFeedback(any(), any(), any());
    }

    @Test
    void combinesFailedChecksAndNewReviewThreadsIntoOneSteerCall() {
        when(refresher.load(changeSetId)).thenReturn(Optional.of(target(PublishedPrStatus.OPEN, true)));
        when(provider.getPullRequest(repository, auth, 42L))
                .thenReturn(snapshot(PullRequestSnapshot.PullRequestState.OPEN));
        PullRequestActivityItem failedCheck = failedCheckItem("check:1", "build");
        PullRequestActivityItem thread = reviewThreadItem("thread:10", "reviewer", null, false);
        when(provider.listPullRequestActivity(repository, auth, 42L, "sha", false))
                .thenReturn(List.of(failedCheck, thread));
        when(refresher.applyChecks(changeSetId, PrChecksState.FAILED)).thenReturn(true);
        PrStatusRefresher.ThreadClaim claim =
                new PrStatusRefresher.ThreadClaim(List.of(thread), null, "thread:10@1765188000000");
        when(refresher.claimNewReviewThreads(changeSetId, List.of(thread))).thenReturn(Optional.of(claim));

        poller.pollOpenPullRequests();

        verify(ciAutomationService).handleDetectedFeedback(changeSetId, List.of(failedCheck), claim);
        verify(ciAutomationService, never()).handleDetectedFailures(any(), any());
    }

    private static PullRequestActivityItem reviewThreadItem(
            String id, String author, PullRequestActivityItem.State state, boolean outdated) {
        return new PullRequestActivityItem(
                id,
                author,
                Instant.parse("2026-12-08T10:00:00Z"),
                Instant.parse("2026-12-08T10:00:00Z"),
                state,
                null,
                "https://example.test/pr/42#discussion_r10",
                "src/App.java",
                12,
                outdated,
                new PullRequestActivityItem.ReplyTarget(null, "10", false),
                0,
                14,
                "Please fix it",
                "Please fix it",
                List.of(),
                List.of());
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
                List.of());
    }

    private PrStatusRefresher.PollTarget target(PublishedPrStatus status) {
        return target(status, false);
    }

    private PrStatusRefresher.PollTarget target(PublishedPrStatus status, boolean autoSteerEnabled) {
        return new PrStatusRefresher.PollTarget(42L, status, repository, provider, auth, autoSteerEnabled);
    }

    private PullRequestSnapshot snapshot(PullRequestSnapshot.PullRequestState state) {
        return new PullRequestSnapshot(42, state, "https://example.test/pr/42", "feature", "main", "sha", null);
    }
}
