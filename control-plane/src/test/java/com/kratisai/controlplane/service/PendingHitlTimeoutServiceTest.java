package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlResolverKind;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class PendingHitlTimeoutServiceTest {

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private SandboxExecutionRepository executionRepository;

    @Mock
    private ExecutionActivityPersistenceService activityPersistenceService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private SandboxExecutionService sandboxExecutionService;

    private PendingHitlTimeoutService service;

    @BeforeEach
    void setUp() {
        lenient()
                .when(activityRepository.findByStatusAndUpdatedAtBefore(
                        eq(ActivityStatus.IN_PROGRESS), any(Instant.class)))
                .thenReturn(List.of());
        service = new PendingHitlTimeoutService(
                activityRepository,
                executionRepository,
                activityPersistenceService,
                eventPublisher,
                sandboxExecutionService);
    }

    private SandboxExecutionActivity activity(UUID executionId, String actionId, String description) {
        return new SandboxExecutionActivity(
                executionId, 1, actionId, ActivityType.COMMAND, ActivityStatus.PENDING, description, null);
    }

    private void stubTeam(UUID executionId, UUID teamId) {
        SandboxExecution execution = mock(SandboxExecution.class);
        ChatEntity chat = mock(ChatEntity.class);
        Team team = mock(Team.class);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(execution.getChat()).thenReturn(chat);
        when(chat.getTeam()).thenReturn(team);
        when(team.getId()).thenReturn(teamId);
    }

    private ActivityDetail detail(HitlKind kind, String message) {
        ActivityHitl hitl = new ActivityHitl(
                kind,
                HitlState.AWAITING_HUMAN,
                message,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        return ActivityDetail.empty().withHitl(hitl);
    }

    @Test
    void cleanupExpiredHitl_releasesStaleQuestionResolutionClaim() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity claimed = new SandboxExecutionActivity(
                executionId, 1, "el-1", ActivityType.ELICITATION, ActivityStatus.IN_PROGRESS, "Choose", null);
        claimed.setId(UUID.randomUUID());
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of());
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.IN_PROGRESS), any(Instant.class)))
                .thenReturn(List.of(claimed));
        when(activityPersistenceService.detailOrNull(claimed)).thenReturn(detail(HitlKind.QUESTION, "Choose a target"));
        when(activityRepository.releaseStaleClaim(
                        eq(claimed.getId()),
                        eq(ActivityStatus.IN_PROGRESS),
                        eq(ActivityStatus.PENDING),
                        any(Instant.class),
                        any(Instant.class)))
                .thenReturn(1);

        service.cleanupExpiredHitl();

        var ordered = inOrder(activityRepository);
        ordered.verify(activityRepository)
                .releaseStaleClaim(
                        eq(claimed.getId()),
                        eq(ActivityStatus.IN_PROGRESS),
                        eq(ActivityStatus.PENDING),
                        any(Instant.class),
                        any(Instant.class));
        ordered.verify(activityRepository)
                .findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class));
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void cleanupExpiredHitl_skipsMalformedDetailRowsAndContinuesSweep() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity brokenClaim = new SandboxExecutionActivity(
                executionId, 1, "broken-claim", ActivityType.ELICITATION, ActivityStatus.IN_PROGRESS, "Bad", null);
        brokenClaim.setId(UUID.randomUUID());
        SandboxExecutionActivity brokenPending = activity(executionId, "broken-pending", "Bad");
        SandboxExecutionActivity validPending = activity(executionId, "el-valid", "Choose");

        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.IN_PROGRESS), any(Instant.class)))
                .thenReturn(List.of(brokenClaim));
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(brokenPending, validPending));
        when(activityPersistenceService.detailOrNull(brokenClaim)).thenReturn(null);
        when(activityPersistenceService.detailOrNull(brokenPending)).thenReturn(null);
        when(activityPersistenceService.detailOrNull(validPending)).thenReturn(detail(HitlKind.QUESTION, "Choose"));
        stubTeam(executionId, teamId);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.cleanupExpiredHitl();
            verify(eventPublisher).publishEvent(any(SandboxExecutionHitlResolvedEvent.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cleanupExpiredHitl_leavesInProgressApprovalAlone() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity approved = new SandboxExecutionActivity(
                executionId, 1, "tool-call-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "Run ls", null);
        approved.setId(UUID.randomUUID());
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of());
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.IN_PROGRESS), any(Instant.class)))
                .thenReturn(List.of(approved));
        when(activityPersistenceService.detailOrNull(approved)).thenReturn(detail(HitlKind.APPROVAL, "Run ls"));

        service.cleanupExpiredHitl();

        verify(activityRepository, never()).releaseStaleClaim(any(), any(), any(), any(), any());
    }

    @Test
    void cleanupExpiredHitl_approvalPublishesTimeoutAndDispatchesSteering() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity row = activity(executionId, "tool-call-42", "rm -rf /");
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(row));
        stubTeam(executionId, teamId);
        when(activityPersistenceService.detailOrNull(row))
                .thenReturn(detail(HitlKind.APPROVAL, "Remove build artifacts"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.cleanupExpiredHitl();

            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            SandboxExecutionHitlResolvedEvent event = (SandboxExecutionHitlResolvedEvent) eventCaptor.getValue();
            assertThat(event.result().executionId()).isEqualTo(executionId);
            assertThat(event.result().actionId()).isEqualTo("tool-call-42");
            assertThat(event.result().kind()).isEqualTo(HitlKind.APPROVAL);
            assertThat(event.result().response()).isEqualTo(HitlResponse.CANCELLED);
            assertThat(event.result().resolvedBy().kind()).isEqualTo(HitlResolverKind.TIMEOUT);

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
            verify(sandboxExecutionService).dispatchSystemSteering(eq(executionId), promptCaptor.capture());
            assertThat(promptCaptor.getValue())
                    .contains("no response was received")
                    .contains("not a rejection")
                    .contains("Continue the task");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cleanupExpiredHitl_questionPublishesTimeoutAndDispatchesSteering() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity row = activity(executionId, "el-1", "Choose a target");
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(row));
        stubTeam(executionId, teamId);
        when(activityPersistenceService.detailOrNull(row)).thenReturn(detail(HitlKind.QUESTION, "Choose a target"));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.cleanupExpiredHitl();

            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            SandboxExecutionHitlResolvedEvent event = (SandboxExecutionHitlResolvedEvent) eventCaptor.getValue();
            assertThat(event.result().executionId()).isEqualTo(executionId);
            assertThat(event.result().actionId()).isEqualTo("el-1");
            assertThat(event.result().kind()).isEqualTo(HitlKind.QUESTION);
            assertThat(event.result().response()).isEqualTo(HitlResponse.CANCELLED);
            assertThat(event.result().resolvedBy().kind()).isEqualTo(HitlResolverKind.TIMEOUT);

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(sandboxExecutionService).dispatchSystemSteering(eq(executionId), any(String.class));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void cleanupExpiredHitl_noExpiredEntriesDoesNothing() {
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of());
        service.cleanupExpiredHitl();
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void cleanupExpiredHitl_skipsActivitiesWithoutAwaitingHumanHitl() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity nonHitl = activity(executionId, "tool-1", "ls");
        SandboxExecutionActivity resolvedHitl = activity(executionId, "tool-2", "rm -rf /");
        ActivityHitl resolved = new ActivityHitl(
                HitlKind.APPROVAL,
                HitlState.RESOLVED,
                "msg",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        ActivityDetail resolvedDetail = ActivityDetail.empty().withHitl(resolved);

        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(nonHitl, resolvedHitl));
        when(activityPersistenceService.detailOrNull(nonHitl)).thenReturn(null);
        when(activityPersistenceService.detailOrNull(resolvedHitl)).thenReturn(resolvedDetail);

        service.cleanupExpiredHitl();

        verify(eventPublisher, never()).publishEvent(any());
        verify(executionRepository, never()).findById(any());
    }

    @Test
    void timeoutPrompt_mentionsRequestMessageAndNoResponseGuidance() {
        String prompt = PendingHitlTimeoutService.timeoutPrompt(HitlKind.APPROVAL, "Remove build artifacts");

        assertThat(prompt)
                .contains("approval request")
                .contains("Remove build artifacts")
                .contains("no response was received")
                .contains("not a rejection")
                .contains("Continue the task");
    }

    @Test
    void cleanupExpiredHitl_structuredInBandQuestionSkipsOutOfBandSteering() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity row = activity(executionId, "consult-1", "PR feedback");
        when(activityRepository.findByStatusAndUpdatedAtBefore(eq(ActivityStatus.PENDING), any(Instant.class)))
                .thenReturn(List.of(row));
        stubTeam(executionId, teamId);
        ActivityHitl hitl = new ActivityHitl(
                HitlKind.QUESTION,
                HitlState.AWAITING_HUMAN,
                "PR feedback",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(new HitlQuestion(
                        "q1",
                        "Pick",
                        null,
                        true,
                        List.of(new HitlQuestionOption("custom", "Other", null, QuestionOptionKind.CUSTOM, null)))),
                null,
                null,
                null,
                null,
                null);
        when(activityPersistenceService.detailOrNull(row))
                .thenReturn(ActivityDetail.empty().withHitl(hitl));

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.cleanupExpiredHitl();

            verify(eventPublisher).publishEvent(any(SandboxExecutionHitlResolvedEvent.class));
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(sandboxExecutionService, never()).dispatchSystemSteering(any(), any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void timeoutPrompt_abbreviatesLongRequestMessages() {
        String prompt = PendingHitlTimeoutService.timeoutPrompt(HitlKind.QUESTION, "x".repeat(500));

        assertThat(prompt).contains("question request").contains("…");
        assertThat(prompt).doesNotContain("x".repeat(500));
    }
}
