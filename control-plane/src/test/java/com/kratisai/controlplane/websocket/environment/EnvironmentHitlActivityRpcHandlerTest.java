package com.kratisai.controlplane.websocket.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ApprovalOptionKind;
import com.kratisai.controlplane.api.wsdto.CommandSegment;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.HitlActivityResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolverKind;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.JsonRpcInboundRequest;
import com.kratisai.controlplane.api.wsdto.PermissionOption;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.api.wsdto.SkillWriteStaged;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.HitlRule;
import com.kratisai.controlplane.model.HitlRuleAction;
import com.kratisai.controlplane.model.HitlRuleType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlRequiredEvent;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.HitlRuleRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class EnvironmentHitlActivityRpcHandlerTest {

    @Mock
    private EnvironmentSessionRegistry sessionRegistry;

    @Mock
    private HitlRuleRepository ruleRepository;

    @Mock
    private ExecutionEnvironmentRepository environmentRepository;

    @Mock
    private SandboxExecutionRepository executionRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private ExecutionActivityPersistenceService activityPersistenceService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private EnvironmentHitlActivityRpcHandler handler;

    private final UUID envId = UUID.randomUUID();
    private final UUID teamId = UUID.randomUUID();
    private final String sessionId = "ws-session-1";

    @BeforeEach
    void setUp() {
        EnvironmentExecutionGuard executionGuard = new EnvironmentExecutionGuard(sessionRegistry, executionRepository);
        handler = new EnvironmentHitlActivityRpcHandler(
                sessionRegistry,
                ruleRepository,
                environmentRepository,
                executionRepository,
                executionGuard,
                eventPublisher,
                activityPersistenceService);
        lenient().when(activityPersistenceService.hasPendingHitl(any(), any())).thenReturn(false);
    }

    private ExecutionEnvironment createEnvironment() {
        Team team = new Team();
        team.setId(teamId);
        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(envId);
        env.setTeam(team);
        return env;
    }

    private SandboxExecution createExecutionInEnvironment(UUID environmentId) {
        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(environmentId);
        SandboxExecution execution = new SandboxExecution();
        execution.setId(UUID.randomUUID());
        execution.setEnvironment(env);
        execution.setChat(new ChatEntity());
        return execution;
    }

    private SandboxExecution createAllowAllExecutionInEnvironment(UUID environmentId) {
        SandboxExecution execution = createExecutionInEnvironment(environmentId);
        execution.getChat().setAllowAllPermissions(true);
        return execution;
    }

    private void stubSessionAndEnvironment() {
        when(sessionRegistry.getEnvironmentId(sessionId)).thenReturn(Optional.of(envId));
        when(environmentRepository.findById(envId)).thenReturn(Optional.of(createEnvironment()));
    }

    /** Rule-resolved approvals are recorded on the execution's activity, so the execution must exist. */
    private UUID stubbedExecutionId() {
        UUID executionId = UUID.randomUUID();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        execution.setId(executionId);
        lenient().when(executionRepository.findById(executionId)).thenReturn(Optional.of(execution));
        return executionId;
    }

    private EnvironmentRpcPayload.HitlActivity approvalParams(String command, String actionId) {
        return approvalParams(command, actionId, stubbedExecutionId());
    }

    private EnvironmentRpcPayload.HitlActivity approvalParams(String command, String actionId, UUID executionId) {
        return new EnvironmentRpcPayload.HitlActivity(
                actionId,
                "Approve " + command,
                HitlKind.APPROVAL,
                executionId.toString(),
                command,
                "Run " + command,
                "execute",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
    }

    private List<PermissionOption> defaultOptions() {
        return List.of(
                new PermissionOption("allow", "Allow", ApprovalOptionKind.ALLOW_ONCE),
                new PermissionOption("allow-always", "Always allow", ApprovalOptionKind.ALLOW_ALWAYS),
                new PermissionOption("reject", "Reject", ApprovalOptionKind.REJECT_ONCE));
    }

    @Test
    void handle_withNullParams_throwsNullPointerException() {
        when(sessionRegistry.getEnvironmentId(sessionId)).thenReturn(Optional.of(envId));
        when(environmentRepository.findById(envId)).thenReturn(Optional.of(createEnvironment()));

        assertThatThrownBy(() -> handler.handle(sessionId, null, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void handle_withUnmappedSession_returnsRegistrationError() {
        when(sessionRegistry.getEnvironmentId(sessionId)).thenReturn(Optional.empty());

        EnvironmentRpcPayload.HitlActivity params = approvalParams("ls", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().code()).isEqualTo(-32001));
    }

    @Test
    void handle_approvalWithMatchingRule_autoApproves() {
        stubSessionAndEnvironment();

        HitlRule rule = new HitlRule();
        rule.setCommandRoot("echo");
        rule.setRuleType(HitlRuleType.PREFIX_WILD);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(rule));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("echo hello", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(resolution.getValue().optionId()).isEqualTo("allow");
    }

    @Test
    void handle_approvalWithMatchingDenyRule_declinesImmediately() {
        stubSessionAndEnvironment();

        HitlRule denyRule = new HitlRule();
        denyRule.setCommandRoot("rm -rf");
        denyRule.setRuleType(HitlRuleType.PREFIX_WILD);
        denyRule.setAction(HitlRuleAction.DENY);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(denyRule));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("rm -rf /tmp/test", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.DECLINED);
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().response()).isEqualTo(HitlResponse.DECLINED);
    }

    @Test
    void handle_approvalWithBothAllowAndDenyMatching_denyTakesPrecedence() {
        stubSessionAndEnvironment();

        HitlRule allowRule = new HitlRule();
        allowRule.setCommandRoot("git");
        allowRule.setRuleType(HitlRuleType.PREFIX_WILD);
        allowRule.setAction(HitlRuleAction.ALLOW);

        HitlRule denyRule = new HitlRule();
        denyRule.setCommandRoot("git push --force");
        denyRule.setRuleType(HitlRuleType.PREFIX_WILD);
        denyRule.setAction(HitlRuleAction.DENY);

        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(allowRule, denyRule));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("git push --force origin main", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.DECLINED);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void handle_approvalWithTopicAllowAll_autoApprovesEvenWithDenyRuleAndUntrustedCommand() {
        stubSessionAndEnvironment();

        // A DENY rule and an untrusted command must not gate a topic-level allow-all.
        HitlRule denyRule = new HitlRule();
        denyRule.setCommandRoot("echo");
        denyRule.setRuleType(HitlRuleType.PREFIX_WILD);
        denyRule.setAction(HitlRuleAction.DENY);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(denyRule));

        SandboxExecution execution = createAllowAllExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("echo $(whoami) && rm -rf /tmp/x", "tool-call-1", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().resolvedBy().kind()).isEqualTo(HitlResolverKind.POLICY);
        assertThat(resolution.getValue().response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(resolution.getValue().optionId()).isEqualTo("allow");
    }

    @Test
    void handle_approvalWithTopicAllowAll_emptyOptions_throwsAndRecordsWarning() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createAllowAllExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "Remove",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Remove",
                "execute",
                List.of(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32602);
                });
        verify(activityPersistenceService)
                .recordExecutionWarning(
                        execution.getId(),
                        "Invalid approval request from agent/sidecar: options must not be empty",
                        "tool-call-1");
        verify(activityPersistenceService, never()).recordAutoResolved(any(), any(), any());
    }

    @Test
    void handle_approvalWithRuleButEmptyOptions_throwsAndRecordsWarning() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "Remove",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Remove",
                "execute",
                List.of(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32602);
                });
        verify(activityPersistenceService)
                .recordExecutionWarning(
                        execution.getId(),
                        "Invalid approval request from agent/sidecar: options must not be empty",
                        "tool-call-1");
    }

    @Test
    void handle_approvalEscalatesToHitl_registersPendingAndPublishesEvent() throws Exception {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-42",
                "Approve rm -rf /",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Run rm -rf /",
                "execute",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isNull();
        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().result().command()).isEqualTo("rm -rf /");
        assertThat(captor.getValue().result().actionId()).isEqualTo("tool-call-42");
        assertThat(captor.getValue().result().kind()).isEqualTo(HitlKind.APPROVAL);
        assertThat(captor.getValue().result().options())
                .containsExactly(
                        new PermissionOption("allow", "Allow", ApprovalOptionKind.ALLOW_ONCE),
                        new PermissionOption("reject", "Reject", ApprovalOptionKind.REJECT_ONCE));
        assertThat(captor.getValue().result().commandSegments())
                .containsExactly(new CommandSegment("rm -rf /", "rm -rf", HitlRuleType.PREFIX_WILD));
    }

    @Test
    void handle_approvalAlreadyPending_rejectsDuplicateActionId() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(activityPersistenceService.hasPendingHitl(execution.getId(), "tool-call-42"))
                .thenReturn(true);
        EnvironmentRpcPayload.HitlActivity params = approvalParams("rm -rf /", "tool-call-42", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-2");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32004);
                    assertThat(rpcError.error().message()).isEqualTo("Duplicate HITL request");
                });
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void handle_approvalAlreadyPersisted_rejectsDuplicateActionId() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(activityPersistenceService.hasPendingHitl(execution.getId(), "tool-call-42"))
                .thenReturn(true);
        EnvironmentRpcPayload.HitlActivity params = approvalParams("rm -rf /", "tool-call-42", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-3");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32004);
                    assertThat(rpcError.error().message()).isEqualTo("Duplicate HITL request");
                });
        verify(ruleRepository, never()).findByTeamId(teamId);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void handle_approvalNoActiveExecution_cancelled() {
        stubSessionAndEnvironment();

        UUID nonexistentExecId = UUID.randomUUID();
        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "Approve ls",
                HitlKind.APPROVAL,
                nonexistentExecId.toString(),
                "ls",
                "Run ls",
                "execute",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.CANCELLED);
    }

    @Test
    void handle_approvalBlankCommand_invalidParams() {
        stubSessionAndEnvironment();

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "q",
                HitlKind.APPROVAL,
                UUID.randomUUID().toString(),
                " ",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().code()).isEqualTo(-32602));
    }

    @Test
    void handle_questionEscalatesToHitl_registersPendingAndPublishesEvent() throws Exception {
        stubSessionAndEnvironment();

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "el-1",
                "Choose a target",
                HitlKind.QUESTION,
                execution.getId().toString(),
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object", "properties", Map.of("target", Map.of("type", "string"))),
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isNull();
        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().result().actionId()).isEqualTo("el-1");
        assertThat(captor.getValue().result().kind()).isEqualTo(HitlKind.QUESTION);
        assertThat(captor.getValue().result().form())
                .isEqualTo(Map.of("type", "object", "properties", Map.of("target", Map.of("type", "string"))));
    }

    @Test
    void handle_questionNoActiveExecution_cancelled() {
        stubSessionAndEnvironment();

        UUID nonexistentExecId = UUID.randomUUID();
        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "el-1",
                "Choose a target",
                HitlKind.QUESTION,
                nonexistentExecId.toString(),
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object", "properties", Map.of("target", Map.of("type", "string"))),
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.CANCELLED);
    }

    @Test
    void handle_approvalForExecutionFromAnotherEnvironment_throwsNotAuthorized() {
        stubSessionAndEnvironment();

        SandboxExecution execution = createExecutionInEnvironment(UUID.randomUUID());
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "Approve ls",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "ls",
                "Run ls",
                "execute",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params).blockLast())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().code()).isEqualTo(-32002));
    }

    @Test
    void handle_questionForExecutionFromAnotherEnvironment_throwsNotAuthorized() {
        stubSessionAndEnvironment();

        SandboxExecution execution = createExecutionInEnvironment(UUID.randomUUID());
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "el-1",
                "Choose a target",
                HitlKind.QUESTION,
                execution.getId().toString(),
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object", "properties", Map.of("target", Map.of("type", "string"))),
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params).blockLast())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().code()).isEqualTo(-32002));
    }

    @Test
    void handle_autoApproval_prefersAllowOnceOverAllowAlways() {
        stubSessionAndEnvironment();

        HitlRule rule = new HitlRule();
        rule.setCommandRoot("echo");
        rule.setRuleType(HitlRuleType.PREFIX_WILD);
        rule.setAction(HitlRuleAction.ALLOW);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(rule));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("echo hello", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
    }

    @Test
    void handle_compositeCommand_allSegmentsAllowed_autoApproves() {
        stubSessionAndEnvironment();

        HitlRule echo = new HitlRule();
        echo.setCommandRoot("echo");
        echo.setRuleType(HitlRuleType.PREFIX_WILD);
        echo.setAction(HitlRuleAction.ALLOW);
        HitlRule gitStatus = new HitlRule();
        gitStatus.setCommandRoot("git status");
        gitStatus.setRuleType(HitlRuleType.PREFIX_WILD);
        gitStatus.setAction(HitlRuleAction.ALLOW);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(echo, gitStatus));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("echo hi && git status", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
    }

    @Test
    void handle_compositeCommand_denyInAnySegment_declines() {
        stubSessionAndEnvironment();

        HitlRule echo = new HitlRule();
        echo.setCommandRoot("echo");
        echo.setRuleType(HitlRuleType.PREFIX_WILD);
        echo.setAction(HitlRuleAction.ALLOW);
        HitlRule denyRm = new HitlRule();
        denyRm.setCommandRoot("rm -rf");
        denyRm.setRuleType(HitlRuleType.PREFIX_WILD);
        denyRm.setAction(HitlRuleAction.DENY);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(echo, denyRm));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("echo hi && rm -rf /tmp/x", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.DECLINED);
    }

    @Test
    void handle_editApproval_toolKindAllowRule_autoApproves() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(toolKindRule("edit", HitlRuleAction.ALLOW)));

        EnvironmentRpcPayload.HitlActivity params =
                editParams("/kratis/workspace/foo.txt", "tool-call-1", stubbedExecutionId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
    }

    @Test
    void handle_editApproval_toolKindDenyRule_declines() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(toolKindRule("edit", HitlRuleAction.DENY)));

        EnvironmentRpcPayload.HitlActivity params =
                editParams("/kratis/workspace/foo.txt", "tool-call-1", stubbedExecutionId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.DECLINED);
    }

    @Test
    void handle_editApproval_textRuleMatchingSynthesizedCommand_doesNotAutoApprove() {
        stubSessionAndEnvironment();

        HitlRule pathPrefix = new HitlRule();
        pathPrefix.setCommandRoot("/kratis/workspace");
        pathPrefix.setRuleType(HitlRuleType.PREFIX_WILD);
        pathPrefix.setAction(HitlRuleAction.ALLOW);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(pathPrefix));

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params =
                editParams("/kratis/workspace/foo.txt", "tool-call-1", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isNull();
    }

    @Test
    void handle_editApproval_registersToolKindSegment() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params =
                editParams("/kratis/workspace/foo.txt", "tool-call-1", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());
        assertThat(payloadCaptor.getValue().result().commandSegments())
                .containsExactly(new CommandSegment("edit", "edit", HitlRuleType.TOOL_KIND));
    }

    @Test
    void handle_otherKindApproval_parsesCommandSegmentsInsteadOfOtherSegment() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-1",
                "Approve mkdir",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "mkdir -p /tmp/x && cp /tmp/a /tmp/b",
                "Run mkdir",
                "other",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());
        assertThat(payloadCaptor.getValue().result().commandSegments())
                .containsExactly(
                        new CommandSegment("mkdir -p /tmp/x", "mkdir -p", HitlRuleType.PREFIX_WILD),
                        new CommandSegment("cp /tmp/a /tmp/b", "cp", HitlRuleType.PREFIX_WILD));
    }

    @Test
    void handle_approvalWithNoMatchingRule_defersAndDoesNotRecordAutoResolution() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());
        EnvironmentRpcPayload.HitlActivity params = approvalParams("rm -rf /tmp/x", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThat(handler.handle(sessionId, request, params).collectList().block())
                .isEmpty();

        verify(eventPublisher).publishEvent(any(SandboxExecutionHitlRequiredEvent.class));
        verify(activityPersistenceService, never()).recordAutoResolved(any(), any(), any());
    }

    @Test
    void handle_approvalCompoundCommand_mixedAllowedAndUnmatched_setsPreApprovedOnAllowedSegment() {
        stubSessionAndEnvironment();

        HitlRule rule1 = new HitlRule();
        rule1.setCommandRoot("git status");
        rule1.setRuleType(HitlRuleType.PREFIX_WILD);
        rule1.setAction(HitlRuleAction.ALLOW);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(rule1));

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("git status && git push origin main", "tool-call-1", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());

        List<CommandSegment> segments = payloadCaptor.getValue().result().commandSegments();
        assertThat(segments).hasSize(2);
        assertThat(segments.get(0).text()).isEqualTo("git status");
        assertThat(segments.get(0).preApproved()).isTrue();
        assertThat(segments.get(1).text()).isEqualTo("git push origin main");
        assertThat(segments.get(1).preApproved()).isNull();
    }

    @Test
    void handle_approvalWildcardRoots_setPreApprovedOnMatchingSegments() {
        stubSessionAndEnvironment();

        when(ruleRepository.findByTeamId(teamId))
                .thenReturn(List.of(prefixAllow("NODE_ENV=*"), prefixAllow("npm run build"), prefixAllow("> ~/*")));

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = approvalParams(
                "NODE_ENV=production npm run build > ~/build.log && git push", "tool-call-2", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());

        List<CommandSegment> segments = payloadCaptor.getValue().result().commandSegments();
        assertThat(segments)
                .extracting(CommandSegment::text)
                .containsExactly("NODE_ENV=production", "npm run build", "> ~/build.log", "git push");
        assertThat(segments).extracting(CommandSegment::preApproved).containsExactly(true, true, true, null);
    }

    private static HitlRule prefixAllow(String root) {
        HitlRule rule = new HitlRule();
        rule.setCommandRoot(root);
        rule.setRuleType(HitlRuleType.PREFIX_WILD);
        rule.setAction(HitlRuleAction.ALLOW);
        return rule;
    }

    private static HitlRule toolKindRule(String kind, HitlRuleAction action) {
        HitlRule rule = new HitlRule();
        rule.setCommandRoot(kind);
        rule.setRuleType(HitlRuleType.TOOL_KIND);
        rule.setAction(action);
        return rule;
    }

    /** Mirrors the sidecar's synthesized edit request: title and command both carry the path. */
    private EnvironmentRpcPayload.HitlActivity editParams(String path, String actionId, UUID executionId) {
        return new EnvironmentRpcPayload.HitlActivity(
                actionId,
                path,
                HitlKind.APPROVAL,
                executionId.toString(),
                path + " " + path,
                path,
                "edit",
                defaultOptions(),
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void sanitizeOptions_stripsAlwaysVariantsOnlyWhenOnceVariantsExist() {
        List<PermissionOption> sanitized = EnvironmentHitlActivityRpcHandler.sanitizeOptions(defaultOptions());
        assertThat(sanitized)
                .containsExactly(
                        new PermissionOption("allow", "Allow", ApprovalOptionKind.ALLOW_ONCE),
                        new PermissionOption("reject", "Reject", ApprovalOptionKind.REJECT_ONCE));

        List<PermissionOption> onlyAlways = List.of(
                new PermissionOption("aa", "Always allow", ApprovalOptionKind.ALLOW_ALWAYS),
                new PermissionOption("ra", "Always reject", ApprovalOptionKind.REJECT_ALWAYS));
        assertThat(EnvironmentHitlActivityRpcHandler.sanitizeOptions(onlyAlways))
                .isEqualTo(onlyAlways);

        List<PermissionOption> mixedAllow = List.of(
                new PermissionOption("aa", "Always allow", ApprovalOptionKind.ALLOW_ALWAYS),
                new PermissionOption("r", "Reject", ApprovalOptionKind.REJECT_ONCE));
        assertThat(EnvironmentHitlActivityRpcHandler.sanitizeOptions(mixedAllow))
                .isEqualTo(mixedAllow);

        assertThat(EnvironmentHitlActivityRpcHandler.sanitizeOptions(null)).isNull();
        assertThat(EnvironmentHitlActivityRpcHandler.sanitizeOptions(List.of())).isEmpty();
    }

    @Test
    void handle_approvalCommandWithCommandSubstitution_setsParseWarningAndEmptySegments() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("echo $(whoami)", "tool-call-sub", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-sub");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());

        HitlRequestSnapshot snapshot = payloadCaptor.getValue().result();
        assertThat(snapshot.commandSegments()).isEmpty();
        assertThat(snapshot.parseWarning())
                .isEqualTo("Command contains complex shell syntax and cannot be split into remembered rules.");
    }

    @Test
    void handle_approvalCleanCommand_setsNullParseWarningAndExtractsSegments() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = approvalParams("ls -la", "tool-call-clean", execution.getId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-clean");

        handler.handle(sessionId, request, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> payloadCaptor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(payloadCaptor.capture());

        HitlRequestSnapshot snapshot = payloadCaptor.getValue().result();
        assertThat(snapshot.commandSegments())
                .containsExactly(new CommandSegment("ls -la", "ls -la", HitlRuleType.PREFIX_WILD));
        assertThat(snapshot.parseWarning()).isNull();
    }

    @Test
    void handle_approvalNullOptions_recordsWarningAndThrowsInvalidParams() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-invalid",
                "Approve rm -rf /",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Remove root",
                "execute",
                null,
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-err");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32602);
                });

        verify(activityPersistenceService)
                .recordExecutionWarning(
                        execution.getId(),
                        "Invalid approval request from agent/sidecar: options must not be empty",
                        "tool-call-invalid");
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionHitlRequiredEvent.class));
    }

    @Test
    void handle_approvalEmptyOptions_recordsWarningAndThrowsInvalidParams() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-empty",
                "Approve rm -rf /",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Remove root",
                "execute",
                List.of(),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-err");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32602);
                });

        verify(activityPersistenceService)
                .recordExecutionWarning(
                        execution.getId(),
                        "Invalid approval request from agent/sidecar: options must not be empty",
                        "tool-call-empty");
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionHitlRequiredEvent.class));
    }

    @Test
    void handle_approvalBlankOptionId_recordsWarningAndThrowsInvalidParams() {
        stubSessionAndEnvironment();
        SandboxExecution execution = createExecutionInEnvironment(envId);
        when(executionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "tool-call-blank-id",
                "Approve rm -rf /",
                HitlKind.APPROVAL,
                execution.getId().toString(),
                "rm -rf /",
                "Remove root",
                "execute",
                List.of(new PermissionOption("", "Allow", ApprovalOptionKind.ALLOW_ONCE)),
                null,
                null,
                null,
                null,
                null);
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-err");

        assertThatThrownBy(() -> handler.handle(sessionId, request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(error -> {
                    RpcErrorException rpcError = (RpcErrorException) error;
                    assertThat(rpcError.error().code()).isEqualTo(-32602);
                });

        verify(activityPersistenceService)
                .recordExecutionWarning(
                        execution.getId(),
                        "Invalid approval request from agent/sidecar: options must not be empty",
                        "tool-call-blank-id");
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionHitlRequiredEvent.class));
    }

    private EnvironmentRpcPayload.HitlActivity skillWriteParams(String command, String actionId, UUID executionId) {
        return new EnvironmentRpcPayload.HitlActivity(
                actionId,
                "Agent wants to create or update team skill \"demo\"",
                HitlKind.APPROVAL,
                executionId.toString(),
                command,
                "Write team skill demo",
                "execute",
                defaultOptions(),
                null,
                null,
                null,
                null,
                new SkillWriteStaged("/state/skill_pending/a.tar.gz", "abc123", 42L, "demo", "Demo skill"));
    }

    @Test
    void handle_approvalKratisShareCommand_noRule_autoApprovesViaCliPolicy() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("kratis-share attachment --file .kratis/a.png --title Shot", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(response).isInstanceOf(HitlActivityResult.class);
        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().resolvedBy().kind()).isEqualTo(HitlResolverKind.POLICY);
        assertThat(resolution.getValue().resolvedBy().displayName()).isEqualTo("Kratis CLI");
        assertThat(resolution.getValue().response()).isEqualTo(HitlResponse.APPROVED);
    }

    @Test
    void handle_approvalKratisPrConsultCommand_noRule_autoApprovesViaCliPolicy() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("kratis-pr consult --message m --form-file form.json", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().resolvedBy().kind()).isEqualTo(HitlResolverKind.POLICY);
    }

    @Test
    void handle_approvalKratisSkillWriteCommand_noRule_autoApprovesTheCommand() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("kratis-skill write --dir .kratis/staging/demo", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.APPROVED);
        assertThat(((HitlActivityResult) response).optionId()).isEqualTo("allow");
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void handle_stagedSkillWriteApproval_isNeverAutoApprovedByCliPolicy() {
        stubSessionAndEnvironment();
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of());

        EnvironmentRpcPayload.HitlActivity params =
                skillWriteParams("kratis-skill write demo", "tool-call-1", stubbedExecutionId());
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        assertThat(handler.handle(sessionId, request, params).collectList().block())
                .isEmpty();

        ArgumentCaptor<SandboxExecutionHitlRequiredEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionHitlRequiredEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().result().skillWrite()).isNotNull();
        verify(activityPersistenceService, never()).recordAutoResolved(any(), any(), any());
    }

    @Test
    void handle_approvalKratisCommandWithDenyRule_declines() {
        stubSessionAndEnvironment();

        HitlRule denyRule = new HitlRule();
        denyRule.setCommandRoot("kratis-share");
        denyRule.setRuleType(HitlRuleType.PREFIX_WILD);
        denyRule.setAction(HitlRuleAction.DENY);
        when(ruleRepository.findByTeamId(teamId)).thenReturn(List.of(denyRule));

        EnvironmentRpcPayload.HitlActivity params =
                approvalParams("kratis-share preview --port 3000 --label Web", "tool-call-1");
        JsonRpcInboundRequest request = new JsonRpcInboundRequest(
                EnvironmentRpcPayload.HitlActivity.METHOD, objectMapper.valueToTree(params), "req-1");

        EnvironmentResponsePayload response =
                handler.handle(sessionId, request, params).blockLast();

        assertThat(((HitlActivityResult) response).response()).isEqualTo(HitlResponse.DECLINED);
        verify(eventPublisher, never()).publishEvent(any());

        ArgumentCaptor<HitlResolution> resolution = ArgumentCaptor.forClass(HitlResolution.class);
        verify(activityPersistenceService)
                .recordAutoResolved(eq(teamId), any(HitlRequestSnapshot.class), resolution.capture());
        assertThat(resolution.getValue().resolvedBy().kind()).isEqualTo(HitlResolverKind.RULE);
        assertThat(resolution.getValue().response()).isEqualTo(HitlResponse.DECLINED);
    }

    @Test
    void getMethodName_returnsEnvHitlActivity() {
        assertThat(handler.getMethodName()).isEqualTo("env.hitl_activity");
    }

    private EnvironmentRpcPayload.HitlActivity questionParams(String actionId, HitlQuestion... questions) {
        return new EnvironmentRpcPayload.HitlActivity(
                actionId,
                "PR feedback",
                HitlKind.QUESTION,
                stubbedExecutionId().toString(),
                null,
                "PR feedback",
                "pr_consult",
                null,
                null,
                null,
                null,
                List.of(questions),
                null);
    }

    @Test
    void handle_questionWithoutQuestionsOrForm_returnsInvalidParams() {
        stubSessionAndEnvironment();

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                "el-empty",
                "Nothing to ask",
                HitlKind.QUESTION,
                stubbedExecutionId().toString(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);

        assertThatThrownBy(() -> handler.handle(sessionId, null, params))
                .isInstanceOfSatisfying(
                        RpcErrorException.class,
                        e -> assertThat(e.error().code()).isEqualTo(-32602));
    }

    @Test
    void handle_questionWithOnlyForm_isAccepted() {
        stubSessionAndEnvironment();
        String actionId = "el-form-only";

        EnvironmentRpcPayload.HitlActivity params = new EnvironmentRpcPayload.HitlActivity(
                actionId,
                "Form only",
                HitlKind.QUESTION,
                stubbedExecutionId().toString(),
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("type", "object", "properties", Map.of("target", Map.of("type", "string"))),
                null,
                null);

        assertThatCode(() -> handler.handle(sessionId, null, params).blockLast())
                .doesNotThrowAnyException();
    }

    @Test
    void handle_questionWithDuplicateOptionIds_returnsInvalidParams() {
        stubSessionAndEnvironment();
        HitlQuestionOption reply = new HitlQuestionOption(
                "reply",
                "Post reply",
                null,
                QuestionOptionKind.REPLY,
                new HitlReplyTarget(42L, "thread", null, false, "Thanks"));
        HitlQuestionOption duplicate =
                new HitlQuestionOption("reply", "Duplicate", null, QuestionOptionKind.DECISION, null);
        HitlQuestion question = new HitlQuestion("q1", "Question", null, true, List.of(reply, duplicate));
        EnvironmentRpcPayload.HitlActivity params = questionParams("duplicate", question);

        assertThatThrownBy(() -> handler.handle(sessionId, null, params)).isInstanceOf(RpcErrorException.class);
    }

    @Test
    void handle_replyOptionWithoutTarget_returnsInvalidParams() {
        stubSessionAndEnvironment();
        HitlQuestion question = new HitlQuestion(
                "q1",
                "Question",
                null,
                true,
                List.of(new HitlQuestionOption(
                        "reply",
                        "Post reply",
                        null,
                        QuestionOptionKind.REPLY,
                        new HitlReplyTarget(42L, null, null, false, "Thanks"))));
        EnvironmentRpcPayload.HitlActivity params = questionParams("missing-target", question);

        assertThatThrownBy(() -> handler.handle(sessionId, null, params)).isInstanceOf(RpcErrorException.class);
    }

    @Test
    void handle_validStructuredQuestion_defersToHitl() {
        stubSessionAndEnvironment();
        HitlQuestion question = new HitlQuestion(
                "q1",
                "Question",
                null,
                true,
                List.of(new HitlQuestionOption(
                        "reply",
                        "Post reply",
                        null,
                        QuestionOptionKind.REPLY,
                        new HitlReplyTarget(42L, "thread", null, false, "Thanks"))));
        EnvironmentRpcPayload.HitlActivity params = questionParams("valid", question);

        handler.handle(sessionId, null, params).blockLast();

        verify(eventPublisher).publishEvent(any(SandboxExecutionHitlRequiredEvent.class));
    }
}
