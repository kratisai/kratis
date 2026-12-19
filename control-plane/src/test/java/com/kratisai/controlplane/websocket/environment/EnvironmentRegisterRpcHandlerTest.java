package com.kratisai.controlplane.websocket.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.EnvironmentRegisterStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.EnvironmentRegisterResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.JsonRpcInboundRequest;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionEnvironmentType;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.event.EnvironmentRegisteredEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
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
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class EnvironmentRegisterRpcHandlerTest {

    @Mock
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Mock
    private EnvironmentSessionRegistry sessionRegistry;

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private ExecutionActivityPersistenceService activityPersistenceService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private EnvironmentRegisterRpcHandler handler;

    private final UUID envId = UUID.randomUUID();
    private final UUID teamId = UUID.randomUUID();
    private final String authToken = "test-token";

    private ListAppender<ILoggingEvent> logAppender;
    private Logger handlerLogger;

    @BeforeEach
    void setUp() {
        handler = new EnvironmentRegisterRpcHandler(
                executionEnvironmentRepository,
                activityRepository,
                activityPersistenceService,
                sessionRegistry,
                eventPublisher);
        handlerLogger = (Logger) LoggerFactory.getLogger(EnvironmentRegisterRpcHandler.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        handlerLogger.addAppender(logAppender);
    }

    @AfterEach
    void detachLogAppender() {
        handlerLogger.detachAppender(logAppender);
    }

    private List<String> loggedMessages() {
        // Test classes run concurrently; keep only this environment's registrations so a real
        // connector registering another environment cannot leak into the assertion.
        String environmentId = envId.toString();
        return logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(environmentId))
                .toList();
    }

    private void ensureLogAppenderAttached() {
        // Spring Boot's LoggingApplicationListener resets Logback when parallel integration contexts boot.
        if (!handlerLogger.isAttached(logAppender)) {
            logAppender.start();
            handlerLogger.addAppender(logAppender);
        }
    }

    private void register(boolean reconnect, String connectorVersion) {
        ensureLogAppenderAttached();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(createEnvironment()));
        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, reconnect, null, false, null, 0L, null, 1, connectorVersion);
        handler.handle("ws-session-1", 1, params).blockLast();
    }

    @Test
    void initialRegistration_logsConnectorVersion() {
        register(false, "27e6906492b5+2026-10-17T09:43:54Z");

        assertThat(loggedMessages())
                .anyMatch(m ->
                        m.contains("registered") && m.contains("connector version 27e6906492b5+2026-10-17T09:43:54Z"));
    }

    @Test
    void reRegistration_logsConnectorVersion() {
        register(true, "27e6906492b5+2026-10-17T09:43:54Z-dirty");

        assertThat(loggedMessages())
                .anyMatch(m -> m.contains("reconnecting")
                        && m.contains("connector version 27e6906492b5+2026-10-17T09:43:54Z-dirty"));
    }

    @Test
    void registration_withoutConnectorVersion_logsUnknown() {
        register(false, null);
        register(true, "  ");

        assertThat(loggedMessages())
                .filteredOn(m -> m.contains("connector version"))
                .hasSize(2)
                .allMatch(m -> m.endsWith("connector version unknown)"));
    }

    @Test
    void registration_neutralisesControlCharactersAndBoundsLength() {
        register(false, "27e6906492b5\nFORGED " + "x".repeat(200));

        assertThat(loggedMessages())
                .filteredOn(m -> m.contains("connector version"))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m).doesNotContain("\n");
                    assertThat(m).contains("27e6906492b5?FORGED");
                    assertThat(m.length()).isLessThan(200);
                });
    }

    @Test
    void handle_connectorInitialRegistration_marksConnected() {
        ExecutionEnvironment env = createEnvironment();
        env.setType(ExecutionEnvironmentType.CONNECTOR);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        handler.handle("ws-session-1", request, params).blockLast();

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        assertThat(env.getLastActivityAt()).isNotNull();
    }

    private ExecutionEnvironment createEnvironment() {
        Team team = new Team();
        team.setId(teamId);
        ExecutionEnvironment env = new ExecutionEnvironment();
        env.setId(envId);
        env.setTeam(team);
        env.setAuthToken(authToken);
        env.setStatus(EnvironmentStatus.PENDING_CONNECT);
        return env;
    }

    @Test
    void handle_withValidInitialRegistration_shouldRegisterEnvironment() {
        ExecutionEnvironment env = createEnvironment();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-session-1", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.environmentId()).isEqualTo(envId.toString());
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.REGISTERED);

        verify(executionEnvironmentRepository).save(env);
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        assertThat(env.getLastHeartbeat()).isNotNull();
        assertThat(env.getLastActivityAt()).isNotNull();

        verify(sessionRegistry).replaceSessionForEnvironment("ws-session-1", envId);
        verify(eventPublisher).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withDuplicateInitialWithoutActiveAgent_supersedesStaleSessionAndPublishesRegisteredEvent() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.CONNECTED);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment("ws-session-2", envId))
                .thenReturn("ws-session-1");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-session-2", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.REGISTERED);
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        assertThat(env.getLastActivityAt()).isNotNull();

        verify(sessionRegistry).replaceSessionForEnvironment("ws-session-2", envId);
        verify(eventPublisher).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withDuplicateInitialAndActiveAgent_keepsConnectedWithoutRegisteredEvent() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment("ws-session-2", envId))
                .thenReturn("ws-session-1");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, "acp-session", true, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-session-2", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.REGISTERED);
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);

        verify(sessionRegistry).replaceSessionForEnvironment("ws-session-2", envId);
        verify(eventPublisher, never()).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withInitialAfterSessionDied_publishesRegisteredEvent() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.CONNECTED);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment("ws-session-2", envId))
                .thenReturn(null);

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-session-2", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.REGISTERED);

        verify(eventPublisher).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withValidInitialRegistration_shouldReturnRegisteredAndReplaceAnyPriorMapping() {
        ExecutionEnvironment env = createEnvironment();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-session-1", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.REGISTERED);

        verify(sessionRegistry).replaceSessionForEnvironment("ws-session-1", envId);
        verify(eventPublisher).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withReconnect_shouldReplaceSession() {
        ExecutionEnvironment env = createEnvironment();
        env.setType(ExecutionEnvironmentType.CONNECTOR);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        String oldSessionId = "ws-old";
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn(oldSessionId);

        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, true, "acp-session-123", true, null, 42L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-new", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.environmentId()).isEqualTo(envId.toString());
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.RECONNECTED);

        verify(sessionRegistry).replaceSessionForEnvironment(any(String.class), eq(envId));
        verify(executionEnvironmentRepository).save(env);
        // A CONNECTOR environment is ready as soon as its WebSocket is live.
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        assertThat(env.getLastHeartbeat()).isNotNull();
        assertThat(env.getLastActivityAt()).isNotNull();

        verify(eventPublisher).publishEvent(any(TeamEntityChangedEvent.class));
        verify(eventPublisher, never()).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withReconnectingSandboxWithActiveAgent_holdsReconnectionBarrier() {
        // The sidecar must first replay stored state and announce the re-attached
        // session via env.acp_initialized(reconnect); until then no CONNECTED, no
        // reconcile, no dispatch.
        ExecutionEnvironment env = createEnvironment();
        env.setType(ExecutionEnvironmentType.SANDBOX);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, true, "acp-session-123", true, null, 42L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        EnvironmentResponsePayload response =
                handler.handle("ws-new", request, params).blockLast();

        assertThat(response).isNotNull();
        EnvironmentRegisterResult result = (EnvironmentRegisterResult) response;
        assertThat(result.status()).isEqualTo(EnvironmentRegisterStatus.RECONNECTED);

        verify(executionEnvironmentRepository).save(env);
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        assertThat(env.getLastHeartbeat()).isNotNull();

        verify(eventPublisher).publishEvent(any(TeamEntityChangedEvent.class));
        verify(eventPublisher, never()).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withReconnectingConnector_skipsBarrier() {
        ExecutionEnvironment env = createEnvironment();
        env.setType(ExecutionEnvironmentType.CONNECTOR);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, true, "acp-session-123", true, null, 42L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        handler.handle("ws-new", request, params).blockLast();

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
    }

    @Test
    void handle_withReconnectFromSleeping_shouldRestartStateClock() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.SLEEPING);
        Instant staleChange = Instant.now().minus(Duration.ofHours(2));
        env.setLastActivityAt(staleChange);

        reconnect(env);

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        assertThat(env.getLastActivityAt()).isAfter(staleChange);
    }

    @Test
    void handle_withReconnectWhileConnectedWithoutAgent_keepsSandboxPendingAndRefreshesClock() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.CONNECTED);
        Instant staleChange = Instant.now().minus(Duration.ofHours(2));
        env.setLastActivityAt(staleChange);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, true, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);
        handler.handle("ws-new", request, params).blockLast();

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        assertThat(env.getLastActivityAt()).isAfter(staleChange);
        verify(eventPublisher).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    @Test
    void handle_withReconnectWhileConnectedAndAgentReady_keepsConnectedStateClock() {
        ExecutionEnvironment env = createEnvironment();
        env.setStatus(EnvironmentStatus.CONNECTED);
        Instant staleChange = Instant.now().minus(Duration.ofHours(2));
        env.setLastActivityAt(staleChange);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, true, "acp-session", true, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);
        handler.handle("ws-new", request, params).blockLast();

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        assertThat(env.getLastActivityAt()).isEqualTo(staleChange);
        verify(eventPublisher, never()).publishEvent(any(EnvironmentRegisteredEvent.class));
    }

    private void reconnect(ExecutionEnvironment env) {
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, true, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        handler.handle("ws-new", request, params).blockLast();
    }

    @Test
    void handle_withReconnect_cancelsActivitiesTheSidecarNoLongerReports() {
        ExecutionEnvironment env = createEnvironment();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");
        SandboxExecutionActivity live = activity("perm-1");
        SandboxExecutionActivity stale = activity("perm-stale");
        when(activityRepository.findByEnvironmentIdAndStatus(envId, ActivityStatus.PENDING))
                .thenReturn(List.of(live, stale));

        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, true, null, false, null, 0L, List.of("perm-1"), 1, "0.1.0");
        handler.handle("ws-new", 1, params).blockLast();

        verify(activityPersistenceService, never()).cancelActivity(eq(live), any(), any());
        verify(activityPersistenceService).cancelActivity(eq(stale), any(), eq(HitlResolver.system()));
    }

    @Test
    void handle_withReconnect_replaysDecisionsTheSidecarStillWaitsFor() {
        ExecutionEnvironment env = createEnvironment();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");
        when(activityRepository.findByEnvironmentIdAndStatus(envId, ActivityStatus.PENDING))
                .thenReturn(List.of());
        SandboxExecutionActivity resolved = activity("perm-2");
        resolved.setStatus(ActivityStatus.FAILED);
        when(activityRepository.findLatestByEnvironmentIdAndActionId(eq(envId), eq("perm-2"), any()))
                .thenReturn(List.of(resolved));
        ActivityHitl hitl = new ActivityHitl(
                HitlKind.APPROVAL,
                null,
                "Approve ls",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                HitlResponse.CANCELLED,
                null,
                null,
                HitlResolver.system(),
                null);
        ActivityDetail detail = ActivityDetail.empty().withHitl(hitl);
        when(activityPersistenceService.detailOf(resolved)).thenReturn(detail);

        EnvironmentRpcPayload.Register params = new EnvironmentRpcPayload.Register(
                authToken, true, null, false, null, 0L, List.of("perm-2"), 1, "0.1.0");
        handler.handle("ws-new", 1, params).blockLast();

        ArgumentCaptor<SandboxExecutionHitlResolvedEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionHitlResolvedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        HitlResolution resolution = captor.getValue().result();
        assertThat(resolution.actionId()).isEqualTo("perm-2");
        assertThat(resolution.response()).isEqualTo(HitlResponse.CANCELLED);
    }

    private SandboxExecutionActivity activity(String actionId) {
        return new SandboxExecutionActivity(
                UUID.randomUUID(), 1, actionId, ActivityType.COMMAND, ActivityStatus.PENDING, "ls", null);
    }

    @Test
    void handle_withInvalidToken_shouldReturnError() {
        when(executionEnvironmentRepository.findByAuthToken("invalid-token")).thenReturn(Optional.empty());

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register("invalid-token", false, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        assertThatThrownBy(() -> handler.handle("ws-session-1", request, params))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(e -> {
                    assertThat(((RpcErrorException) e).error().code()).isEqualTo(-32001);
                    assertThat(((RpcErrorException) e).error().message()).isEqualTo("Invalid environment token");
                });
    }

    @Test
    void handle_withMissingToken_isRejectedByPayloadValidation() {
        // Passing a null token deliberately to verify the record compact constructor rejects it.
        assertThatThrownBy(this::registerWithMissingToken).isInstanceOf(NullPointerException.class);
    }

    @SuppressFBWarnings({
        "NP_NULL_PARAM_DEREF",
        "NP_NULL_PARAM_DEREF_NONVIRTUAL",
        "NP_NULL_PARAM_DEREF_ALL_TARGETS_DANGEROUS"
    })
    private void registerWithMissingToken() {
        new EnvironmentRpcPayload.Register(null, false, null, false, null, 0L, null, 1, "0.1.0");
    }

    @Test
    void handle_withNullParams_throwsNullPointerException() {
        // Passing null params deliberately to verify the handler rejects them.
        assertThatThrownBy(this::handleWithNullParams).isInstanceOf(NullPointerException.class);
    }

    @SuppressFBWarnings({"NP_NULL_PARAM_DEREF", "NP_NULL_PARAM_DEREF_ALL_TARGETS_DANGEROUS"})
    private void handleWithNullParams() {
        handler.handle("ws-session-1", null, null);
    }

    @Test
    void getMethodName_shouldReturnEnvRegister() {
        assertThat(handler.getMethodName()).isEqualTo("env.register");
    }

    @Test
    void handle_withReconnect_shouldPublishTeamEntityChangedEvent() {
        ExecutionEnvironment env = createEnvironment();
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));
        when(sessionRegistry.replaceSessionForEnvironment(any(String.class), eq(envId)))
                .thenReturn("ws-old");

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, true, null, false, null, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        handler.handle("ws-new", request, params);

        ArgumentCaptor<TeamEntityChangedEvent> captor = ArgumentCaptor.forClass(TeamEntityChangedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        TeamEntityChangedEvent event = captor.getValue();
        assertThat(event.teamId()).isEqualTo(teamId);
        assertThat(event.type()).isEqualTo(TeamEntityType.ENVIRONMENTS);
    }

    @Test
    void handle_withWorkspaceRepoFlag_forwardsFlagIntoEnvironmentRegisteredEvent() {
        ExecutionEnvironment env = createEnvironment();
        env.setType(ExecutionEnvironmentType.SANDBOX);
        when(executionEnvironmentRepository.findByAuthToken(authToken)).thenReturn(Optional.of(env));

        EnvironmentRpcPayload.Register params =
                new EnvironmentRpcPayload.Register(authToken, false, null, false, Boolean.TRUE, 0L, null, 1, "0.1.0");
        JsonRpcInboundRequest request =
                new JsonRpcInboundRequest(EnvironmentRpcPayload.Register.METHOD, objectMapper.valueToTree(params), 1);

        handler.handle("ws-new", request, params).blockLast();

        verify(eventPublisher).publishEvent(new EnvironmentRegisteredEvent(envId, false, true));
    }
}
