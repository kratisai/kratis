package com.kratisai.controlplane.api.rest;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.config.SecurityUtil;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/executions/{executionId}/previews/{port}")
@Tag(name = "Sandbox Preview", description = "Manage sandbox preview keep-awake lifecycle")
@SecurityRequirement(name = "bearerAuth")
public class SandboxPreviewController {

    private final SandboxExecutionRepository executionRepository;
    private final SandboxExecutionActivityRepository activityRepository;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final ExecutionEnvironmentRepository environmentRepository;
    private final TeamMemberRepository teamMemberRepository;
    private final SandboxProperties sandboxProperties;
    private final ApplicationEventPublisher eventPublisher;

    public SandboxPreviewController(
            SandboxExecutionRepository executionRepository,
            SandboxExecutionActivityRepository activityRepository,
            ExecutionActivityPersistenceService activityPersistenceService,
            ExecutionEnvironmentRepository environmentRepository,
            TeamMemberRepository teamMemberRepository,
            SandboxProperties sandboxProperties,
            ApplicationEventPublisher eventPublisher) {
        this.executionRepository = executionRepository;
        this.activityRepository = activityRepository;
        this.activityPersistenceService = activityPersistenceService;
        this.environmentRepository = environmentRepository;
        this.teamMemberRepository = teamMemberRepository;
        this.sandboxProperties = sandboxProperties;
        this.eventPublisher = eventPublisher;
    }

    @PostMapping("/extend")
    @Operation(
            summary = "Extend preview availability",
            description = "Keep the sandbox awake for another preview timeout.")
    @Transactional
    public ResponseEntity<Void> extend(@PathVariable UUID executionId, @PathVariable int port) {
        SandboxExecution execution = authorizedExecution(executionId);
        UUID teamId = execution.getChat().getTeam().getId();
        Instant now = Instant.now();
        Instant deadline = now.plus(sandboxProperties.getLifecycle().getPreviewIdleTimeout());
        SandboxExecutionActivity activity = latestPreview(execution, port);
        ActivityDetail detail =
                detailOf(activity).toBuilder().previewActiveUntil(deadline).build();
        activity.setDetail(activityPersistenceService.serializeDetail(detail));
        if (environmentRepository.recordPreviewPublication(
                        execution.getEnvironment().getId(), now, deadline)
                == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Sandbox is not connected");
        }
        activityRepository.save(activity);
        publish(teamId, execution.getId(), activity, detail);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/stop")
    @Operation(summary = "Stop preview availability", description = "Stop keeping the sandbox awake for this preview.")
    @Transactional
    public ResponseEntity<Void> stop(@PathVariable UUID executionId, @PathVariable int port) {
        SandboxExecution execution = authorizedExecution(executionId);
        UUID teamId = execution.getChat().getTeam().getId();
        Instant now = Instant.now();
        SandboxExecutionActivity activity = latestPreview(execution, port);
        ActivityDetail detail =
                detailOf(activity).toBuilder().previewActiveUntil(now).build();
        activity.setDetail(activityPersistenceService.serializeDetail(detail));
        activityRepository.save(activity);
        UUID environmentId = execution.getEnvironment().getId();
        List<SandboxExecutionActivity> previews =
                activityRepository.findPreviewsByEnvironment(environmentId, ActivityType.PREVIEW);
        boolean anotherActive = previews.stream()
                .filter(candidate -> !candidate.getId().equals(activity.getId()))
                .map(activityPersistenceService::detailOf)
                .filter(Objects::nonNull)
                .map(ActivityDetail::previewActiveUntil)
                .anyMatch(activeUntil -> activeUntil != null && now.isBefore(activeUntil));
        Instant environmentDeadline = anotherActive
                ? previews.stream()
                        .filter(candidate -> !candidate.getId().equals(activity.getId()))
                        .map(activityPersistenceService::detailOf)
                        .filter(Objects::nonNull)
                        .map(ActivityDetail::previewActiveUntil)
                        .filter(activeUntil -> activeUntil != null && now.isBefore(activeUntil))
                        .max(Instant::compareTo)
                        .orElse(null)
                : null;
        environmentRepository.recordPreviewInteraction(environmentId, now, environmentDeadline);
        publish(teamId, execution.getId(), activity, detail);
        return ResponseEntity.noContent().build();
    }

    private SandboxExecution authorizedExecution(UUID executionId) {
        SandboxExecution execution = executionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));
        UUID teamId = execution.getChat().getTeam().getId();
        if (!teamMemberRepository.existsByTeamIdAndUserId(teamId, SecurityUtil.getCurrentUserId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of this team");
        }
        return execution;
    }

    private SandboxExecutionActivity latestPreview(SandboxExecution execution, int port) {
        List<SandboxExecutionActivity> previews = activityRepository.findPreviewsByEnvironmentAndActionId(
                execution.getEnvironment().getId(), ActivityType.PREVIEW, "preview:" + port);
        return previews.stream()
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Preview not found"));
    }

    private ActivityDetail detailOf(SandboxExecutionActivity activity) {
        ActivityDetail detail = activityPersistenceService.detailOf(activity);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Preview has no lifecycle details");
        }
        return detail;
    }

    private void publish(UUID teamId, UUID executionId, SandboxExecutionActivity activity, ActivityDetail detail) {
        eventPublisher.publishEvent(new SandboxExecutionActivityEvent(
                teamId,
                executionId,
                activity.getActivityType(),
                activity.getDescription(),
                activity.getActionId(),
                ActivityStatus.COMPLETED,
                detail,
                activity.getCreatedAt()));
    }
}
