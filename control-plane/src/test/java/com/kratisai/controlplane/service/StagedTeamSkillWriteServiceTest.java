package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResolverKind;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.SkillWriteStaged;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.testsupport.ResourcelessTransactionManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class StagedTeamSkillWriteServiceTest {

    private static final UUID TEAM_ID = UUID.randomUUID();
    private static final UUID EXECUTION_ID = UUID.randomUUID();
    private static final UUID ENVIRONMENT_ID = UUID.randomUUID();
    private static final String ACTION_ID = "skill-write-1";
    private static final byte[] ARCHIVE = "fake-skill-archive".getBytes(StandardCharsets.UTF_8);
    private static final String ARCHIVE_SHA256 = sha256Hex(ARCHIVE);
    private static final String STAGED_PATH = "/kratis/skill_pending/" + ACTION_ID + ".tar.gz";

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private SandboxExecutionRepository executionRepository;

    @Mock
    private ExecutionActivityPersistenceService activityPersistenceService;

    @Mock
    private EnvironmentRpcClient environmentRpcClient;

    @Mock
    private TeamSkillService teamSkillService;

    @Mock
    private SandboxExecutionService sandboxExecutionService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private Executor dispatchExecutor;

    private StagedTeamSkillWriteService service;

    @BeforeEach
    void setUp() {
        service = new StagedTeamSkillWriteService(
                activityRepository,
                executionRepository,
                activityPersistenceService,
                environmentRpcClient,
                teamSkillService,
                sandboxExecutionService,
                eventPublisher,
                new ResourcelessTransactionManager(),
                dispatchExecutor);
        lenient()
                .when(executionRepository.findEnvironmentIdByExecutionId(EXECUTION_ID))
                .thenReturn(Optional.of(ENVIRONMENT_ID));
    }

    @Test
    void decisionIsConsumedOffTheCommittingThread() throws Exception {
        stubStagedWrite(HitlResponse.APPROVED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));
        when(teamSkillService.writeSkillFromSandbox(TEAM_ID, ARCHIVE))
                .thenReturn(new TeamSkillWriteResult(TeamSkillWriteResult.Status.CREATED, "lint", ARCHIVE_SHA256));
        when(activityPersistenceService.recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        anyString(),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.COMPLETED),
                        any(ActivityDetail.class)))
                .thenReturn(publishRow());

        service.onStagedSkillWriteDecided(
                new SandboxExecutionStagedSkillWriteDecidedEvent(TEAM_ID, EXECUTION_ID, ACTION_ID));

        ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
        verify(dispatchExecutor).execute(work.capture());
        // The connector round trip must not run on the committing thread.
        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
        verify(environmentRpcClient, never()).request(any(), anyReadFileBytes(), anyLong(), any(TimeUnit.class));

        work.getValue().run();

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS));
        verify(teamSkillService).writeSkillFromSandbox(TEAM_ID, ARCHIVE);
    }

    @Test
    void approvedArchiveIsReadVerifiedPersistedAndSteered() throws Exception {
        stubStagedWrite(HitlResponse.APPROVED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));
        when(teamSkillService.writeSkillFromSandbox(TEAM_ID, ARCHIVE))
                .thenReturn(new TeamSkillWriteResult(TeamSkillWriteResult.Status.CREATED, "lint", ARCHIVE_SHA256));
        SandboxExecutionActivity publishRow = publishRow();
        when(activityPersistenceService.recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        anyString(),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.COMPLETED),
                        any(ActivityDetail.class)))
                .thenReturn(publishRow);

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        ArgumentCaptor<EnvironmentRpcPayload.ReadFileBytes> read =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.ReadFileBytes.class);
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), read.capture(), eq(15L), eq(TimeUnit.SECONDS));
        assertThat(read.getValue().path()).isEqualTo(STAGED_PATH);
        assertThat(read.getValue().deleteAfterRead()).isTrue();
        verify(teamSkillService).writeSkillFromSandbox(TEAM_ID, ARCHIVE);
        ArgumentCaptor<SandboxExecutionActivityEvent> published =
                ArgumentCaptor.forClass(SandboxExecutionActivityEvent.class);
        verify(eventPublisher).publishEvent(published.capture());
        assertThat(published.getValue().activityType()).isEqualTo(ActivityType.PUBLISH);
        assertThat(published.getValue().status()).isEqualTo(ActivityStatus.COMPLETED);
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), contains("lint"));
    }

    @Test
    void approvedArchiveWithTamperedBytesRecordsFailureAndDoesNotPersist() throws Exception {
        stubStagedWrite(HitlResponse.APPROVED, HitlResolverKind.USER, "0".repeat(64), ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));
        when(activityPersistenceService.recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        anyString(),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.FAILED),
                        any(ActivityDetail.class)))
                .thenReturn(publishRow());

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
        verify(activityPersistenceService)
                .recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        contains("integrity check"),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.FAILED),
                        any(ActivityDetail.class));
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), contains("could not be saved"));
    }

    @Test
    void approvedArchiveThatCannotBeReadIsDrainedAndReported() throws Exception {
        stubStagedWrite(HitlResponse.APPROVED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(
                        -32000, "Environment WebSocket session is not connected"));
        when(activityPersistenceService.recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        anyString(),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.FAILED),
                        any(ActivityDetail.class)))
                .thenReturn(publishRow());

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
        // The failed read must not leave the staged archive behind.
        verify(environmentRpcClient, times(2))
                .request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS));
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), contains("could not be saved"));
    }

    @Test
    void declinedArchiveIsDrainedNotPersistedAndSteered() throws Exception {
        stubStagedWrite(HitlResponse.DECLINED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        ArgumentCaptor<EnvironmentRpcPayload.ReadFileBytes> read =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.ReadFileBytes.class);
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), read.capture(), eq(15L), eq(TimeUnit.SECONDS));
        assertThat(read.getValue().deleteAfterRead()).isTrue();
        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
        verify(activityPersistenceService, never())
                .recordActivity(any(), eq(ActivityType.PUBLISH), anyString(), anyString(), any(), any());
        ArgumentCaptor<String> steering = ArgumentCaptor.forClass(String.class);
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), steering.capture());
        assertThat(steering.getValue()).contains("The user declined").contains("do not attempt this write again");
    }

    @Test
    void ruleDeclineIsNotReportedAsAUserDecline() throws Exception {
        stubStagedWrite(HitlResponse.DECLINED, HitlResolverKind.RULE, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        ArgumentCaptor<String> steering = ArgumentCaptor.forClass(String.class);
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), steering.capture());
        assertThat(steering.getValue()).contains("approval rules declined").doesNotContain("The user declined");
    }

    @Test
    void timedOutApprovalIsDrainedWithoutASecondSteeringTurn() throws Exception {
        stubStagedWrite(HitlResponse.CANCELLED, HitlResolverKind.TIMEOUT, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        // PendingHitlTimeoutService already steers the timeout; the archive is still drained.
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), anyReadFileBytes(), eq(15L), eq(TimeUnit.SECONDS));
        verify(sandboxExecutionService, never()).dispatchSystemSteering(any(), anyString());
    }

    @Test
    void cancelledApprovalIsDrainedAndAlignedWithTimeoutGuidance() throws Exception {
        stubStagedWrite(HitlResponse.CANCELLED, HitlResolverKind.SYSTEM, ARCHIVE_SHA256, ARCHIVE.length);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), anyReadFileBytes(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(readResult(ARCHIVE));

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), anyReadFileBytes(), eq(15L), eq(TimeUnit.SECONDS));
        ArgumentCaptor<String> steering = ArgumentCaptor.forClass(String.class);
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), steering.capture());
        assertThat(steering.getValue())
                .contains("cancelled before a decision was made")
                .contains("not a rejection of the skill itself")
                .contains("continue the task without performing that action")
                .doesNotContain("request approval again");
    }

    @Test
    void missingActivityIsIgnored() {
        when(activityRepository.findByExecutionIdAndActionId(EXECUTION_ID, ACTION_ID))
                .thenReturn(Optional.empty());

        assertThatCode(() -> service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID)).doesNotThrowAnyException();

        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
    }

    @Test
    void approvalWithoutStagedWriteIsIgnored() throws Exception {
        SandboxExecutionActivity activity = new SandboxExecutionActivity(
                EXECUTION_ID, 1, ACTION_ID, ActivityType.COMMAND, ActivityStatus.COMPLETED, "Approve", null);
        ActivityHitl hitl = new ActivityHitl(
                HitlKind.APPROVAL,
                HitlState.RESOLVED,
                "Approve command",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                HitlResponse.APPROVED,
                null,
                null,
                null,
                null);
        when(activityRepository.findByExecutionIdAndActionId(EXECUTION_ID, ACTION_ID))
                .thenReturn(Optional.of(activity));
        when(activityPersistenceService.detailOrNull(activity))
                .thenReturn(ActivityDetail.empty().withHitl(hitl));

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(environmentRpcClient, never()).request(any(), anyReadFileBytes(), anyLong(), any(TimeUnit.class));
        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
    }

    @Test
    void environmentGoneRecordsFailureAndSteers() {
        stubStagedWrite(HitlResponse.APPROVED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(executionRepository.findEnvironmentIdByExecutionId(EXECUTION_ID)).thenReturn(Optional.empty());
        when(activityPersistenceService.recordActivity(
                        eq(EXECUTION_ID),
                        eq(ActivityType.PUBLISH),
                        anyString(),
                        eq("team-skill:lint"),
                        eq(ActivityStatus.FAILED),
                        any(ActivityDetail.class)))
                .thenReturn(publishRow());

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(teamSkillService, never()).writeSkillFromSandbox(any(), any());
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), contains("could not be saved"));
    }

    @Test
    void declinedApprovalWithGoneEnvironmentUsesDeclineGuidance() throws Exception {
        stubStagedWrite(HitlResponse.DECLINED, HitlResolverKind.USER, ARCHIVE_SHA256, ARCHIVE.length);
        when(executionRepository.findEnvironmentIdByExecutionId(EXECUTION_ID)).thenReturn(Optional.empty());

        service.consume(TEAM_ID, EXECUTION_ID, ACTION_ID);

        verify(activityPersistenceService, never())
                .recordActivity(any(), any(), anyString(), anyString(), any(), any());
        verify(environmentRpcClient, never()).request(any(), anyReadFileBytes(), anyLong(), any(TimeUnit.class));
        ArgumentCaptor<String> steering = ArgumentCaptor.forClass(String.class);
        verify(sandboxExecutionService).dispatchSystemSteering(eq(EXECUTION_ID), steering.capture());
        assertThat(steering.getValue())
                .contains("The user declined")
                .doesNotContain("approved")
                .doesNotContain("could not be saved");
    }

    @Test
    void consumptionFailureDoesNotEscapeTheDispatchedTask() {
        when(activityRepository.findByExecutionIdAndActionId(EXECUTION_ID, ACTION_ID))
                .thenThrow(new IllegalStateException("database unavailable"));

        service.onStagedSkillWriteDecided(
                new SandboxExecutionStagedSkillWriteDecidedEvent(TEAM_ID, EXECUTION_ID, ACTION_ID));

        ArgumentCaptor<Runnable> work = ArgumentCaptor.forClass(Runnable.class);
        verify(dispatchExecutor).execute(work.capture());
        assertThatCode(work.getValue()::run).doesNotThrowAnyException();
    }

    private void stubStagedWrite(HitlResponse response, HitlResolverKind resolverKind, String sha256, long sizeBytes) {
        SandboxExecutionActivity activity = new SandboxExecutionActivity(
                EXECUTION_ID, 1, ACTION_ID, ActivityType.COMMAND, ActivityStatus.PENDING, "Approve", null);
        SkillWriteStaged staged = new SkillWriteStaged(STAGED_PATH, sha256, sizeBytes, "lint", "Lint commit subjects");
        ActivityHitl hitl = new ActivityHitl(
                HitlKind.APPROVAL,
                HitlState.RESOLVED,
                "Approve team skill write",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                response,
                null,
                null,
                new HitlResolver(resolverKind, null, null),
                staged);
        ActivityDetail detail = ActivityDetail.empty().withHitl(hitl);
        when(activityRepository.findByExecutionIdAndActionId(EXECUTION_ID, ACTION_ID))
                .thenReturn(Optional.of(activity));
        when(activityPersistenceService.detailOrNull(activity)).thenReturn(detail);
    }

    private SandboxExecutionActivity publishRow() {
        return new SandboxExecutionActivity(
                EXECUTION_ID, 2, "team-skill:lint", ActivityType.PUBLISH, ActivityStatus.COMPLETED, "published", null);
    }

    private EnvironmentConnectorResult.ReadFileBytes readResult(byte[] bytes) {
        return new EnvironmentConnectorResult.ReadFileBytes(
                STAGED_PATH, bytes.length, "base64", Base64.getEncoder().encodeToString(bytes));
    }

    private static EnvironmentRpcPayload.ReadFileBytes anyReadFileBytes() {
        return any(EnvironmentRpcPayload.ReadFileBytes.class);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
