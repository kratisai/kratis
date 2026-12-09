package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.EnvironmentProvider;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionEnvironmentType;
import com.kratisai.controlplane.model.ExecutionProviderType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EnvironmentLifecycleServiceTest {

    private static final UUID ENV_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TEAM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant LONG_AGO = Instant.now().minus(Duration.ofDays(1));

    @Mock
    private ExecutionEnvironmentRepository environmentRepository;

    @Mock
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Mock
    private ExecutionEnvironmentService executionEnvironmentService;

    @Mock
    private ExecutionLifecycleService executionLifecycleService;

    @Mock
    private SandboxProvider sandboxProvider;

    private SandboxProperties sandboxProperties;

    private EnvironmentLifecycleService lifecycleService;

    @BeforeEach
    void setUp() {
        sandboxProperties = new SandboxProperties();
        sandboxProperties.getLifecycle().setStartupGrace(Duration.ZERO);
        sandboxProperties.getLifecycle().setSettleWindow(Duration.ZERO);
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ZERO);
        sandboxProperties.getLifecycle().setIdleTimeout(Duration.ofMinutes(20));
        sandboxProperties.getLifecycle().setRetentionPeriod(Duration.ofDays(30));
        lifecycleService = newService();

        lenient().when(environmentRepository.findByTypeAndStatus(any(), any())).thenReturn(List.of());
        lenient().when(environmentRepository.findExpiredSleeping(any())).thenReturn(List.of());
        lenient()
                .when(environmentRepository.findByTypeAndStatusIn(any(), any()))
                .thenReturn(List.of());
        lenient()
                .when(sandboxExecutionRepository.findByStatusInAndEnvironment_StatusIn(any(), any()))
                .thenReturn(List.of());
        lenient().when(sandboxProvider.listActiveEnvIds()).thenReturn(Set.of());
        lenient().when(sandboxProvider.listRetainedEnvIds()).thenReturn(Set.of());
        lenient().when(sandboxProvider.getProviderType()).thenReturn(ExecutionProviderType.DOCKER);
    }

    private EnvironmentLifecycleService newService() {
        return new EnvironmentLifecycleService(
                environmentRepository,
                sandboxExecutionRepository,
                executionEnvironmentService,
                executionLifecycleService,
                List.of(sandboxProvider),
                sandboxProperties);
    }

    private ExecutionEnvironment sandbox(EnvironmentStatus status) {
        Team team = new Team();
        team.setId(TEAM_ID);

        EnvironmentProvider provider = new EnvironmentProvider();
        provider.setId(UUID.fromString("55555555-5555-5555-5555-555555555555"));
        provider.setTeam(team);
        provider.setName("Test Provider");

        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(ENV_ID);
        env.setTeam(team);
        env.setName("Sandbox");
        env.setType(ExecutionEnvironmentType.SANDBOX);
        env.setStatus(status);
        env.setProvider(provider);
        env.setLastActivityAt(LONG_AGO);
        return env;
    }

    private void givenEnvironments(EnvironmentStatus status, ExecutionEnvironment... envs) {
        when(environmentRepository.findByTypeAndStatus(ExecutionEnvironmentType.SANDBOX, status))
                .thenReturn(List.of(envs));
    }

    @Test
    void sweep_doesNothingDuringSettleWindow() {
        sandboxProperties.getLifecycle().setSettleWindow(Duration.ofHours(1));
        lifecycleService = newService();
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(LONG_AGO);
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
        verify(sandboxProvider, never()).listActiveEnvIds();
    }

    @Test
    void sweep_suspendsEnvironmentIdleLongerThanTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void suspend_skipsEnvironmentWithActivePreview() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        env.setPreviewActiveUntil(Instant.now().plus(Duration.ofHours(1)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
        assertThat(env.getLastActivityAt()).isBefore(Instant.now().minus(Duration.ofHours(1)));
    }

    @Test
    void suspend_proceedsWhenPreviewExpired() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        Instant inactiveSince = Instant.now().minus(Duration.ofHours(2));
        env.setLastActivityAt(inactiveSince);
        env.setPreviewActiveUntil(Instant.now().minus(Duration.ofMinutes(1)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
        assertThat(env.getLastActivityAt()).isEqualTo(inactiveSince);
    }

    @Test
    void sweep_suspendsEvenWhenHeartbeatIsStale() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        env.setLastHeartbeat(LONG_AGO);
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void sweep_neverSuspendsEnvironmentWithRunningExecution() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasRunningExecutions(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_neverSuspendsEnvironmentWithPendingHitl() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasPendingHitl(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_sleepsIdleEnvironmentOncePendingHitlClears() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasPendingHitl(ENV_ID)).thenReturn(false);

        lifecycleService.sweep();

        verify(executionLifecycleService).hasPendingHitl(ENV_ID);
        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void sweep_pendingHitlDoesNotBlockLostRuntimeHandling() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(executionLifecycleService.hasPendingHitl(ENV_ID)).thenReturn(true);
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(false);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).suspendAfterLostRuntime(env);
    }

    @Test
    void sweep_skipsEnvironmentIdleForLessThanTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(1)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_recentUserActivityDelaysSuspensionPastIdleTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        // Connected long ago, but the user viewed a diff moments ago: the activity clock,
        // not the connect time, decides idle suspension.
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_suspendsWhenNoActivitySinceIdleTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(21)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void sweepPendingCiChecksHoldSleepPastIdleTimeoutUpToCiGraceHold() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(21)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasActiveCiOrReviewChecks(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweepPendingCiChecksStillSuspendAfterIdleTimeoutPlusCiGraceHold() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(41)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasActiveCiOrReviewChecks(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void sweepSettledCiChecksSuspendAfterNormalIdleTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(21)));
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(executionLifecycleService.hasActiveCiOrReviewChecks(ENV_ID)).thenReturn(false);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(env);
    }

    @Test
    void sweep_expiresSnapshotsPastRetention() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findExpiredSleeping(any())).thenReturn(List.of(env));

        lifecycleService.sweep();

        verify(executionEnvironmentService).expireEnvironment(env);
    }

    @Test
    void sweep_rule_sleepingWithRuntimeLeftoverIsTerminatedByProvider() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.listActiveEnvIds()).thenReturn(Set.of(ENV_ID));

        lifecycleService.sweep();

        verify(sandboxProvider).terminateSandbox(ENV_ID);
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_rule_sleepingWithSuspendedStateOnlyIsHealthy() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.listRetainedEnvIds()).thenReturn(Set.of(ENV_ID));

        lifecycleService.sweep();

        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_rule_sleepingWithNothingIsMarkedTerminated() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));

        lifecycleService.sweep();

        verify(executionEnvironmentService).reconcilePurgedEnvironment(env);
    }

    @Test
    void sweep_rule_connectedRowWithRuntimeIsHealthy() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(environmentRepository.findById(ENV_ID)).thenReturn(Optional.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_lostRuntime_connectedRowWithoutRunnerButSnapshotGoesSleeping() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(false);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).suspendAfterLostRuntime(env);
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_rule_connectedRowWithNothingIsMarkedTerminatedAfterAWindow() throws Exception {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        givenEnvironments(EnvironmentStatus.CONNECTED, env);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(false);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(false);
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMillis(1));
        lifecycleService = newService();

        // First sweep: nothing to preserve, but the row gets one reconnect window before
        // purge, so a listing race or a vanished-and-returned container is not destructive.
        lifecycleService.sweep();
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());

        // Sleep guarantees the 1ms window has really elapsed for the confirming sweep.
        Thread.sleep(5);
        lifecycleService.sweep();

        verify(executionEnvironmentService).reconcilePurgedEnvironment(env);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(sandboxProvider, atLeastOnce()).captureSidecarLogs(ENV_ID);
    }

    @Test
    void sweep_rule_failedListingSkipsTheRow() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.SLEEPING);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.listRetainedEnvIds()).thenThrow(new IllegalStateException("docker down"));
        when(sandboxProvider.listActiveEnvIds()).thenThrow(new IllegalStateException("docker down"));

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
        verify(sandboxProvider, never()).terminateSandbox(any());
    }

    @Test
    void sweep_rule_rowInsideStartupGraceIsSkipped() {
        sandboxProperties.getLifecycle().setStartupGrace(Duration.ofHours(1));
        lifecycleService = newService();
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        env.setLastActivityAt(Instant.now());
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
        verify(sandboxProvider, never()).terminateSandbox(any());
    }

    @Test
    void sweep_rule_terminatedRowWithResourcesIsDestroyed() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.TERMINATED);
        when(environmentRepository.findById(ENV_ID)).thenReturn(Optional.of(env));
        when(sandboxProvider.listActiveEnvIds()).thenReturn(Set.of(ENV_ID));

        lifecycleService.sweep();

        verify(sandboxProvider).terminateSandbox(ENV_ID);
    }

    @Test
    void sweep_lostRuntime_connectedWithSnapshotGoesSleeping() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(false);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).suspendAfterLostRuntime(env);
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_lostRuntime_connectedWithLiveRunnerGoesSleepingPastReconnectWindow() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        // Container is still up, but no heartbeat for one full reconnect window: the connector
        // is wedged. Quiet for 10 minutes is not yet idle (20m), so this is the lost-runtime rule.
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(10)));
        env.setLastHeartbeat(Instant.now().minus(Duration.ofMinutes(6)));
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMinutes(5));
        lifecycleService = newService();
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(true);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).suspendAfterLostRuntime(env);
        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_lostRuntime_connectedAliveInsideReconnectWindowIsLeftAlone() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(10)));
        env.setLastHeartbeat(Instant.now().minus(Duration.ofMinutes(1)));
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMinutes(5));
        lifecycleService = newService();
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider, never()).suspend(any());
        verify(sandboxProvider, never()).captureSidecarLogs(any());
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService, never()).suspendAfterLostRuntime(any());
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
        verify(executionEnvironmentService, never()).sleepEnvironmentInternal(any());
    }

    @Test
    void sweep_rule_dockerFailureSkipsTheConnectedRow() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenThrow(new IllegalStateException("docker down"));

        lifecycleService.sweep();

        verify(sandboxProvider, never()).suspend(any());
        verify(sandboxProvider, never()).captureSidecarLogs(any());
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService, never()).suspendAfterLostRuntime(any());
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_lostRuntime_connectedWithLiveRunnerIsLeftAlone() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.CONNECTED);
        when(environmentRepository.findByTypeAndStatusIn(any(), any())).thenReturn(List.of(env));
        when(sandboxProvider.isSandboxRunning(ENV_ID)).thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
    }

    @Test
    void sweep_oneFailingRowDoesNotStopTheOthers() {
        ExecutionEnvironment failing = sandbox(EnvironmentStatus.CONNECTED);
        failing.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        ExecutionEnvironment healthy = sandbox(EnvironmentStatus.CONNECTED);
        healthy.setId(UUID.fromString("99999999-9999-9999-9999-999999999999"));
        healthy.setLastActivityAt(Instant.now().minus(Duration.ofHours(2)));
        givenEnvironments(EnvironmentStatus.CONNECTED, failing, healthy);
        doThrow(new IllegalStateException("boom"))
                .when(executionEnvironmentService)
                .sleepEnvironmentInternal(failing);

        lifecycleService.sweep();

        verify(executionEnvironmentService).sleepEnvironmentInternal(healthy);
    }

    @Test
    void sweep_rule_terminatedRowWithoutResourcesIsLeftAlone() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.TERMINATED);
        when(environmentRepository.findById(ENV_ID)).thenReturn(Optional.of(env));

        lifecycleService.sweep();

        verify(sandboxProvider, never()).destroy(any());
    }

    @Test
    void sweep_rollsStuckResumeBackToSleeping() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);
        when(executionEnvironmentService.rollbackFailedResumeIfStillPending(ENV_ID, LONG_AGO))
                .thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).rollbackFailedResumeIfStillPending(ENV_ID, LONG_AGO);
        verify(executionEnvironmentService, never()).rollbackFailedResume(any());
    }

    @Test
    void sweep_reapsPendingEnvironmentWithLiveRuntimePastConnectTimeout() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        // The "live runtime" case: suspend commits it, so the failed resume rolls back to
        // SLEEPING with the snapshot retained, not to TERMINATED.
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);
        when(executionEnvironmentService.rollbackFailedResumeIfStillPending(ENV_ID, LONG_AGO))
                .thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider, never()).isSandboxRunning(ENV_ID);
        verify(sandboxProvider).captureSidecarLogs(ENV_ID);
        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).rollbackFailedResumeIfStillPending(ENV_ID, LONG_AGO);
    }

    @Test
    void sweep_reapsPendingEnvironmentWithoutSnapshotAsTerminated() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(false);
        when(executionEnvironmentService.reconcilePurgedEnvironmentIfStillPending(ENV_ID, LONG_AGO))
                .thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).suspend(ENV_ID);
        verify(sandboxProvider, never()).terminateSandbox(any());
        verify(executionEnvironmentService).reconcilePurgedEnvironmentIfStillPending(ENV_ID, LONG_AGO);
        verify(executionEnvironmentService, never()).rollbackFailedResume(any());
    }

    @Test
    void sweep_keepsRowWhenConnectorRegisteredDuringStuckReap() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(false);
        when(executionEnvironmentService.reconcilePurgedEnvironmentIfStillPending(ENV_ID, LONG_AGO))
                .thenReturn(false);

        lifecycleService.sweep();

        verify(executionEnvironmentService, never()).reconcilePurgedEnvironment(any());
        verify(executionEnvironmentService, never()).rollbackFailedResume(any());
    }

    @Test
    void sweep_pendingConnectHeartbeatingInsideProvisioningCeilingIsLeftAlone() {
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMinutes(5));
        lifecycleService = newService();
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        env.setLastActivityAt(Instant.now().minus(Duration.ofMinutes(8)));
        env.setLastHeartbeat(Instant.now().minus(Duration.ofSeconds(10)));
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);

        lifecycleService.sweep();

        verify(sandboxProvider, never()).suspend(any());
        verify(executionEnvironmentService, never()).rollbackFailedResumeIfStillPending(any(), any());
    }

    @Test
    void sweep_pendingConnectWithStaleHeartbeatPastConnectTimeoutIsReaped() {
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMinutes(5));
        lifecycleService = newService();
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        Instant entry = Instant.now().minus(Duration.ofMinutes(8));
        env.setLastActivityAt(entry);
        env.setLastHeartbeat(Instant.now().minus(Duration.ofMinutes(6)));
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);
        when(executionEnvironmentService.rollbackFailedResumeIfStillPending(ENV_ID, entry))
                .thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).suspend(ENV_ID);
        verify(executionEnvironmentService).rollbackFailedResumeIfStillPending(ENV_ID, entry);
    }

    @Test
    void sweep_pendingConnectHeartbeatingPastProvisioningCeilingIsReaped() {
        sandboxProperties.getLifecycle().setConnectTimeout(Duration.ofMinutes(5));
        lifecycleService = newService();
        ExecutionEnvironment env = sandbox(EnvironmentStatus.PENDING_CONNECT);
        Instant entry = Instant.now().minus(Duration.ofMinutes(16));
        env.setLastActivityAt(entry);
        env.setLastHeartbeat(Instant.now().minus(Duration.ofSeconds(10)));
        givenEnvironments(EnvironmentStatus.PENDING_CONNECT, env);
        when(sandboxProvider.suspend(ENV_ID)).thenReturn(true);
        when(executionEnvironmentService.rollbackFailedResumeIfStillPending(ENV_ID, entry))
                .thenReturn(true);

        lifecycleService.sweep();

        verify(sandboxProvider).suspend(ENV_ID);
        verify(executionEnvironmentService).rollbackFailedResumeIfStillPending(ENV_ID, entry);
    }

    @Test
    void sweep_settlesRunningExecutionsOfTerminatedEnvironments() {
        ExecutionEnvironment env = sandbox(EnvironmentStatus.TERMINATED);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(UUID.fromString("77777777-7777-7777-7777-777777777777"));
        execution.setEnvironment(env);
        when(sandboxExecutionRepository.findByStatusInAndEnvironment_StatusIn(
                        any(), eq(List.of(EnvironmentStatus.TERMINATED))))
                .thenReturn(List.of(execution));

        lifecycleService.sweep();

        verify(executionEnvironmentService).settleStrandedExecution(execution.getId());
    }
}
