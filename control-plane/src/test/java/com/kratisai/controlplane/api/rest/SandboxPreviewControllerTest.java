package com.kratisai.controlplane.api.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class SandboxPreviewControllerTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111112");
    private static final UUID TEAM_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID ENV_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID EXECUTION_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID ACTIVITY_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID OTHER_ACTIVITY_ID = UUID.fromString("55555555-5555-5555-5555-555555555556");

    @Mock
    private SandboxExecutionRepository executionRepository;

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private ExecutionActivityPersistenceService activityPersistenceService;

    @Mock
    private ExecutionEnvironmentRepository environmentRepository;

    @Mock
    private TeamMemberRepository teamMemberRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        SandboxPreviewController controller = new SandboxPreviewController(
                executionRepository,
                activityRepository,
                activityPersistenceService,
                environmentRepository,
                teamMemberRepository,
                new SandboxProperties(),
                eventPublisher);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        authenticate(USER_ID);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void extend_returnsNoContentAndStoresNewDeadline() throws Exception {
        SandboxExecution execution = execution();
        SandboxExecutionActivity activity =
                previewActivity(ACTIVITY_ID, Instant.now().plus(Duration.ofHours(1)));
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(activityRepository.findPreviewsByEnvironmentAndActionId(ENV_ID, ActivityType.PREVIEW, "preview:3000"))
                .thenReturn(List.of(activity));
        when(activityPersistenceService.detailOf(activity)).thenReturn(previewDetail(activity));
        when(activityPersistenceService.serializeDetail(any())).thenReturn("{}");
        when(environmentRepository.recordPreviewPublication(eq(ENV_ID), any(), any()))
                .thenReturn(1);

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/extend", EXECUTION_ID, 3000))
                .andExpect(status().isNoContent());

        ArgumentCaptor<Instant> deadline = ArgumentCaptor.forClass(Instant.class);
        verify(environmentRepository).recordPreviewPublication(eq(ENV_ID), any(), deadline.capture());
        assertThat(deadline.getValue()).isAfter(Instant.now().plus(Duration.ofHours(3)));
        verify(activityRepository).save(activity);
        verify(eventPublisher).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void extend_nonMember_returnsForbidden() throws Exception {
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(false);

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/extend", EXECUTION_ID, 3000))
                .andExpect(status().isForbidden());

        verify(environmentRepository, never()).recordPreviewPublication(any(), any(), any());
    }

    @Test
    void extend_unauthenticated_returnsUnauthorized() throws Exception {
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution()));
        SecurityContextHolder.clearContext();

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/extend", EXECUTION_ID, 3000))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void extend_returnsConflictWhenSandboxIsNotConnected() throws Exception {
        SandboxExecution execution = execution();
        SandboxExecutionActivity activity =
                previewActivity(ACTIVITY_ID, Instant.now().plus(Duration.ofHours(1)));
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(activityRepository.findPreviewsByEnvironmentAndActionId(ENV_ID, ActivityType.PREVIEW, "preview:3000"))
                .thenReturn(List.of(activity));
        when(activityPersistenceService.detailOf(activity)).thenReturn(previewDetail(activity));
        when(activityPersistenceService.serializeDetail(any())).thenReturn("{}");
        when(environmentRepository.recordPreviewPublication(eq(ENV_ID), any(), any()))
                .thenReturn(0);

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/extend", EXECUTION_ID, 3000))
                .andExpect(status().isConflict());

        verify(activityRepository, never()).save(activity);
    }

    @Test
    void stop_clearsEnvironmentDeadlineWhenNoOtherPreviewIsActive() throws Exception {
        SandboxExecution execution = execution();
        SandboxExecutionActivity activity =
                previewActivity(ACTIVITY_ID, Instant.now().plus(Duration.ofHours(1)));
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(activityRepository.findPreviewsByEnvironmentAndActionId(ENV_ID, ActivityType.PREVIEW, "preview:3000"))
                .thenReturn(List.of(activity));
        when(activityPersistenceService.detailOf(activity)).thenReturn(previewDetail(activity));
        when(activityPersistenceService.serializeDetail(any())).thenReturn("{}");
        when(activityRepository.findPreviewsByEnvironment(ENV_ID, ActivityType.PREVIEW))
                .thenReturn(List.of(activity));

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/stop", EXECUTION_ID, 3000))
                .andExpect(status().isNoContent());

        verify(environmentRepository).recordPreviewInteraction(eq(ENV_ID), any(), isNull());
        verify(activityRepository).save(activity);
        verify(eventPublisher).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void stop_keepsAnotherActivePreviewDeadline() throws Exception {
        SandboxExecution execution = execution();
        SandboxExecutionActivity activity =
                previewActivity(ACTIVITY_ID, Instant.now().plus(Duration.ofHours(1)));
        Instant otherDeadline = Instant.now().plus(Duration.ofHours(2));
        SandboxExecutionActivity other = previewActivity(OTHER_ACTIVITY_ID, otherDeadline);
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(activityRepository.findPreviewsByEnvironmentAndActionId(ENV_ID, ActivityType.PREVIEW, "preview:3000"))
                .thenReturn(List.of(activity));
        when(activityPersistenceService.detailOf(activity)).thenReturn(previewDetail(activity));
        when(activityPersistenceService.detailOf(other))
                .thenReturn(ActivityDetail.forPreview("/preview/" + ENV_ID + "/3000/", "Other", otherDeadline));
        when(activityPersistenceService.serializeDetail(any())).thenReturn("{}");
        when(activityRepository.findPreviewsByEnvironment(ENV_ID, ActivityType.PREVIEW))
                .thenReturn(List.of(activity, other));

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/stop", EXECUTION_ID, 3000))
                .andExpect(status().isNoContent());

        verify(environmentRepository).recordPreviewInteraction(eq(ENV_ID), any(), eq(otherDeadline));
    }

    @Test
    void stop_unknownPreview_returnsNotFound() throws Exception {
        when(executionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(activityRepository.findPreviewsByEnvironmentAndActionId(ENV_ID, ActivityType.PREVIEW, "preview:3000"))
                .thenReturn(List.of());

        mockMvc.perform(post("/api/v1/executions/{executionId}/previews/{port}/stop", EXECUTION_ID, 3000))
                .andExpect(status().isNotFound());
    }

    private void authenticate(UUID userId) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private SandboxExecution execution() {
        Team team = new Team();
        team.setId(TEAM_ID);
        ChatEntity chat = new ChatEntity();
        chat.setId(EXECUTION_ID);
        chat.setTeam(team);
        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENV_ID);
        environment.setTeam(team);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(EXECUTION_ID);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        return execution;
    }

    private SandboxExecutionActivity previewActivity(UUID id, Instant deadline) {
        SandboxExecutionActivity activity = new SandboxExecutionActivity(
                EXECUTION_ID,
                1,
                "preview:3000",
                ActivityType.PREVIEW,
                ActivityStatus.COMPLETED,
                "Published preview",
                deadlineDetail(deadline));
        activity.setId(id);
        activity.setCreatedAt(Instant.now());
        return activity;
    }

    private ActivityDetail previewDetail(SandboxExecutionActivity activity) {
        Instant deadline = activity.getId().equals(OTHER_ACTIVITY_ID)
                ? Instant.now().plus(Duration.ofHours(2))
                : Instant.now().plus(Duration.ofHours(1));
        return ActivityDetail.forPreview("/preview/" + ENV_ID + "/3000/", "Web app", deadline);
    }

    private String deadlineDetail(Instant deadline) {
        return "{\"previewActiveUntil\":\"" + deadline + "\"}";
    }
}
