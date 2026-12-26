package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.ExecutionStatusChangedEvent;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

class PrStatusRefresherTest {

    private final ChangeSetRepository changeSetRepository = mock(ChangeSetRepository.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final PrStatusRefresher refresher = new PrStatusRefresher(
            changeSetRepository, mock(GitCredentialResolver.class), mock(RepoProviderRegistry.class), eventPublisher);

    @Test
    void applyUpdatesStatusWithoutBumpingChatActivity() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        ChatEntity chat = changeSet.getExecution().getChat();

        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));

        refresher.apply(changeSetId, PublishedPrStatus.OPEN, null);

        verify(changeSet).setPrStatus(PublishedPrStatus.OPEN);
        verify(changeSetRepository).save(changeSet);
        verify(chat, never()).touchUpdatedAt(any());
        verify(eventPublisher).publishEvent(any(ExecutionStatusChangedEvent.class));
    }

    @Test
    void applyMergedPersistsProviderMergeTimestamp() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mock(ChangeSet.class);
        SandboxExecution execution = mock(SandboxExecution.class);
        ChatEntity chat = mock(ChatEntity.class);
        Team team = mock(Team.class);
        Instant mergedAt = Instant.parse("2026-05-01T10:00:00Z");

        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));
        when(changeSet.getExecution()).thenReturn(execution);
        when(execution.getId()).thenReturn(UUID.randomUUID());
        when(execution.getChat()).thenReturn(chat);
        when(chat.getId()).thenReturn(UUID.randomUUID());
        when(chat.getTeam()).thenReturn(team);
        when(team.getId()).thenReturn(UUID.randomUUID());

        refresher.apply(changeSetId, PublishedPrStatus.MERGED, mergedAt);

        verify(changeSet).setPrStatus(PublishedPrStatus.MERGED);
        verify(changeSet).setPrMergedAt(mergedAt);
        verify(changeSetRepository).save(changeSet);
        verify(chat, never()).touchUpdatedAt(any());
        verify(eventPublisher).publishEvent(any(ExecutionStatusChangedEvent.class));
    }

    @Test
    void applyChecksAtomicallyClaimsFailedTransitionAndPublishesEvent() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));
        when(changeSetRepository.transitionPrChecksStateToFailed(changeSetId, PrChecksState.FAILED))
                .thenReturn(1)
                .thenReturn(0);

        assertThat(refresher.applyChecks(changeSetId, PrChecksState.FAILED)).isTrue();
        assertThat(refresher.applyChecks(changeSetId, PrChecksState.FAILED)).isFalse();
        verify(eventPublisher, org.mockito.Mockito.times(1)).publishEvent(any(ExecutionStatusChangedEvent.class));
    }

    @Test
    void applyChecksUpdatesPendingAndPublishesEvent() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));

        assertThat(refresher.applyChecks(changeSetId, PrChecksState.PENDING)).isFalse();
        verify(changeSet).setPrChecksState(PrChecksState.PENDING);
        verify(changeSetRepository).save(changeSet);
        verify(eventPublisher).publishEvent(any(ExecutionStatusChangedEvent.class));
    }

    @Test
    void claimNewReviewThreadsDedupesSeenKeys() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        Instant firstTime = Instant.parse("2026-12-26T10:00:00Z");
        Instant secondTime = Instant.parse("2026-12-26T10:05:00Z");
        PullRequestActivityItem t1 = threadItem("thread:1", firstTime);
        PullRequestActivityItem t2 = threadItem("thread:2", secondTime);

        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));
        when(changeSet.getPrSteeredThreadKeys()).thenReturn(PrStatusRefresher.threadKey(t1));
        String expectedNext = PrStatusRefresher.threadKey(t1) + "\n" + PrStatusRefresher.threadKey(t2);
        when(changeSetRepository.claimPrSteeredThreadKeys(changeSetId, PrStatusRefresher.threadKey(t1), expectedNext))
                .thenReturn(1);

        Optional<PrStatusRefresher.ThreadClaim> claim = refresher.claimNewReviewThreads(changeSetId, List.of(t1, t2));

        assertThat(claim).isPresent();
        assertThat(claim.get().threads()).containsExactly(t2);
        assertThat(claim.get().previousKeys()).isEqualTo(PrStatusRefresher.threadKey(t1));
        assertThat(claim.get().claimedKeys()).isEqualTo(expectedNext);
    }

    @Test
    void claimNewReviewThreadsPrunesSupersededTimestampsWhileRetainingResolvedThreads() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        Instant oldTime = Instant.parse("2026-12-26T09:00:00Z");
        Instant newTime = Instant.parse("2026-12-26T10:05:00Z");
        PullRequestActivityItem updatedThread = threadItem("thread:1", newTime);
        String resolvedKey = "thread:resolved@" + oldTime.toEpochMilli();
        String previousKeys = "thread:1@" + oldTime.toEpochMilli() + "\n" + resolvedKey;
        String expectedNext = PrStatusRefresher.threadKey(updatedThread) + "\n" + resolvedKey;

        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));
        when(changeSet.getPrSteeredThreadKeys()).thenReturn(previousKeys);
        when(changeSetRepository.claimPrSteeredThreadKeys(changeSetId, previousKeys, expectedNext))
                .thenReturn(1);

        Optional<PrStatusRefresher.ThreadClaim> claim =
                refresher.claimNewReviewThreads(changeSetId, List.of(updatedThread));

        assertThat(claim).isPresent();
        assertThat(claim.get().threads()).containsExactly(updatedThread);
        assertThat(claim.get().claimedKeys()).isEqualTo(expectedNext);
    }

    @Test
    void claimNewReviewThreadsReturnsEmptyWhenCasLosesRace() {
        UUID changeSetId = UUID.randomUUID();
        ChangeSet changeSet = mockPollingChangeSet();
        PullRequestActivityItem t1 = threadItem("thread:1", Instant.parse("2026-12-26T10:00:00Z"));
        when(changeSetRepository.findWithPollingGraphById(changeSetId)).thenReturn(Optional.of(changeSet));
        when(changeSet.getPrSteeredThreadKeys()).thenReturn(null);
        when(changeSetRepository.claimPrSteeredThreadKeys(changeSetId, null, PrStatusRefresher.threadKey(t1)))
                .thenReturn(0);

        assertThat(refresher.claimNewReviewThreads(changeSetId, List.of(t1))).isEmpty();
    }

    private static PullRequestActivityItem threadItem(String id, Instant updatedAt) {
        return new PullRequestActivityItem(
                id,
                "reviewer",
                updatedAt,
                updatedAt,
                null,
                null,
                "https://example.test/pr/42",
                "src/App.java",
                10,
                false,
                new PullRequestActivityItem.ReplyTarget(null, id, false),
                0,
                5,
                "hello",
                "hello",
                List.of(),
                List.of());
    }

    private static ChangeSet mockPollingChangeSet() {
        ChangeSet changeSet = mock(ChangeSet.class);
        SandboxExecution execution = mock(SandboxExecution.class);
        ChatEntity chat = mock(ChatEntity.class);
        Team team = mock(Team.class);
        when(changeSet.getExecution()).thenReturn(execution);
        when(execution.getId()).thenReturn(UUID.randomUUID());
        when(execution.getChat()).thenReturn(chat);
        when(chat.getId()).thenReturn(UUID.randomUUID());
        when(chat.getTeam()).thenReturn(team);
        when(team.getId()).thenReturn(UUID.randomUUID());
        return changeSet;
    }
}
