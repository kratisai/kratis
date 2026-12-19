package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityLocation;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.ApprovalOptionKind;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResolverKind;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.api.wsdto.PermissionOption;
import com.kratisai.controlplane.api.wsdto.PlanEntry;
import com.kratisai.controlplane.api.wsdto.PlanEntryPriority;
import com.kratisai.controlplane.api.wsdto.PlanEntryStatus;
import com.kratisai.controlplane.api.wsdto.SkillWriteStaged;
import com.kratisai.controlplane.api.wsdto.StopReason;
import com.kratisai.controlplane.model.AgentHarness;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionCompleteEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlRequiredEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.testsupport.HarnessCatalogFixture;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class ExecutionActivityPersistenceServiceTest {

    @Mock
    private SandboxExecutionActivityRepository repository;

    @Mock
    private SandboxExecutionRepository executionRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ExecutionActivityPersistenceService service;

    @BeforeAll
    static void loadHarnessCatalog() {
        HarnessCatalogFixture.load();
    }

    @BeforeEach
    void setUp() {
        service =
                new ExecutionActivityPersistenceService(repository, executionRepository, objectMapper, eventPublisher);
    }

    private static SandboxExecutionActivity row(
            UUID executionId,
            long sequence,
            String actionId,
            ActivityType type,
            ActivityStatus status,
            String description) {
        return new SandboxExecutionActivity(executionId, sequence, actionId, type, status, description, null);
    }

    private SandboxExecutionActivity capturedSave() {
        ArgumentCaptor<SandboxExecutionActivity> captor = ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(repository).save(captor.capture());
        return captor.getValue();
    }

    private void assertInsertedRow(
            SandboxExecutionActivity saved,
            UUID executionId,
            long sequence,
            String actionId,
            ActivityType type,
            ActivityStatus status,
            String description) {
        assertThat(saved.getExecutionId()).isEqualTo(executionId);
        assertThat(saved.getSequence()).isEqualTo(sequence);
        assertThat(saved.getActionId()).isEqualTo(actionId);
        assertThat(saved.getActivityType()).isEqualTo(type);
        assertThat(saved.getStatus()).isEqualTo(status);
        assertThat(saved.getDescription()).isEqualTo(description);
    }

    @Test
    void recordTurnComplete_closesQueuedNonHitlPendingToolCallWhileKeepingAwaitingHumanHitl() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity queuedBash =
                row(executionId, 1, "tool-1", ActivityType.COMMAND, ActivityStatus.PENDING, "bash");
        SandboxExecutionActivity awaitingHitl = new SandboxExecutionActivity(
                executionId,
                2,
                "hitl-1",
                ActivityType.COMMAND,
                ActivityStatus.PENDING,
                "Approve bash",
                "{\"hitl\":{\"kind\":\"approval\",\"state\":\"awaiting_human\",\"message\":\"Approve bash\"}}");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(queuedBash, awaitingHitl));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));
        when(repository.nextSequence(executionId)).thenReturn(3L);

        service.recordTurnComplete(executionId, StopReason.END_TURN);

        assertThat(queuedBash.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(awaitingHitl.getStatus()).isEqualTo(ActivityStatus.PENDING);
        verify(repository).saveAll(List.of(queuedBash));
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void recordTurnComplete_closesAndBroadcastsTrailingOpenActivity() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity trailing =
                row(executionId, 1, "msg-1", ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "last response");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(trailing));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));
        when(repository.nextSequence(executionId)).thenReturn(2L);

        service.recordTurnComplete(executionId, StopReason.END_TURN);

        assertThat(trailing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).saveAll(List.of(trailing));
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void recordTurnComplete_publishesActivityCarryingPersistedCreatedAt() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-10-20T17:32:12.672Z");
        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setTeam(team);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.nextSequence(executionId)).thenReturn(1L);
        doAnswer(invocation -> {
                    SandboxExecutionActivity row = invocation.getArgument(0);
                    row.setCreatedAt(createdAt);
                    return row;
                })
                .when(repository)
                .save(any());

        service.recordTurnComplete(executionId, null);

        ArgumentCaptor<SandboxExecutionActivityEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionActivityEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().teamId()).isEqualTo(teamId);
        assertThat(captor.getValue().activityType()).isEqualTo(ActivityType.END_TURN);
        assertThat(captor.getValue().actionId()).isNull();
        assertThat(captor.getValue().createdAt()).isEqualTo(createdAt);
    }

    @Test
    void recordActivity_withoutActionId_insertsStandaloneRows() {
        UUID executionId = UUID.randomUUID();
        when(repository.nextSequence(executionId)).thenReturn(1L, 2L);

        service.recordActivity(executionId, ActivityType.MESSAGE, "first", null, ActivityStatus.IN_PROGRESS, null);
        service.recordActivity(executionId, ActivityType.MESSAGE, "second", " ", ActivityStatus.IN_PROGRESS, null);

        ArgumentCaptor<SandboxExecutionActivity> captor = ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(repository, times(2)).save(captor.capture());
        assertInsertedRow(
                captor.getAllValues().get(0),
                executionId,
                1,
                null,
                ActivityType.MESSAGE,
                ActivityStatus.IN_PROGRESS,
                "first");
        assertInsertedRow(
                captor.getAllValues().get(1),
                executionId,
                2,
                null,
                ActivityType.MESSAGE,
                ActivityStatus.IN_PROGRESS,
                "second");
    }

    @Test
    void recordActivity_messageEmissionReplacesDescription() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "msg-1", ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "Hello ");
        when(repository.findByExecutionIdAndActionId(executionId, "msg-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.MESSAGE, "Hello world", "msg-1", ActivityStatus.IN_PROGRESS, null);

        assertThat(existing.getDescription()).isEqualTo("Hello world");
        verify(repository).save(existing);
        verify(repository, never()).nextSequence(executionId);
    }

    @Test
    void recordActivity_thinkingEmissionReplacesDescription() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "thought-1", ActivityType.THINKING, ActivityStatus.IN_PROGRESS, "part one ");
        when(repository.findByExecutionIdAndActionId(executionId, "thought-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.THINKING, "part one part two", "thought-1", ActivityStatus.IN_PROGRESS, null);

        assertThat(existing.getDescription()).isEqualTo("part one part two");
        verify(repository).save(existing);
    }

    @Test
    void recordActivity_commandUpdatesStatusAndDescriptionInPlace() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "npm run build");
        when(repository.findByExecutionIdAndActionId(executionId, "tc-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.COMMAND, "npm run build", "tc-1", ActivityStatus.COMPLETED, null);

        assertThat(existing.getDescription()).isEqualTo("npm run build");
        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).save(existing);
    }

    @Test
    void recordActivity_researchAndEditedStatusesUpdateInPlace() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity research =
                row(executionId, 1, "r-1", ActivityType.RESEARCH, ActivityStatus.IN_PROGRESS, "search");
        SandboxExecutionActivity edited =
                row(executionId, 2, "e-1", ActivityType.EDITED, ActivityStatus.IN_PROGRESS, "edit");
        when(repository.findByExecutionIdAndActionId(executionId, "r-1")).thenReturn(Optional.of(research));
        when(repository.findByExecutionIdAndActionId(executionId, "e-1")).thenReturn(Optional.of(edited));

        service.recordActivity(executionId, ActivityType.RESEARCH, "search", "r-1", ActivityStatus.FAILED, null);
        service.recordActivity(executionId, ActivityType.EDITED, "edit", "e-1", ActivityStatus.COMPLETED, null);

        assertThat(research.getStatus()).isEqualTo(ActivityStatus.FAILED);
        assertThat(edited.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void recordActivity_transientActivityWithActionIdMergesExistingRow() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing = row(
                executionId, 1, "sleep-1", ActivityType.SLEEP, ActivityStatus.IN_PROGRESS, "Agent has gone to sleep");
        when(repository.findByExecutionIdAndActionId(executionId, "sleep-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.SLEEP, "Agent has gone to sleep", "sleep-1", ActivityStatus.COMPLETED, null);

        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).save(existing);
        verify(repository, never()).nextSequence(executionId);
    }

    @Test
    void recordActivity_withUnknownActionId_insertsNewRow() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tc-1")).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordActivity(executionId, ActivityType.COMMAND, "ls", "tc-1", ActivityStatus.PENDING, null);

        assertInsertedRow(capturedSave(), executionId, 1, "tc-1", ActivityType.COMMAND, ActivityStatus.PENDING, "ls");
    }

    @Test
    void recordActivity_lateToolKindRefinesTypeInPlace_insertsOnce() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "write_file");
        when(repository.findByExecutionIdAndActionId(executionId, "tc-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.EDITED, "write_file", "tc-1", ActivityStatus.IN_PROGRESS, null);

        assertThat(existing.getActivityType()).isEqualTo(ActivityType.EDITED);
        verify(repository).save(existing);
        verify(repository, never()).nextSequence(executionId);
    }

    @Test
    void recordActivity_serializesDetailIntoJsonb() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tc-1")).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);
        ActivityDetail detail = ActivityDetail.forCommand("echo hello");

        service.recordActivity(executionId, ActivityType.COMMAND, "echo hello", "tc-1", ActivityStatus.PENDING, detail);

        SandboxExecutionActivity saved = capturedSave();
        assertInsertedRow(saved, executionId, 1, "tc-1", ActivityType.COMMAND, ActivityStatus.PENDING, "echo hello");
        assertThat(saved.getDetail()).isEqualTo("{\"title\":\"echo hello\"}");
    }

    @Test
    void recordActivity_preservesExistingHitlResolutionOnMerge() throws Exception {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "chmod +x file");
        ActivityHitl existingHitl = new ActivityHitl(
                HitlKind.APPROVAL,
                HitlState.RESOLVED,
                "Approve chmod",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                HitlResponse.APPROVED,
                "allow",
                null,
                new HitlResolver(HitlResolverKind.USER, UUID.randomUUID(), "Alice"),
                null);
        ActivityDetail existingDetail = ActivityDetail.builder()
                .title("chmod +x file")
                .hitl(existingHitl)
                .build();
        existing.setDetail(objectMapper.writeValueAsString(existingDetail));

        when(repository.findByExecutionIdAndActionId(executionId, "tc-1")).thenReturn(Optional.of(existing));

        ActivityDetail incomingDetail = ActivityDetail.builder()
                .output("done")
                .exitCode(0)
                .truncated(false)
                .build();
        service.recordActivity(
                executionId, ActivityType.COMMAND, "chmod +x file", "tc-1", ActivityStatus.COMPLETED, incomingDetail);

        verify(repository).save(existing);
        ActivityDetail mergedDetail = service.detailOf(existing);
        assertThat(mergedDetail).isNotNull();
        assertThat(mergedDetail.hitl()).isNotNull();
        assertThat(mergedDetail.hitl().state()).isEqualTo(HitlState.RESOLVED);
        assertThat(mergedDetail.hitl().response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(mergedDetail.hitl().optionId()).isEqualTo("allow");
        assertThat(mergedDetail.output()).isEqualTo("done");
        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void detailOf_returnsNullForEmptyDetail() {
        SandboxExecutionActivity activity =
                row(UUID.randomUUID(), 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "ls");
        activity.setDetail(null);
        assertThat(service.detailOf(activity)).isNull();

        activity.setDetail("  ");
        assertThat(service.detailOf(activity)).isNull();
    }

    @Test
    void detailOf_deserializesStoredJson() {
        SandboxExecutionActivity activity =
                row(UUID.randomUUID(), 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "ls");
        activity.setDetail("{\"title\":\"echo hello\"}");

        ActivityDetail detail = service.detailOf(activity);

        assertThat(detail.title()).isEqualTo("echo hello");
    }

    @Test
    void recordActivity_planUpdateReplacesDetailInPlace() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "plan", ActivityType.PLAN, ActivityStatus.IN_PROGRESS, "Agent plan updated");
        when(repository.findByExecutionIdAndActionId(executionId, "plan")).thenReturn(Optional.of(existing));
        ActivityDetail detail = ActivityDetail.forPlan(
                List.of(new PlanEntry("Latest task", PlanEntryPriority.MEDIUM, PlanEntryStatus.PENDING)));

        service.recordActivity(
                executionId, ActivityType.PLAN, "Agent plan updated", "plan", ActivityStatus.IN_PROGRESS, detail);

        assertThat(existing.getDescription()).isEqualTo("Agent plan updated");
        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);
        assertThat(existing.getDetail()).contains("Latest task");
        verify(repository).save(existing);
        verify(repository, never()).nextSequence(executionId);
    }

    @Test
    void recordActivity_planUpdateWithNoExistingRow_insertsOnce() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "plan")).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);
        ActivityDetail detail = ActivityDetail.forPlan(
                List.of(new PlanEntry("Setup repo", PlanEntryPriority.HIGH, PlanEntryStatus.IN_PROGRESS)));

        service.recordActivity(
                executionId, ActivityType.PLAN, "Agent plan updated", "plan", ActivityStatus.IN_PROGRESS, detail);

        assertInsertedRow(
                capturedSave(),
                executionId,
                1,
                "plan",
                ActivityType.PLAN,
                ActivityStatus.IN_PROGRESS,
                "Agent plan updated");
    }

    @Test
    void detailOf_deserializesStructuredPlan() {
        SandboxExecutionActivity activity =
                row(UUID.randomUUID(), 1, "plan", ActivityType.PLAN, ActivityStatus.IN_PROGRESS, "Agent plan updated");
        activity.setDetail("{\"plan\":["
                + "{\"content\":\"A\",\"priority\":\"high\",\"status\":\"in_progress\"},"
                + "{\"content\":\"B\",\"priority\":\"medium\",\"status\":\"completed\"}]}");

        ActivityDetail detail = service.detailOf(activity);

        assertThat(detail.plan())
                .containsExactly(
                        new PlanEntry("A", PlanEntryPriority.HIGH, PlanEntryStatus.IN_PROGRESS),
                        new PlanEntry("B", PlanEntryPriority.MEDIUM, PlanEntryStatus.COMPLETED));
    }

    @Test
    void detailOf_invalidJson_throws() {
        SandboxExecutionActivity activity =
                row(UUID.randomUUID(), 1, "tc-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "ls");
        activity.setDetail("not-json");

        assertThatThrownBy(() -> service.detailOf(activity)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void recordActivity_parallelToolCallsBothRemainOpen() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "search-1")).thenReturn(Optional.empty());
        when(repository.findByExecutionIdAndActionId(executionId, "search-2")).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L, 2L);

        service.recordActivity(
                executionId, ActivityType.RESEARCH, "glob", "search-1", ActivityStatus.IN_PROGRESS, null);
        service.recordActivity(
                executionId, ActivityType.RESEARCH, "grep", "search-2", ActivityStatus.IN_PROGRESS, null);

        ArgumentCaptor<SandboxExecutionActivity> captor = ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(repository, times(2)).save(captor.capture());
        assertThat(captor.getAllValues())
                .allSatisfy(saved -> assertThat(saved.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS));
        assertThat(captor.getAllValues().get(0).getActionId()).isEqualTo("search-1");
        assertThat(captor.getAllValues().get(1).getActionId()).isEqualTo("search-2");
        verify(repository, never()).saveAll(any());
    }

    @Test
    void recordActivity_continuationChunkMergesIntoItsRow() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "msg-1", ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "Hello ");
        when(repository.findByExecutionIdAndActionId(executionId, "msg-1")).thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId, ActivityType.MESSAGE, "Hello world", "msg-1", ActivityStatus.IN_PROGRESS, null);

        assertThat(existing.getDescription()).isEqualTo("Hello world");
        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);
        verify(repository).save(existing);
        verify(repository, never()).saveAll(any());
    }

    @Test
    void settleOpenActivities_marksAllInProgressMessageThoughtCompleteAndPublishes() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity message =
                row(executionId, 1, "msg-1", ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "message");
        SandboxExecutionActivity thought =
                row(executionId, 2, "thought-1", ActivityType.THINKING, ActivityStatus.IN_PROGRESS, "reasoning");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(message, thought));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.settleOpenActivities(executionId, 0, false);

        assertThat(message.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(thought.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).saveAll(List.of(message, thought));
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void settleOpenActivities_closesOpenToolsAndCommandsToo() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity search =
                row(executionId, 1, "search-1", ActivityType.RESEARCH, ActivityStatus.IN_PROGRESS, "glob");
        SandboxExecutionActivity command =
                row(executionId, 2, "cmd-1", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "npm test");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(search, command));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.settleOpenActivities(executionId, 0, false);

        assertThat(search.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(command.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).saveAll(List.of(search, command));
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void settleOpenActivities_unexpectedProcessExitFailsCommandAndDeliberateStopCompletesIt() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity cmdCrash =
                row(executionId, 1, "cmd-crash", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "npm test");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(cmdCrash));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.settleOpenActivities(executionId, 0, true);

        assertThat(cmdCrash.getStatus()).isEqualTo(ActivityStatus.FAILED);
        assertThat(service.detailOf(cmdCrash).exitCode()).isZero();
        verify(eventPublisher).publishEvent(any(SandboxExecutionActivityEvent.class));

        SandboxExecutionActivity cmdStopped =
                row(executionId, 2, "cmd-stop", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "npm test");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(cmdStopped));

        service.settleOpenActivities(executionId, 143, false);

        assertThat(cmdStopped.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void settleOpenActivities_malformedDetailDoesNotAbortSettlement() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity malformed = new SandboxExecutionActivity(
                executionId, 1, "cmd-bad", ActivityType.COMMAND, ActivityStatus.PENDING, "npm test", "{not-json");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(malformed));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.settleOpenActivities(executionId, 0, false);

        assertThat(malformed.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        verify(repository).saveAll(List.of(malformed));
        verify(eventPublisher).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void settleOpenActivities_withNoOpenStreams_isNoOp() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of());

        service.settleOpenActivities(executionId, 0, false);

        verify(repository, never()).saveAll(any());
    }

    @Test
    void onExecutionComplete_closesTrailingOpenStreamsAndCancelsPendingHitl() throws Exception {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity trailing =
                row(executionId, 1, "msg-1", ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "trailing message");
        SandboxExecutionActivity pending = pendingApproval(executionId, "tool-call-1");
        when(repository.findByExecutionIdAndStatusInOrderBySequenceAsc(
                        executionId, List.of(ActivityStatus.IN_PROGRESS, ActivityStatus.PENDING)))
                .thenReturn(List.of(trailing));
        when(repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING))
                .thenReturn(List.of(pending));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.onExecutionComplete(new SandboxExecutionCompleteEvent(
                UUID.randomUUID(), executionId, 0, SandboxExecutionStatus.COMPLETED, null, false));

        assertThat(trailing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(pending.getStatus()).isEqualTo(ActivityStatus.FAILED);
        verify(repository).saveAll(List.of(trailing));
        verify(repository).save(pending);
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void cancelPendingActivities_marksRowsFailedAndPublishesCancelledDetail() throws Exception {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity pending = pendingApproval(executionId, "tool-call-1");
        when(repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING))
                .thenReturn(List.of(pending));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.cancelPendingActivities(executionId, "execution terminated", HitlResolver.system());

        assertThat(pending.getStatus()).isEqualTo(ActivityStatus.FAILED);
        assertThat(service.detailOf(pending).hitl().response()).isEqualTo(HitlResponse.CANCELLED);
        assertThat(service.detailOf(pending).hitl().resolvedBy().kind()).isEqualTo(HitlResolverKind.SYSTEM);
        ArgumentCaptor<SandboxExecutionActivityEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionActivityEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().teamId()).isEqualTo(teamId);
        assertThat(captor.getValue().actionId()).isEqualTo("tool-call-1");
    }

    @Test
    void cancelPendingActivities_publishesStagedWriteDecisionSoTheArchiveIsDrained() throws Exception {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity pending = stagedWriteApproval(executionId, "skill-write-1");
        when(repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING))
                .thenReturn(List.of(pending));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution(executionId, teamId)));

        service.cancelPendingActivities(executionId, "execution terminated", HitlResolver.system());

        ArgumentCaptor<SandboxExecutionStagedSkillWriteDecidedEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionStagedSkillWriteDecidedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().teamId()).isEqualTo(teamId);
        assertThat(captor.getValue().executionId()).isEqualTo(executionId);
        assertThat(captor.getValue().actionId()).isEqualTo("skill-write-1");
    }

    @Test
    void cancelPendingActivities_ignoresAlreadyResolvedRows() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING))
                .thenReturn(List.of());

        service.cancelPendingActivities(executionId, "execution terminated", HitlResolver.system());

        verify(repository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void cancelPendingActivities_skipsActivitiesWithoutAwaitingHumanHitl() throws Exception {
        UUID executionId = UUID.randomUUID();
        // Standard tool call pending without HITL
        SandboxExecutionActivity toolCall =
                row(executionId, 1, "tool-1", ActivityType.COMMAND, ActivityStatus.PENDING, "ls");
        // Pending approval already resolved
        SandboxExecutionActivity resolved =
                row(executionId, 2, "tool-2", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        ActivityDetail resolvedDetail = ActivityDetail.forHitl(new ActivityHitl(
                HitlKind.APPROVAL,
                HitlState.RESOLVED,
                "Approve",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                HitlResponse.APPROVED,
                "allow",
                null,
                null,
                null));
        resolved.setDetail(objectMapper.writeValueAsString(resolvedDetail));

        when(repository.findByExecutionIdAndStatus(executionId, ActivityStatus.PENDING))
                .thenReturn(List.of(toolCall, resolved));

        service.cancelPendingActivities(executionId, "execution terminated", HitlResolver.system());

        assertThat(toolCall.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(resolved.getStatus()).isEqualTo(ActivityStatus.PENDING);
        verify(repository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    private SandboxExecutionActivity pendingApproval(UUID executionId, String actionId) throws Exception {
        SandboxExecutionActivity activity =
                row(executionId, 1, actionId, ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                actionId,
                HitlKind.APPROVAL,
                "Approve",
                "rm -rf /",
                null,
                null,
                "Approve",
                "execute",
                List.of(),
                null,
                null,
                null,
                null,
                null);
        activity.setDetail(objectMapper.writeValueAsString(
                emptyActivityDetail().withHitl(ActivityHitl.from(snapshot, HitlState.AWAITING_HUMAN))));
        return activity;
    }

    private SandboxExecutionActivity stagedWriteApproval(UUID executionId, String actionId) throws Exception {
        SandboxExecutionActivity activity =
                row(executionId, 1, actionId, ActivityType.COMMAND, ActivityStatus.PENDING, "kratis-skill write lint");
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                executionId,
                actionId,
                HitlKind.APPROVAL,
                "Approve team skill write",
                "kratis-skill write lint",
                null,
                null,
                "Write team skill lint",
                "execute",
                List.of(),
                null,
                null,
                null,
                null,
                new SkillWriteStaged(
                        "/kratis/skill_pending/" + actionId + ".tar.gz",
                        "a".repeat(64),
                        42,
                        "lint",
                        "Lint commit subjects"));
        activity.setDetail(objectMapper.writeValueAsString(
                emptyActivityDetail().withHitl(ActivityHitl.from(snapshot, HitlState.AWAITING_HUMAN))));
        return activity;
    }

    private static SandboxExecution execution(UUID executionId, UUID teamId) {
        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        return execution;
    }

    @Test
    void onHitlResolved_approvalWithActionId_updatesMatchingRow() {
        UUID executionId = UUID.randomUUID();
        UUID resolvedBy = UUID.randomUUID();
        SandboxExecutionActivity row =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(row));

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        "allow-once",
                        null,
                        HitlResolver.user(resolvedBy, "Alice"))));

        assertThat(row.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);
        verify(repository).save(row);
    }

    @Test
    void onHitlResolved_approvalRejectionMarksRowFailed() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity row =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(row));

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.DECLINED,
                        "reject-once",
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Bob"))));

        assertThat(row.getStatus()).isEqualTo(ActivityStatus.FAILED);
    }

    @Test
    void onHitlResolved_approvalUnknownId_doesNotTouchPendingRows() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        "allow-once",
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Alice"))));

        verify(repository, never()).save(any());
        verify(repository, never()).findFirstByExecutionIdAndActionIdOrderBySequenceDesc(any(), any());
    }

    @Test
    void onHitlRequired_approvalWithExistingActivity_reconcilesCommandDescription() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "Shell");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                UUID.randomUUID(),
                new HitlRequestSnapshot(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        "Approve npm run build",
                        "npm run build",
                        null,
                        null,
                        "Shell",
                        "execute",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)));

        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(existing.getDescription()).isEqualTo("npm run build");
        assertThat(existing.getDetail()).contains("approval").contains("awaiting_human");
        verify(repository).save(existing);
        verify(repository, never()).nextSequence(executionId);
    }

    @Test
    void onHitlRequired_approvalWithoutMatchingRow_insertsPlaceholder() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(2L);

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                UUID.randomUUID(),
                new HitlRequestSnapshot(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        "Approve rm -rf /",
                        "rm -rf /",
                        null,
                        null,
                        "Remove",
                        "execute",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)));

        SandboxExecutionActivity saved = capturedSave();
        assertInsertedRow(
                saved, executionId, 2, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        assertThat(saved.getDetail()).contains("approval").contains("awaiting_human");
    }

    @Test
    void onHitlRequired_approvalWithoutMatchingRow_carriesLocations() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(2L);

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                UUID.randomUUID(),
                new HitlRequestSnapshot(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        "Approve Write file",
                        "Write file",
                        null,
                        null,
                        "Write",
                        "edit",
                        null,
                        null,
                        null,
                        null,
                        List.of(new ActivityLocation("/kratis/workspace/foo.txt", null)),
                        null)));

        SandboxExecutionActivity saved = capturedSave();
        assertThat(saved.getDetail()).contains("/kratis/workspace/foo.txt");
    }

    @Test
    void onHitlRequired_approvalWithoutMatchingRowEditKind_insertsEditedPlaceholder() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(2L);

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                UUID.randomUUID(),
                new HitlRequestSnapshot(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        "Approve Write file",
                        "Write file",
                        null,
                        null,
                        "Write",
                        "edit",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null)));

        SandboxExecutionActivity saved = capturedSave();
        assertInsertedRow(
                saved, executionId, 2, "tool-call-42", ActivityType.EDITED, ActivityStatus.PENDING, "Write file");
        assertThat(saved.getDetail()).contains("approval").contains("awaiting_human");
    }

    @Test
    void onHitlRequired_questionInsertsElicitationActivityRow() {
        UUID executionId = UUID.randomUUID();
        when(repository.nextSequence(executionId)).thenReturn(3L);

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                UUID.randomUUID(),
                new HitlRequestSnapshot(
                        executionId,
                        "el-1",
                        HitlKind.QUESTION,
                        "Pick a target",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        Map.of("type", "object"),
                        null,
                        null,
                        null)));

        SandboxExecutionActivity saved = capturedSave();
        assertInsertedRow(
                saved, executionId, 3, "el-1", ActivityType.ELICITATION, ActivityStatus.PENDING, "Pick a target");
        assertThat(saved.getDetail()).contains("question").contains("Pick a target");
    }

    @Test
    void onHitlResolved_questionAnswered_setsCompletedAndAnswer() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity pending =
                row(executionId, 1, "el-1", ActivityType.ELICITATION, ActivityStatus.PENDING, "Pick a target");
        pending.setDetail("{\"hitl\":{\"kind\":\"question\",\"message\":\"Pick a target\"}}");
        when(repository.findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "el-1"))
                .thenReturn(Optional.of(pending));

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "el-1",
                        HitlKind.QUESTION,
                        HitlResponse.ANSWERED,
                        null,
                        Map.of("target", "staging"),
                        HitlResolver.user(UUID.randomUUID(), "Alice"))));

        assertThat(pending.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(pending.getDetail()).contains("staging").contains("answered");
    }

    @Test
    void onHitlResolved_questionDeclined_setsFailed() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity pending =
                row(executionId, 1, "el-1", ActivityType.ELICITATION, ActivityStatus.PENDING, "Pick a target");
        when(repository.findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "el-1"))
                .thenReturn(Optional.of(pending));

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "el-1",
                        HitlKind.QUESTION,
                        HitlResponse.DECLINED,
                        null,
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Alice"))));

        assertThat(pending.getStatus()).isEqualTo(ActivityStatus.FAILED);
        assertThat(pending.getDetail()).contains("declined");
    }

    @Test
    void onHitlResolved_questionNoMatchingRow_isNoOp() {
        UUID executionId = UUID.randomUUID();
        when(repository.findFirstByExecutionIdAndActionIdOrderBySequenceDesc(executionId, "el-1"))
                .thenReturn(Optional.empty());

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        "el-1",
                        HitlKind.QUESTION,
                        HitlResponse.ANSWERED,
                        null,
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Alice"))));

        verify(repository, never()).save(any());
    }

    @Test
    void hasApprovalRequest_returnsTrueForResolvedApprovalHistory() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.COMPLETED, "rm -rf /");
        existing.setDetail("{\"hitl\":{\"kind\":\"approval\",\"state\":\"resolved\"}}");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        assertThat(service.hasApprovalRequest(executionId, "tool-call-42")).isTrue();
    }

    @Test
    void hasApprovalRequest_returnsFalseForActivityWithoutApprovalHistory() {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "rm -rf /");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        assertThat(service.hasApprovalRequest(executionId, "tool-call-42")).isFalse();
    }

    @Test
    void getActivities_delegatesOrderedRead() {
        UUID executionId = UUID.randomUUID();
        List<SandboxExecutionActivity> rows =
                List.of(row(executionId, 1, null, ActivityType.MESSAGE, ActivityStatus.IN_PROGRESS, "hi"));
        when(repository.findByExecutionIdOrderBySequenceAsc(executionId)).thenReturn(rows);

        assertThat(service.getActivities(executionId)).isSameAs(rows);
    }

    private static HitlRequestSnapshot commandRequest(UUID executionId) {
        return new HitlRequestSnapshot(
                executionId,
                "tool-call-42",
                HitlKind.APPROVAL,
                "Approve rm -rf /",
                "rm -rf /",
                null,
                null,
                "Remove",
                "execute",
                null,
                null,
                null,
                null,
                null,
                null);
    }

    private SandboxExecutionActivityEvent publishedActivity() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(captor.capture());
        return (SandboxExecutionActivityEvent) captor.getValue();
    }

    @Test
    void onHitlRequired_approval_writesAwaitingHumanAndBroadcastsTheRow() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(teamId, commandRequest(executionId)));

        SandboxExecutionActivityEvent event = publishedActivity();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.actionId()).isEqualTo("tool-call-42");
        assertThat(event.status()).isEqualTo(ActivityStatus.PENDING);
        assertThat(event.detail().hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);
        assertThat(event.detail().hitl().response()).isNull();
    }

    @Test
    void onHitlRequired_question_broadcastsAwaitingHumanElicitation() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();

        service.onHitlRequired(new SandboxExecutionHitlRequiredEvent(
                teamId,
                new HitlRequestSnapshot(
                        executionId,
                        "el-1",
                        HitlKind.QUESTION,
                        "Pick a target",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        Map.of("type", "object"),
                        null,
                        null,
                        null)));

        SandboxExecutionActivityEvent event = publishedActivity();
        assertThat(event.activityType()).isEqualTo(ActivityType.ELICITATION);
        assertThat(event.detail().hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);
    }

    @Test
    void onHitlResolved_approval_broadcastsResolvedRowWithResolver() throws Exception {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity pending =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        pending.setDetail(objectMapper.writeValueAsString(emptyActivityDetail()
                .withHitl(ActivityHitl.from(commandRequest(executionId), HitlState.AWAITING_HUMAN))));
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(pending));

        service.onHitlResolved(new SandboxExecutionHitlResolvedEvent(
                teamId,
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        "allow-once",
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Alice"))));

        SandboxExecutionActivityEvent event = publishedActivity();
        assertThat(event.status()).isEqualTo(ActivityStatus.IN_PROGRESS);
        assertThat(event.detail().hitl().state()).isEqualTo(HitlState.RESOLVED);
        assertThat(event.detail().hitl().response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(event.detail().hitl().resolvedBy().kind()).isEqualTo(HitlResolverKind.USER);
        assertThat(event.detail().hitl().resolvedBy().displayName()).isEqualTo("Alice");
    }

    @Test
    void recordAutoResolved_approved_publishesOnlyAResolvedRow() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        service.recordAutoResolved(
                teamId,
                commandRequest(executionId),
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        "allow",
                        null,
                        HitlResolver.rule("Remembered rule")));

        SandboxExecutionActivityEvent event = publishedActivity();
        assertThat(event.status()).isEqualTo(ActivityStatus.IN_PROGRESS);
        assertThat(event.detail().hitl().state()).isEqualTo(HitlState.RESOLVED);
        assertThat(event.detail().hitl().resolvedBy().kind()).isEqualTo(HitlResolverKind.RULE);
        assertThat(existing.getDetail()).doesNotContain("awaiting_human");
    }

    @Test
    void recordAutoResolved_declinedWithoutRow_insertsFailedPlaceholder() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(4L);

        service.recordAutoResolved(
                UUID.randomUUID(),
                commandRequest(executionId),
                new HitlResolution(
                        executionId,
                        "tool-call-42",
                        HitlKind.APPROVAL,
                        HitlResponse.DECLINED,
                        null,
                        null,
                        HitlResolver.rule("Remembered rule")));

        assertInsertedRow(
                capturedSave(),
                executionId,
                4,
                "tool-call-42",
                ActivityType.COMMAND,
                ActivityStatus.FAILED,
                "rm -rf /");
        assertThat(publishedActivity().detail().hitl().response()).isEqualTo(HitlResponse.DECLINED);
    }

    @Test
    void recordActivity_ignoresApprovalStateSuppliedBySidecar() {
        UUID executionId = UUID.randomUUID();
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "rm -rf /",
                "tool-call-42",
                ActivityStatus.PENDING,
                emptyActivityDetail()
                        .withHitl(ActivityHitl.from(commandRequest(executionId), HitlState.AWAITING_HUMAN)));

        assertThat(capturedSave().getDetail()).doesNotContain("hitl").doesNotContain("awaiting_human");
    }

    @Test
    void recordActivity_mergeKeepsAwaitingApprovalPendingAndApprovalState() throws Exception {
        UUID executionId = UUID.randomUUID();
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.PENDING, "rm -rf /");
        existing.setDetail(objectMapper.writeValueAsString(emptyActivityDetail()
                .withHitl(ActivityHitl.from(commandRequest(executionId), HitlState.AWAITING_HUMAN))));
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "rm -rf /",
                "tool-call-42",
                ActivityStatus.IN_PROGRESS,
                emptyActivityDetail());

        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(existing.getDetail()).contains("awaiting_human");
    }

    @Test
    void recordActivity_afterApprovalUpdatesExecutionStatusAndKeepsResolvedApproval() throws Exception {
        UUID executionId = UUID.randomUUID();
        HitlResolution resolution = new HitlResolution(
                executionId,
                "tool-call-42",
                HitlKind.APPROVAL,
                HitlResponse.APPROVED,
                "allow-once",
                null,
                HitlResolver.user(UUID.randomUUID(), "Alice"));
        ActivityHitl resolvedApproval = ActivityHitl.from(commandRequest(executionId), HitlState.AWAITING_HUMAN)
                .withResolution(resolution);
        SandboxExecutionActivity existing =
                row(executionId, 1, "tool-call-42", ActivityType.COMMAND, ActivityStatus.IN_PROGRESS, "rm -rf /");
        existing.setDetail(objectMapper.writeValueAsString(emptyActivityDetail().withHitl(resolvedApproval)));
        when(repository.findByExecutionIdAndActionId(executionId, "tool-call-42"))
                .thenReturn(Optional.of(existing));

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "rm -rf /",
                "tool-call-42",
                ActivityStatus.COMPLETED,
                emptyActivityDetail());

        assertThat(existing.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(service.detailOf(existing).hitl().state()).isEqualTo(HitlState.RESOLVED);
        assertThat(service.detailOf(existing).hitl().response()).isEqualTo(HitlResponse.APPROVED);
    }

    private static ActivityDetail emptyActivityDetail() {
        return ActivityDetail.empty();
    }

    @Test
    void recordSteeringUserMessage_insertsFullUserMessageAndPublishesEvent() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.nextSequence(executionId)).thenReturn(1L);

        String text = "### Additional Guidance\n\nUse pnpm.\n\n```sh\npnpm test\n```";
        service.recordSteeringUserMessage(executionId, text);

        SandboxExecutionActivity saved = capturedSave();
        assertInsertedRow(saved, executionId, 1, null, ActivityType.MESSAGE, ActivityStatus.COMPLETED, text);
        ActivityDetail detail = service.detailOf(saved);
        assertThat(detail.messageId()).isNull();
        assertThat(detail.role()).isEqualTo(MessageRole.USER.getValue());

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        SandboxExecutionActivityEvent event = (SandboxExecutionActivityEvent) eventCaptor.getValue();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.description()).isEqualTo(text);
        assertThat(event.actionId()).isNull();
    }

    @Test
    void recordSteeringUserMessage_insertsSeparateRowsPerCall() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.nextSequence(executionId)).thenReturn(1L, 2L);

        service.recordSteeringUserMessage(executionId, "first");
        service.recordSteeringUserMessage(executionId, "second");

        ArgumentCaptor<SandboxExecutionActivity> captor = ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(repository, times(2)).save(captor.capture());
        List<SandboxExecutionActivity> saved = captor.getAllValues();
        // The lookup-driven merge must not fire: merged rows would collapse both messages.
        assertThat(saved)
                .hasSize(2)
                .satisfiesExactly(
                        first -> {
                            assertThat(first.getActionId()).isNull();
                            assertThat(first.getSequence()).isEqualTo(1L);
                            assertThat(first.getDescription()).isEqualTo("first");
                        },
                        second -> {
                            assertThat(second.getActionId()).isNull();
                            assertThat(second.getSequence()).isEqualTo(2L);
                            assertThat(second.getDescription()).isEqualTo("second");
                        });
    }

    @Test
    void recordSteeringUserMessage_blankTextIsSkipped() {
        UUID executionId = UUID.randomUUID();

        service.recordSteeringUserMessage(executionId, "   ");

        verify(repository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void recordHarnessSleep_recordsSleepActivityAndPublishesEvent() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();

        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        execution.setHarness(AgentHarness.valueOf("CLAUDE_CODE"));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordHarnessSleep(executionId);

        assertInsertedRow(
                capturedSave(),
                executionId,
                1,
                null,
                ActivityType.SLEEP,
                ActivityStatus.COMPLETED,
                "Claude Code has gone to sleep");
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        SandboxExecutionActivityEvent event = (SandboxExecutionActivityEvent) eventCaptor.getValue();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.executionId()).isEqualTo(executionId);
        assertThat(event.activityType()).isEqualTo(ActivityType.SLEEP);
        assertThat(event.description()).isEqualTo("Claude Code has gone to sleep");
    }

    @Test
    void recordHarnessResume_recordsResumeTransitionAndPublishesEvent() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();

        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        execution.setHarness(AgentHarness.valueOf("CLAUDE_CODE"));
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordHarnessResume(executionId);

        assertInsertedRow(
                capturedSave(),
                executionId,
                1,
                null,
                ActivityType.RESUME,
                ActivityStatus.COMPLETED,
                "Claude Code has resumed");
        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        SandboxExecutionActivityEvent event = (SandboxExecutionActivityEvent) eventCaptor.getValue();
        assertThat(event.activityType()).isEqualTo(ActivityType.RESUME);
    }

    @Test
    void recordHarnessSleep_withUnknownExecution_isNoOp() {
        UUID executionId = UUID.randomUUID();
        when(executionRepository.findById(executionId)).thenReturn(Optional.empty());

        service.recordHarnessSleep(executionId);

        verify(repository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void recordSandboxPurged_recordsErrorAndPublishesEvent() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();

        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.findByExecutionIdAndActionId(executionId, "sandbox-purged"))
                .thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordSandboxPurged(executionId);

        assertInsertedRow(
                capturedSave(),
                executionId,
                1,
                "sandbox-purged",
                ActivityType.ERROR,
                ActivityStatus.FAILED,
                "Sandbox resources found to have been unexpectedly purged");

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        SandboxExecutionActivityEvent event = (SandboxExecutionActivityEvent) eventCaptor.getValue();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.executionId()).isEqualTo(executionId);
        assertThat(event.activityType()).isEqualTo(ActivityType.ERROR);
        assertThat(event.actionId()).isEqualTo("sandbox-purged");
        assertThat(event.status()).isEqualTo(ActivityStatus.FAILED);
    }

    @Test
    void recordSandboxPurged_withUnknownExecution_isNoOp() {
        UUID executionId = UUID.randomUUID();
        when(executionRepository.findById(executionId)).thenReturn(Optional.empty());

        service.recordSandboxPurged(executionId);

        verify(repository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void recordExecutionWarning_recordsWarningAndPublishesEvent() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();

        Team team = new Team();
        team.setId(teamId);
        ChatEntity chat = new ChatEntity();
        chat.setId(UUID.randomUUID());
        chat.setTeam(team);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setChat(chat);
        when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        when(repository.findByExecutionIdAndActionId(executionId, "tool-warn")).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordExecutionWarning(
                executionId, "Invalid approval request from agent/sidecar: options must not be empty", "tool-warn");

        assertInsertedRow(
                capturedSave(),
                executionId,
                1,
                "tool-warn",
                ActivityType.WARNING,
                ActivityStatus.COMPLETED,
                "Invalid approval request from agent/sidecar: options must not be empty");

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        SandboxExecutionActivityEvent event = (SandboxExecutionActivityEvent) eventCaptor.getValue();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.executionId()).isEqualTo(executionId);
        assertThat(event.activityType()).isEqualTo(ActivityType.WARNING);
        assertThat(event.actionId()).isEqualTo("tool-warn");
        assertThat(event.status()).isEqualTo(ActivityStatus.COMPLETED);
        assertThat(event.description())
                .isEqualTo("Invalid approval request from agent/sidecar: options must not be empty");
    }

    private static HitlRequestSnapshot commandApprovalRequest(UUID executionId, String actionId) {
        return new HitlRequestSnapshot(
                executionId,
                actionId,
                HitlKind.APPROVAL,
                "Confirm command",
                "chmod +x /kratis/workspace/kratis_task.sh",
                null,
                null,
                "Confirm command",
                "execute",
                List.of(new PermissionOption("accept", "Yes", ApprovalOptionKind.ALLOW_ONCE)),
                null,
                null,
                null,
                null,
                null);
    }

    private static SandboxExecutionHitlResolvedEvent approvedEvent(UUID executionId, String actionId) {
        return new SandboxExecutionHitlResolvedEvent(
                UUID.randomUUID(),
                new HitlResolution(
                        executionId,
                        actionId,
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        "accept",
                        null,
                        HitlResolver.user(UUID.randomUUID(), "Alice")));
    }

    private static ActivityDetail commandDetail(String output) {
        return ActivityDetail.forCommand("chmod", output, null);
    }

    @Test
    void acpUpdatesDoNotOwnStatusWhenPermissionArrivesBeforeToolCall() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        String actionId = "call_b6a3c30c";
        when(repository.findByExecutionIdAndActionId(executionId, actionId)).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.onHitlRequired(
                new SandboxExecutionHitlRequiredEvent(teamId, commandApprovalRequest(executionId, actionId)));
        SandboxExecutionActivity row = capturedSave();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.PENDING);

        when(repository.findByExecutionIdAndActionId(executionId, actionId)).thenReturn(Optional.of(row));
        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.IN_PROGRESS,
                commandDetail(null));

        assertThat(row.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(row.getDescription()).isEqualTo("chmod +x /kratis/workspace/kratis_task.sh");
        assertThat(service.detailOf(row).hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.COMPLETED,
                commandDetail("Hello Kratis - what a lovely day\n"));

        assertThat(row.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(service.detailOf(row).output()).isEqualTo("Hello Kratis - what a lovely day\n");
        assertThat(service.detailOf(row).hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);

        service.onHitlResolved(approvedEvent(executionId, actionId));
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.COMPLETED,
                commandDetail("Hello Kratis - what a lovely day\n"));
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }

    @Test
    void acpUpdatesDoNotOwnStatusWhenToolCallArrivesBeforePermission() {
        UUID executionId = UUID.randomUUID();
        UUID teamId = UUID.randomUUID();
        String actionId = "call_b6a3c30c";
        when(repository.findByExecutionIdAndActionId(executionId, actionId)).thenReturn(Optional.empty());
        when(repository.nextSequence(executionId)).thenReturn(1L);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.IN_PROGRESS,
                commandDetail(null));
        SandboxExecutionActivity row = capturedSave();
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);

        when(repository.findByExecutionIdAndActionId(executionId, actionId)).thenReturn(Optional.of(row));
        service.onHitlRequired(
                new SandboxExecutionHitlRequiredEvent(teamId, commandApprovalRequest(executionId, actionId)));
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(service.detailOf(row).hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.IN_PROGRESS,
                commandDetail("Hello Kratis - what a lovely day\n"));

        assertThat(row.getStatus()).isEqualTo(ActivityStatus.PENDING);
        assertThat(service.detailOf(row).output()).isEqualTo("Hello Kratis - what a lovely day\n");
        assertThat(service.detailOf(row).hitl().state()).isEqualTo(HitlState.AWAITING_HUMAN);

        service.onHitlResolved(approvedEvent(executionId, actionId));
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.IN_PROGRESS);

        service.recordActivity(
                executionId,
                ActivityType.COMMAND,
                "chmod +x /kratis/workspace/kratis_task.sh",
                actionId,
                ActivityStatus.COMPLETED,
                commandDetail("Hello Kratis - what a lovely day\n"));
        assertThat(row.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
    }
}
