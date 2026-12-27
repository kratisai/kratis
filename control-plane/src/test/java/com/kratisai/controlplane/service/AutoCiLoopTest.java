package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.restdto.PublishCapabilitiesDto;
import com.kratisai.controlplane.api.restdto.PublishPrRequestDto;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.config.PullRequestStatusProperties;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.PullRequestSnapshot;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.PrChecksState;
import com.kratisai.controlplane.model.PublishedPrStatus;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.User;
import com.kratisai.controlplane.repository.ChangeSetRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * Wires the real {@link PrStatusPoller}, {@link PrStatusRefresher}, and {@link CiAutomationService}
 * together to prove the Auto-CI loop closes: failing checks steer the agent, the settled fix turn
 * publishes to the same pull request, and a later pass ends the loop.
 */
class AutoCiLoopTest {

    private static final UUID CHANGE_SET_ID = UUID.randomUUID();
    private static final UUID CHAT_ID = UUID.randomUUID();
    private static final UUID EXECUTION_ID = UUID.randomUUID();
    private static final UUID ENV_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final String HEAD_SHA = "head-sha";

    private final ChangeSetRepository changeSetRepository = mock(ChangeSetRepository.class);
    private final SandboxExecutionRepository sandboxExecutionRepository = mock(SandboxExecutionRepository.class);
    private final SandboxExecutionService sandboxExecutionService = mock(SandboxExecutionService.class);
    private final SandboxExecutionPublishService publishService = mock(SandboxExecutionPublishService.class);
    private final ExecutionActivityPersistenceService activityPersistenceService =
            mock(ExecutionActivityPersistenceService.class);
    private final RepoProvider repoProvider = mock(RepoProvider.class);
    private final GitAuthMaterial auth = GitAuthMaterial.ofToken("token");
    private final PullRequestStatusProperties properties = new PullRequestStatusProperties();

    private final AtomicReference<PrStatusPoller> pollerRef = new AtomicReference<>();

    private ChatEntity chat;
    private ChangeSet changeSet;
    private CiAutomationService ciAutomationService;
    private PrStatusPoller poller;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        Team team = new Team("Team", "desc");
        team.setId(UUID.randomUUID());
        User user = new User("owner@kratis.ai", "hash", "Owner");
        user.setId(USER_ID);
        chat = new ChatEntity(team, user, "Topic");
        chat.setId(CHAT_ID);
        chat.setAutoSteerCiFailures(true);

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENV_ID);
        environment.setTeam(team);
        environment.setStatus(EnvironmentStatus.CONNECTED);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(EXECUTION_ID);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        execution.setRepository(
                new Repository("org/repo", "https://github.com/org/repo.git", "main", RepositoryType.GITHUB));
        execution.setStatus(SandboxExecutionStatus.IDLE);

        changeSet = new ChangeSet(execution, 1, "base", HEAD_SHA, "feat", 42L, "url", "main", Instant.now());
        changeSet.setPrStatus(PublishedPrStatus.OPEN);
        ReflectionTestUtils.setField(changeSet, "id", CHANGE_SET_ID);

        when(changeSetRepository.findWithPollingGraphById(CHANGE_SET_ID)).thenReturn(Optional.of(changeSet));
        when(changeSetRepository.findWithSteeringGraphById(CHANGE_SET_ID)).thenReturn(Optional.of(changeSet));
        when(changeSetRepository.findByExecutionIdOrderBySeqAsc(EXECUTION_ID)).thenReturn(List.of(changeSet));
        // Models the guarded transition: it only reports a newly failed episode while the change
        // set is not already FAILED, so a regression that steers twice for one failure fails here.
        when(changeSetRepository.transitionPrChecksStateToFailed(CHANGE_SET_ID, PrChecksState.FAILED))
                .thenAnswer(invocation -> {
                    if (changeSet.getPrChecksState() == PrChecksState.FAILED) {
                        return 0;
                    }
                    changeSet.setPrChecksState(PrChecksState.FAILED);
                    return 1;
                });
        when(changeSetRepository.incrementCiAutoSteerCountIfBelow(CHANGE_SET_ID, 3))
                .thenReturn(1);
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(repoProvider.supportsPullRequests()).thenReturn(true);
        when(repoProvider.getPullRequest(any(Repository.class), eq(auth), eq(42L)))
                .thenReturn(new PullRequestSnapshot(
                        42L, PullRequestSnapshot.PullRequestState.OPEN, "url", "feat", "main", HEAD_SHA, null));
        when(sandboxExecutionService.steerOrWakeExecution(any(), anyString()))
                .thenReturn(SandboxExecutionService.SteerOutcome.DISPATCHED);

        RepoProviderRegistry providerRegistry = mock(RepoProviderRegistry.class);
        when(providerRegistry.getProvider(any(Repository.class))).thenReturn(repoProvider);
        GitCredentialResolver credentialResolver = mock(GitCredentialResolver.class);
        when(credentialResolver.resolve(any(Repository.class))).thenReturn(auth);

        PrStatusRefresher refresher = new PrStatusRefresher(
                changeSetRepository, credentialResolver, providerRegistry, mock(ApplicationEventPublisher.class));
        ciAutomationService = new CiAutomationService(
                transactionManager,
                changeSetRepository,
                sandboxExecutionRepository,
                sandboxExecutionService,
                publishService,
                lazyProvider(pollerRef),
                activityPersistenceService,
                properties);
        poller = new PrStatusPoller(refresher, properties, ciAutomationService);
        pollerRef.set(poller);
    }

    private static ObjectProvider<PrStatusPoller> lazyProvider(AtomicReference<PrStatusPoller> ref) {
        return new ObjectProvider<>() {
            @Override
            public @NonNull PrStatusPoller getObject() {
                return ref.get();
            }

            @Override
            public @NonNull PrStatusPoller getObject(Object @NonNull ... args) {
                return ref.get();
            }

            @Override
            public PrStatusPoller getIfAvailable() {
                return ref.get();
            }

            @Override
            public PrStatusPoller getIfUnique() {
                return ref.get();
            }
        };
    }

    private static PullRequestActivityItem check(String id, PullRequestActivityItem.State state) {
        return new PullRequestActivityItem(
                id,
                "ci",
                Instant.parse("2026-12-08T10:00:00Z"),
                Instant.parse("2026-12-08T10:00:00Z"),
                state,
                "build",
                "https://ci/1",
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

    private static PublishCapabilitiesDto capabilities(String digest) {
        return new PublishCapabilitiesDto(
                true,
                RepositoryType.GITHUB,
                "main",
                new PublishCapabilitiesDto.PublishStatsDto(1, 0, 0, 1, 0, true, "summary"),
                "feat: auto ci",
                "body",
                "feat",
                false,
                false,
                null,
                List.of(),
                List.of(),
                false,
                null,
                PublishCapabilitiesDto.RebaseVerdict.NOT_NEEDED,
                List.of(),
                true,
                0,
                1,
                false,
                new PublishCapabilitiesDto.ChangeSetSummaryDto(1, 0, List.of(), "cs-digest"),
                PublishCapabilitiesDto.TargetDto.updatePr(42L, "feat"),
                digest);
    }

    @Test
    void failingChecksSteerTheAgentThenTheSettledTurnRepublishesAndPassingChecksEndTheLoop() {
        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(false)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.FAILURE)));
        when(publishService.getPublishCapabilities(USER_ID, CHAT_ID, EXECUTION_ID))
                .thenReturn(capabilities("digest-1"));
        when(publishService.publishPullRequest(eq(USER_ID), eq(CHAT_ID), eq(EXECUTION_ID), any()))
                .thenReturn(new PullRequestResultDto(42L, "url", "feat", "main"));

        poller.refresh(CHANGE_SET_ID);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(sandboxExecutionService).steerOrWakeExecution(eq(EXECUTION_ID), promptCaptor.capture());
        assertThat(promptCaptor.getValue())
                .contains("sandbox-pr-investigation")
                .contains("Auto publish is on for this topic");
        verify(publishService, never()).publishPullRequest(any(), any(), any(), any());

        ciAutomationService.handleTurnSettled(EXECUTION_ID);

        ArgumentCaptor<PublishPrRequestDto> requestCaptor = ArgumentCaptor.forClass(PublishPrRequestDto.class);
        verify(publishService).publishPullRequest(eq(USER_ID), eq(CHAT_ID), eq(EXECUTION_ID), requestCaptor.capture());
        assertThat(requestCaptor.getValue().branchName()).isEqualTo("feat");
        assertThat(requestCaptor.getValue().digest()).isEqualTo("digest-1");
        verify(changeSetRepository, times(1)).incrementCiAutoSteerCountIfBelow(CHANGE_SET_ID, 3);

        // The post-publish refresh observes the same still-failing head, and the guarded transition
        // keeps that episode latched, so one failure episode steers exactly once.
        verify(sandboxExecutionService, times(1)).steerOrWakeExecution(eq(EXECUTION_ID), promptCaptor.capture());
        assertThat(promptCaptor.getValue()).contains("Auto publish is on for this topic");

        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(false)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.SUCCESS)));

        poller.refresh(CHANGE_SET_ID);

        assertThat(changeSet.getPrChecksState()).isEqualTo(PrChecksState.PASSED);
        verify(sandboxExecutionService, times(1)).steerOrWakeExecution(any(), anyString());
    }

    @Test
    void aRearmedFailureEpisodeSteersAgainAndConsumesAnotherAttempt() {
        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(false)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.FAILURE)));

        poller.refresh(CHANGE_SET_ID);
        verify(sandboxExecutionService, times(1)).steerOrWakeExecution(any(), anyString());

        // Checks went back to PENDING, so the next failure is a new episode and may steer again,
        // bounded by the same attempt cap.
        changeSet.setPrChecksState(PrChecksState.PENDING);
        poller.refresh(CHANGE_SET_ID);

        verify(sandboxExecutionService, times(2)).steerOrWakeExecution(any(), anyString());
        verify(changeSetRepository, times(2)).incrementCiAutoSteerCountIfBelow(CHANGE_SET_ID, 3);
    }

    @Test
    void offModeSteersNothingAndNeverPublishes() {
        chat.setAutoSteerCiFailures(false);
        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(true)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.FAILURE)));

        poller.refresh(CHANGE_SET_ID);
        ciAutomationService.handleTurnSettled(EXECUTION_ID);

        verify(sandboxExecutionService, never()).steerOrWakeExecution(any(), anyString());
        verify(publishService, never()).getPublishCapabilities(any(), any(), any());
        verify(publishService, never()).publishPullRequest(any(), any(), any(), any());
        verify(activityPersistenceService)
                .recordExecutionWarning(
                        eq(EXECUTION_ID), org.mockito.ArgumentMatchers.contains("CI checks failed"), eq(null));
    }

    @Test
    void attemptCapStopsFurtherSteering() {
        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(false)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.FAILURE)));
        when(changeSetRepository.incrementCiAutoSteerCountIfBelow(CHANGE_SET_ID, 3))
                .thenReturn(0);

        poller.refresh(CHANGE_SET_ID);

        verify(sandboxExecutionService, never()).steerOrWakeExecution(any(), anyString());
        verify(activityPersistenceService)
                .recordExecutionWarning(
                        eq(EXECUTION_ID),
                        org.mockito.ArgumentMatchers.contains("automatic steering limit of 3 attempts"),
                        eq(null));
        verify(publishService, never()).publishPullRequest(any(), any(), any(), any());
    }

    @Test
    void pollerAndSettleFiringTogetherPublishOnce() {
        when(repoProvider.listPullRequestActivity(any(Repository.class), eq(auth), eq(42L), eq(HEAD_SHA), eq(false)))
                .thenReturn(List.of(check("check:1", PullRequestActivityItem.State.PENDING)));
        when(publishService.getPublishCapabilities(USER_ID, CHAT_ID, EXECUTION_ID))
                .thenReturn(capabilities("digest-1"));

        ciAutomationService.handleTurnSettled(EXECUTION_ID);
        poller.refresh(CHANGE_SET_ID);

        verify(publishService, times(1)).publishPullRequest(eq(USER_ID), eq(CHAT_ID), eq(EXECUTION_ID), any());
        verify(sandboxExecutionService, never()).steerOrWakeExecution(any(), anyString());
        assertThat(changeSet.getPrChecksState()).isEqualTo(PrChecksState.PENDING);
        // The post-publish refresh observes checks right away instead of waiting for the next tick.
        verify(repoProvider, times(2)).listPullRequestActivity(any(), any(), eq(42L), any(), anyBoolean());
    }
}
