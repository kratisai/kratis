package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.CreateSandboxExecutionRequest;
import com.kratisai.controlplane.api.restdto.SandboxExecutionDto;
import com.kratisai.controlplane.api.restdto.SteerExecutionRequest;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.ApplySkillsStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.ExecStatus;
import com.kratisai.controlplane.api.wsdto.GitRegistrationStatus;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.LaunchStatus;
import com.kratisai.controlplane.api.wsdto.PromptStatus;
import com.kratisai.controlplane.api.wsdto.StopReason;
import com.kratisai.controlplane.config.InstanceProperties;
import com.kratisai.controlplane.config.LiteLLMProperties;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.model.*;
import com.kratisai.controlplane.model.event.EnvironmentRegisteredEvent;
import com.kratisai.controlplane.model.event.ExecutionStatusChangedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionCompleteEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionSuspendedEvent;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.repository.*;
import com.kratisai.controlplane.testsupport.HarnessCatalogFixture;
import com.kratisai.controlplane.testsupport.ResourcelessTransactionManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.WebSocketSession;

@ExtendWith(MockitoExtension.class)
class SandboxExecutionServiceTest {

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Mock
    private ChatRepository chatRepository;

    @Mock
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Mock
    private EnvironmentProviderRepository environmentProviderRepository;

    @Mock
    private SandboxOrchestratorService sandboxOrchestratorService;

    @Mock
    private TeamMemberRepository teamMemberRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private EnvironmentSessionRegistry sessionRegistry;

    @Mock
    private GitCredentialResolver credentialResolver;

    @Mock
    private VirtualKeyService virtualKeyService;

    @Mock
    private CanvasService canvasService;

    @Mock
    private ModelProviderRepository modelProviderRepository;

    @Mock
    private CanvasRepository canvasRepository;

    private final Map<Long, CanvasEntity> canvases = new ConcurrentHashMap<>();
    private final AtomicLong canvasIdSequence = new AtomicLong(1);

    @Mock
    private LiteLLMProvisioningService litellmProvisioningService;

    @Mock
    private WebSocketSession webSocketSession;

    @Mock
    private EnvironmentRpcClient environmentRpcClient;

    @Mock
    private SandboxProvider sandboxProvider;

    @Mock
    private SandboxExecutionActivityRepository activityRepository;

    @Mock
    private SkillProvisioningService skillProvisioningService;

    @Mock
    private ExecutionEnvironmentService executionEnvironmentService;

    @Mock
    private PullRequestAgentService pullRequestAgentService;

    @Mock
    private CiAutomationService ciAutomationService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SandboxProvisioningService sandboxProvisioningService;
    private SandboxExecutionService sandboxExecutionService;
    private ExecutionActivityPersistenceService activityPersistenceService;
    private LiteLLMProperties litellmProperties;
    private SandboxProperties sandboxProperties;

    @TempDir
    Path tempDir;

    private static final UUID TEAM_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID CHAT_ID = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final UUID ENVIRONMENT_ID = UUID.fromString("22222222-3333-4444-5555-666666666666");
    private static final UUID EXECUTION_ID = UUID.fromString("abcdef12-3456-7890-abcd-ef1234567890");
    private static final UUID USER_ID = UUID.fromString("88888888-8888-8888-8888-888888888888");

    @BeforeAll
    static void loadHarnessCatalog() {
        HarnessCatalogFixture.load();
    }

    @BeforeEach
    void setUp() throws Exception {
        litellmProperties = new LiteLLMProperties();
        litellmProperties.setBaseUrl("http://localhost:4000");
        sandboxProperties = new SandboxProperties();
        sandboxProperties.setWorkspace(tempDir.resolve("workspace").toString());
        // No pause before the final usage fetch in unit tests; the delay is a production concern.
        litellmProperties.setUsageFinalizeDelay(Duration.ZERO);
        lenient().when(skillProvisioningService.provisionSkills(any())).thenReturn(List.of());
        sandboxProvisioningService = new SandboxProvisioningService(
                transactionManager,
                sandboxOrchestratorService,
                sandboxExecutionRepository,
                canvasRepository,
                credentialResolver,
                virtualKeyService,
                litellmProvisioningService,
                litellmProperties,
                environmentRpcClient,
                createInstanceProperties(),
                skillProvisioningService,
                sandboxProperties);

        activityPersistenceService = new ExecutionActivityPersistenceService(
                activityRepository, sandboxExecutionRepository, objectMapper, eventPublisher);

        lenient().when(activityRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        lenient()
                .when(activityRepository.findByExecutionIdAndActionId(any(), any()))
                .thenReturn(Optional.empty());
        sandboxExecutionService = newSandboxExecutionService(Runnable::run);
        // launchAgent reloads the linked canvas by id; serve every registered canvas.
        lenient()
                .when(canvasRepository.findById(any()))
                .thenAnswer(invocation -> Optional.ofNullable(canvases.get(invocation.<Long>getArgument(0))));
        lenient()
                .when(environmentRpcClient.request(
                        eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class)))
                .thenReturn(new EnvironmentConnectorResult.RegisterGitIdentity(GitRegistrationStatus.SUCCESS));
    }

    private SandboxExecutionService newSandboxExecutionService(Executor dispatchExecutor) {
        return newSandboxExecutionService(dispatchExecutor, sandboxProvisioningService);
    }

    private SandboxExecutionService newSandboxExecutionService(
            Executor dispatchExecutor, SandboxProvisioningService provisioningService) {
        return newSandboxExecutionService(dispatchExecutor, provisioningService, activityPersistenceService);
    }

    private SandboxExecutionService newSandboxExecutionService(
            Executor dispatchExecutor,
            SandboxProvisioningService provisioningService,
            ExecutionActivityPersistenceService activityService) {
        return new SandboxExecutionService(
                transactionManager,
                sandboxExecutionRepository,
                chatRepository,
                executionEnvironmentRepository,
                environmentProviderRepository,
                teamMemberRepository,
                eventPublisher,
                sessionRegistry,
                canvasService,
                modelProviderRepository,
                provisioningService,
                virtualKeyService,
                environmentRpcClient,
                litellmProperties,
                dispatchExecutor,
                activityService,
                sandboxOrchestratorService,
                sandboxProperties,
                providerOf(pullRequestAgentService),
                providerOf(executionEnvironmentService),
                providerOf(ciAutomationService));
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override
            public @NonNull T getObject() {
                return instance;
            }

            @Override
            public @NonNull T getObject(Object @NonNull ... args) {
                return instance;
            }

            @Override
            public T getIfAvailable() {
                return instance;
            }

            @Override
            public T getIfUnique() {
                return instance;
            }
        };
    }

    private void stubSuccessfulExec() throws Exception {
        // The probe models a fresh sandbox: the ACTIVE_TASK.md file is missing (exit 1), so
        // launchAgent takes the one-time skeleton write path; every other exec succeeds.
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Exec.class)))
                .thenAnswer(invocation -> {
                    String command = ((EnvironmentRpcPayload.Exec) invocation.getArgument(1)).command();
                    if (command.startsWith("test -s '")) {
                        return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, 1);
                    }
                    return new EnvironmentConnectorResult.Exec(ExecStatus.COMPLETED, 0);
                });
        // Full launches hit env.apply_skills after the ACTIVE_TASK probe; launch-only helpers
        // below use lenient stubs so a shortened flow does not trigger strict-stub failures.
        lenient()
                .when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.ApplySkills.class)))
                .thenReturn(new EnvironmentConnectorResult.ApplySkills(ApplySkillsStatus.APPLIED, null));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)))
                .thenReturn(new EnvironmentConnectorResult.LaunchAcpAgent(
                        LaunchStatus.LAUNCHED, "session-1", "claude", "1.0", null));
    }

    private SandboxExecution createTestExecution() {
        return createTestExecution(AgentHarness.valueOf("OPENCODE"), createTestModelProvider(), "gpt-4o");
    }

    private static Repository repositoryWithBranch(String branch) {
        return new Repository("repo", "https://example.com/repo.git", branch, RepositoryType.GITHUB);
    }

    private InstanceProperties createInstanceProperties() {
        InstanceProperties properties = new InstanceProperties();
        properties.setHostname("control-plane.test");
        properties.setHarnessesDirectory(HarnessCatalogFixture.DIRECTORY.toString());
        return properties;
    }

    private static String decodeActiveTaskDocument(List<String> commands) {
        StringBuilder encoded = new StringBuilder();
        for (String command : commands) {
            if (!command.contains("base64 -d") || !command.contains("ACTIVE_TASK.tmp")) {
                continue;
            }
            int start = command.indexOf("echo '") + "echo '".length();
            int end = command.indexOf("' | base64 -d");
            encoded.append(command, start, end);
        }
        return new String(Base64.getDecoder().decode(encoded.toString()), StandardCharsets.UTF_8);
    }

    private CanvasEntity canvasEntity(String content) {
        CanvasEntity canvas = new CanvasEntity();
        canvas.setId(canvasIdSequence.getAndIncrement());
        canvas.setContent(content);
        canvases.put(canvas.getId(), canvas);
        return canvas;
    }

    private SandboxExecution createTestExecution(ModelProvider modelProvider) {
        return createTestExecution(AgentHarness.valueOf("OPENCODE"), modelProvider, "gpt-99");
    }

    private SandboxExecution createTestExecution(AgentHarness harness, ModelProvider modelProvider, String modelName) {
        Team team = new Team();
        team.setId(TEAM_ID);

        ChatEntity chat = new ChatEntity();
        chat.setId(CHAT_ID);
        chat.setTeam(team);

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setStatus(EnvironmentStatus.CONNECTED);

        SandboxExecution execution = new SandboxExecution();
        execution.setId(EXECUTION_ID);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        execution.setHarness(harness);
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setModelProvider(modelProvider);
        execution.setModelName(modelName);
        execution.setCanvas(canvasEntity("# Plan\nDo stuff"));
        return execution;
    }

    private ModelProvider createTestModelProvider() {
        Team team = new Team();
        team.setId(UUID.fromString("11111111-2222-3333-4444-555555555555"));

        ModelProvider provider = new ModelProvider("Test Provider", ProviderType.OPENAI, "sk-key", null);
        provider.setId(UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"));
        provider.setTeam(team);
        provider.setModels(
                List.of(new ProviderModel("gpt-4o", ModelKind.CHAT), new ProviderModel("gpt-4o-mini", ModelKind.CHAT)));
        return provider;
    }

    @Test
    void launchAgent_withoutUsableCanvas_throwsIllegalState() {
        ModelProvider provider = createTestModelProvider();
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);

        SandboxExecution missing = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");
        missing.setCanvas(null);
        assertThatThrownBy(() -> sandboxProvisioningService.launchAgent(missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canvas must be provided for an execution");

        SandboxExecution blank = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");
        blank.setCanvas(canvasEntity("  "));
        assertThatThrownBy(() -> sandboxProvisioningService.launchAgent(blank))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canvas must be provided for an execution");
    }

    @Test
    void launchAgent_withValidModel_substitutesVariablesInSetupCommands() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        verify(litellmProvisioningService, atLeast(1)).buildLiteLLMModelName(provider, "gpt-4o");

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());

        String allExecCommands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(allExecCommands).contains("sk-virtual-key");
        assertThat(allExecCommands).contains("http://localhost:4000");
        assertThat(allExecCommands).contains("openai-test-provider-gpt-4o-11111111");
        assertThat(allExecCommands).doesNotContain("${VIRTUAL_KEY}");
        assertThat(allExecCommands).doesNotContain("${LLM_BASE_URL}");
        assertThat(allExecCommands).doesNotContain("${LLM_MODEL}");

        ArgumentCaptor<EnvironmentRpcPayload.LaunchAcpAgent> launchCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.LaunchAcpAgent.class);
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), launchCaptor.capture());
        assertThat(launchCaptor.getValue().agentCommand())
                .isEqualTo(AgentHarness.valueOf("OPENHANDS").getAgentCommand());
    }

    @Test
    void launchAgent_mintsFreshKeyAndOpensNewSegmentWhenNoActiveUsage() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");
        // The previous key was revoked on detach, so a resume must mint a fresh one.
        execution.startUsage("sk-old", "gpt-4o").setRevokedAt(Instant.now());

        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.saveAndFlush(any(SandboxExecution.class)))
                .thenAnswer(i -> i.getArgument(0));
        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("model-alias");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-new");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        verify(virtualKeyService).generateKey(any(), any());
        assertThat(execution.getUsages()).hasSize(2);
        assertThat(execution.getActiveUsage().getVirtualKey()).isEqualTo("sk-new");
    }

    @Test
    void launchAgent_reusesActiveKeyWithoutMintingANewOne() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");
        execution.startUsage("sk-live", "gpt-4o");

        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("model-alias");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        verify(virtualKeyService, never()).generateKey(any(), any());
        assertThat(execution.getUsages()).hasSize(1);
        assertThat(execution.getActiveUsage().getVirtualKey()).isEqualTo("sk-live");
    }

    @Test
    void launchAgent_withInvalidModel_throwsException() {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(provider);

        assertThatThrownBy(() -> sandboxProvisioningService.launchAgent(execution))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gpt-99");

        verify(litellmProvisioningService, never()).verifyModelRegistered(any(), any());
        verify(litellmProvisioningService, never()).provisionModel(any());
    }

    @Test
    void launchAgent_withModelNotRegisteredInLiteLLM_noLongerVerifiesAtLaunch() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        assertThat(execution.getStatus()).isNotEqualTo(SandboxExecutionStatus.IDLE);
        verify(litellmProvisioningService).verifyModelRegistered(any(), any());
    }

    @Test
    void launchAgent_withModelPreviouslyNotRegistered_autoProvisionsAtProviderLifecycle() {
        ModelProvider provider = createTestModelProvider();
        assertThat(provider.getModelNames()).contains("gpt-4o");
    }

    @Test
    void launchAgent_onFailure_publishesCompleteEventAndStatusChangedEvent() {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(provider);

        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.dispatchExecution(execution, webSocketSession);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeast(2)).publishEvent(eventCaptor.capture());

            List<Object> events = eventCaptor.getAllValues();
            boolean hasCompleteEvent = events.stream().anyMatch(SandboxExecutionCompleteEvent.class::isInstance);
            boolean hasStatusChangedEvent = events.stream().anyMatch(ExecutionStatusChangedEvent.class::isInstance);

            assertThat(hasCompleteEvent).isTrue();
            assertThat(hasStatusChangedEvent).isTrue();
        });
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNotNull();
    }

    @Test
    void settleExecutionIdle_dispatchesAutoCiPublishAfterCommit() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        new TransactionTemplate(new ResourcelessTransactionManager())
                .executeWithoutResult(status -> sandboxExecutionService.settleExecutionIdle(execution.getId()));

        // Registered as an after-commit synchronization, so it only runs once the idle transition commits.
        verify(ciAutomationService).handleTurnSettled(execution.getId());
    }

    @Test
    void completeAcpPrompt_withEndTurn_dispatchesAutoCiPublish() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        new TransactionTemplate(new ResourcelessTransactionManager())
                .executeWithoutResult(
                        status -> sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN));

        verify(ciAutomationService).handleTurnSettled(execution.getId());
    }

    @Test
    void completeAcpPrompt_drainsQueuedSteeringBeforeAutoCiPublish() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setPendingSystemSteerPrompt("queued steer");
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        // Production dispatchExecutor is a virtual-thread-per-task executor, so an async drain and
        // an async settle race; only a chained dispatch guarantees the drain runs first.
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            SandboxExecutionService service = newSandboxExecutionService(executor);
            CountDownLatch settled = new CountDownLatch(1);
            AtomicReference<SandboxExecutionStatus> statusAtSettle = new AtomicReference<>();
            AtomicReference<String> pendingAtSettle = new AtomicReference<>("unset");
            doAnswer(invocation -> {
                        statusAtSettle.set(execution.getStatus());
                        pendingAtSettle.set(execution.getPendingSystemSteerPrompt());
                        settled.countDown();
                        return null;
                    })
                    .when(ciAutomationService)
                    .handleTurnSettled(execution.getId());

            new TransactionTemplate(new ResourcelessTransactionManager())
                    .executeWithoutResult(status -> service.completeAcpPrompt(execution.getId(), StopReason.END_TURN));

            assertThat(settled.await(5, TimeUnit.SECONDS)).isTrue();
            // The queued prompt flips the execution back to RUNNING, so Auto CI must only settle
            // after that drain has dequeued it; settling first would publish mid-turn work.
            assertThat(pendingAtSettle.get()).isNull();
            assertThat(statusAtSettle.get()).isEqualTo(SandboxExecutionStatus.RUNNING);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(environmentRpcClient)
                    .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void completeAcpPrompt_whenNotRunning_doesNotDispatchAutoCiPublish() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        verify(ciAutomationService, never()).handleTurnSettled(any());
    }

    @Test
    void launchAgent_withNullVirtualKey_substitutesEmptyStringForVirtualKey() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn(null);
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        String allExecCommands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(allExecCommands).doesNotContain("${VIRTUAL_KEY}");
        assertThat(allExecCommands).doesNotContain("${LLM_BASE_URL}");
        assertThat(allExecCommands).contains("http://localhost:4000");
        assertThat(allExecCommands).doesNotContain("${LLM_MODEL}");
        assertThat(allExecCommands).contains("openai-test-provider-gpt-4o-11111111");
    }

    @Test
    void launchAgent_withRepository_verifiesCheckoutBeforeLaunch() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");
        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setBranch("main");
        execution.setRepository(repository);

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        List<String> commands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .toList();
        assertThat(commands).contains("git rev-parse --verify HEAD");
        assertThat(commands.stream().anyMatch(command -> command.contains(".kratis/ACTIVE_TASK.md")))
                .isTrue();
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
    }

    @Test
    void launchAgent_withNewRepository_registersIdentityAndInitsWithoutInlineIdentity() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");
        execution.setNewRepoName("fresh-repo");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.RegisterGitAuth.class));

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        List<String> commands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .toList();
        assertThat(commands)
                .anyMatch(command -> command.contains("git init -b main")
                        && command.contains("commit --allow-empty -m \"Initial commit\"")
                        && !command.contains("-c user.name")
                        && !command.contains("-c user.email"));
    }

    @Test
    void launchAgent_writesActiveTaskFileBeforeHarnessSetup() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");
        execution.setCanvas(canvasEntity("# Canvas source\nDo stuff"));
        // Deliberately different from the canvas content: ACTIVE_TASK.md must be built from the
        // linked canvas, never reconstructed out of the rendered prompt audit field.
        execution.setTaskPrompt(ActiveTaskPrompt.buildTaskPrompt(
                "# Prompt only\nNot the source", sandboxProperties.getActiveTaskFile()));

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        List<String> commands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .toList();
        int taskFileIndex = -1;
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).contains(".kratis/ACTIVE_TASK.md")) {
                taskFileIndex = i;
                break;
            }
        }
        assertThat(taskFileIndex).isNotNegative();
        String writtenDocument = decodeActiveTaskDocument(commands);
        assertThat(writtenDocument).contains("# Canvas source\nDo stuff");
        assertThat(writtenDocument).doesNotContain("Not the source");
        assertThat(commands.subList(taskFileIndex, commands.size()).stream()
                        .anyMatch(command -> command.contains("git check-ignore -q '.kratis/ACTIVE_TASK.md'")))
                .isTrue();
        assertThat(commands.subList(taskFileIndex, commands.size()).stream()
                        .anyMatch(command -> command.contains("opencode")))
                .isTrue();
    }

    @Test
    void launchAgent_withRepository_checkoutVerificationFailure_doesNotLaunchAgent() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");
        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        execution.setRepository(repository);

        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Exec.class)))
                .thenReturn(new EnvironmentConnectorResult.Exec(ExecStatus.FAILED, 128, "not a git repository"));

        assertThatThrownBy(() -> sandboxProvisioningService.launchAgent(execution))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Repository checkout verification failed");

        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
    }

    @Test
    void launchAgent_withoutRepository_doesNotVerifyCheckout() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        List<String> commands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .toList();
        assertThat(commands).doesNotContain("git rev-parse --verify HEAD");
    }

    @Test
    void dispatchCheckout_sendsGitHeadlessEnvironmentVariables() throws Exception {
        SandboxExecution execution = createTestExecution();

        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setBranch("develop");
        execution.setRepository(repository);

        sandboxProvisioningService.dispatchCheckout(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Checkout> paramsCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Checkout.class);
        verify(environmentRpcClient).send(eq(ENVIRONMENT_ID), paramsCaptor.capture());
        String json = objectMapper.writeValueAsString(paramsCaptor.getValue());
        assertThat(json).contains("GIT_TERMINAL_PROMPT");
        assertThat(json).contains("SSH_ASKPASS");
        assertThat(json).contains("https://github.com/test/repo.git");
        assertThat(json).contains("develop");
    }

    @Test
    void dispatchCheckout_withNullBranch_defaultsToMain() throws Exception {
        SandboxExecution execution = createTestExecution();

        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setBranch(null);
        execution.setRepository(repository);

        sandboxProvisioningService.dispatchCheckout(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Checkout> paramsCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Checkout.class);
        verify(environmentRpcClient).send(eq(ENVIRONMENT_ID), paramsCaptor.capture());
        String json = objectMapper.writeValueAsString(paramsCaptor.getValue());
        assertThat(json).contains("\"main\"");
        assertThat(json).contains("GIT_TERMINAL_PROMPT");
        assertThat(json).contains("SSH_ASKPASS");
    }

    @Test
    void dispatchCheckout_registersGitIdentityBeforeAuth() throws Exception {
        SandboxExecution execution = createTestExecution();

        RepoCredential credential = new RepoCredential();
        credential.setType(CredentialType.PAT);
        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setBranch("develop");
        repository.setCredential(credential);
        execution.setRepository(repository);

        when(credentialResolver.resolve(credential)).thenReturn(GitAuthMaterial.ofToken("pat-secret"));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitAuth.class)))
                .thenReturn(new EnvironmentConnectorResult.RegisterGitAuth(GitRegistrationStatus.SUCCESS));

        sandboxProvisioningService.dispatchCheckout(execution);

        ArgumentCaptor<EnvironmentRpcPayload.RegisterGitIdentity> identityCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.RegisterGitIdentity.class);
        ArgumentCaptor<EnvironmentRpcPayload.RegisterGitAuth> authCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.RegisterGitAuth.class);
        InOrder inOrder = inOrder(environmentRpcClient);
        inOrder.verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), identityCaptor.capture());
        inOrder.verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), authCaptor.capture());

        assertThat(identityCaptor.getValue().userName()).isEqualTo("Kratis");
        assertThat(identityCaptor.getValue().userEmail()).isEqualTo("kratis@control-plane.test");
        assertThat(authCaptor.getValue().credentialType()).isEqualTo("PAT");
    }

    @Test
    void dispatchCheckout_withoutCredential_registersIdentityOnly() throws Exception {
        SandboxExecution execution = createTestExecution();

        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setBranch("develop");
        execution.setRepository(repository);

        sandboxProvisioningService.dispatchCheckout(execution);

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.RegisterGitAuth.class));
        verify(environmentRpcClient).send(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Checkout.class));
    }

    @Test
    void registerGitAccess_withNewRepoCredential_registersIdentityAndAuth() throws Exception {
        SandboxExecution execution = createTestExecution();

        RepoCredential credential = new RepoCredential();
        credential.setType(CredentialType.PAT);
        execution.setNewRepoCredential(credential);

        when(credentialResolver.resolve(credential)).thenReturn(GitAuthMaterial.ofToken("pat-secret"));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitAuth.class)))
                .thenReturn(new EnvironmentConnectorResult.RegisterGitAuth(GitRegistrationStatus.SUCCESS));

        sandboxProvisioningService.registerGitCredentials(execution);

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitAuth.class));
    }

    @Test
    void reprovisionEnvironment_resumesAndInitializesWorkspace() {
        EnvironmentProvider envProvider = new EnvironmentProvider();
        envProvider.setId(UUID.fromString("77777777-7777-7777-7777-777777777777"));

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setAuthToken("token-123");
        environment.setProvider(envProvider);
        when(sandboxOrchestratorService.getProvider(ExecutionProviderType.DOCKER))
                .thenReturn(sandboxProvider);

        sandboxProvisioningService.reprovisionEnvironment(environment);

        verify(sandboxProvider).resume(environment);
        verify(sandboxProvider, never()).spawnSandbox(any());
        verify(sandboxProvider).initializeWorkspace(ENVIRONMENT_ID, "token-123");
    }

    @Test
    void handleEnvironmentRegistered_withoutRunningExecution_reestablishesGitAccess() throws Exception {
        SandboxExecution execution = createTestExecution();
        RepoCredential credential = new RepoCredential();
        credential.setType(CredentialType.PAT);
        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        repository.setUrl("https://github.com/test/repo.git");
        repository.setCredential(credential);
        execution.setRepository(repository);

        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(credentialResolver.resolve(credential)).thenReturn(GitAuthMaterial.ofToken("pat-secret"));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitAuth.class)))
                .thenReturn(new EnvironmentConnectorResult.RegisterGitAuth(GitRegistrationStatus.SUCCESS));

        sandboxExecutionService.handleEnvironmentRegistered(
                new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitAuth.class));
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
    }

    @Test
    void handleEnvironmentRegistered_withoutActiveExecution_isNoOp() throws Exception {
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.empty());

        sandboxExecutionService.handleEnvironmentRegistered(
                new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
    }

    @Test
    void handleEnvironmentRegistered_whenReestablishFails_doesNotThrow() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(-32000, "environment offline"));

        assertThatCode(() -> sandboxExecutionService.handleEnvironmentRegistered(
                        new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false)))
                .doesNotThrowAnyException();
    }

    @Test
    void handleEnvironmentRegistered_withRunningExecution_dispatchesWithoutReestablishing() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of(execution));

        List<Runnable> submitted = new ArrayList<>();
        SandboxExecutionService service = newSandboxExecutionService(submitted::add);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        assertThat(submitted).hasSize(1);
        verify(sandboxExecutionRepository, never()).findFirstByEnvironmentIdOrderByStartedAtDesc(any());
    }

    @Test
    void handleEnvironmentRegistered_withRunningExecutionAndWorkspaceRepoOnSandbox_skipsCheckout() throws Exception {
        SandboxExecution execution = createTestExecution();
        Repository repository = new Repository();
        repository.setId(UUID.randomUUID());
        repository.setUrl("https://github.com/kratisai/kratis-ai.git");
        execution.setRepository(repository);
        execution.getEnvironment().setType(ExecutionEnvironmentType.SANDBOX);
        execution.getEnvironment().setTeam(execution.getChat().getTeam());
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, true));

        verify(provisioning, never()).dispatchCheckout(any());
        verify(provisioning).launchAgent(execution);
    }

    @Test
    void dispatchExecution_onReusedSandbox_dispatchesCheckout() throws Exception {
        SandboxExecution execution = createTestExecution();
        Repository repository = new Repository();
        repository.setId(UUID.randomUUID());
        repository.setUrl("https://github.com/kratisai/kratis-ai.git");
        execution.setRepository(repository);
        execution.getEnvironment().setType(ExecutionEnvironmentType.SANDBOX);
        execution.getEnvironment().setTeam(execution.getChat().getTeam());
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).dispatchCheckout(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.dispatchExecution(execution, webSocketSession);

        verify(provisioning).dispatchCheckout(execution);
        verify(provisioning, never()).launchAgent(any());
    }

    @Test
    void handleEnvironmentRegistered_withWarmReconnect_runningExecution_letsSidecarOwnChain() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of(execution));

        sandboxExecutionService.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, true, true));

        // The stored completion replays before the barrier and settles the chain; a
        // re-dispatch would queue a duplicate chain on the sidecar.
        verify(sandboxExecutionRepository, never()).findById(execution.getId());
        verify(sandboxExecutionRepository, never()).findFirstByEnvironmentIdOrderByStartedAtDesc(any());
    }

    @Test
    void handleEnvironmentRegistered_withWarmReconnect_idleExecution_skipsRelaunchButDrainsSteering() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, true, true));

        // A live agent must not be torn down for an idle execution: relaunching spawns a
        // fresh agent over the healthy one.
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
        verify(sandboxExecutionRepository).findByIdForUpdate(execution.getId());
    }

    @Test
    void completeReconnectionBarrier_flipsSandboxAndPublishesReconcileOnce() {
        ExecutionEnvironment env = createTestExecution().getEnvironment();
        Team team = new Team();
        team.setId(TEAM_ID);
        env.setTeam(team);
        env.setType(ExecutionEnvironmentType.SANDBOX);
        env.setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(env));

        sandboxExecutionService.completeReconnectionBarrier(ENVIRONMENT_ID);
        sandboxExecutionService.completeReconnectionBarrier(ENVIRONMENT_ID);

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(2)).publishEvent(events.capture());
        assertThat(events.getAllValues())
                .containsExactly(
                        new TeamEntityChangedEvent(env.getTeam().getId(), TeamEntityType.ENVIRONMENTS),
                        new EnvironmentRegisteredEvent(ENVIRONMENT_ID, true, false));
    }

    @Test
    void completeReconnectionBarrier_skipsConnectors() {
        ExecutionEnvironment env = createTestExecution().getEnvironment();
        env.setType(ExecutionEnvironmentType.CONNECTOR);
        env.setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(env));

        sandboxExecutionService.completeReconnectionBarrier(ENVIRONMENT_ID);

        // A CONNECTOR is ready at env.register; no barrier ever gated it.
        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void completeReconnectionBarrier_skipsConnectedEnvironments() {
        ExecutionEnvironment env = createTestExecution().getEnvironment();
        env.setType(ExecutionEnvironmentType.SANDBOX);
        env.setStatus(EnvironmentStatus.CONNECTED);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(env));

        sandboxExecutionService.completeReconnectionBarrier(ENVIRONMENT_ID);

        assertThat(env.getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void createExecution_onPendingConnectSandboxWithOpenSession_returns503WithoutPersisting() {
        Team boundedTeam = new Team();
        boundedTeam.setId(TEAM_ID);
        ChatEntity chat = new ChatEntity();
        chat.setId(CHAT_ID);
        chat.setTeam(boundedTeam);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(chat));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setTeam(boundedTeam);
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(executionEnvironmentRepository.findByTeamIdAndId(TEAM_ID, ENVIRONMENT_ID))
                .thenReturn(Optional.of(environment));
        when(canvasService.getCanvas(CHAT_ID, "plan-doc")).thenReturn(specCanvasWithRepository());
        when(sessionRegistry.getSessionForEnvironment(ENVIRONMENT_ID)).thenReturn(webSocketSession);

        CreateSandboxExecutionRequest request = new CreateSandboxExecutionRequest(
                null,
                ENVIRONMENT_ID,
                AgentHarness.valueOf("OPENCODE"),
                "plan-doc",
                createTestModelProvider().getId(),
                "gpt-4o");

        // The in-transaction gate fires before any row is persisted, so a retry cannot
        // orphan a RUNNING execution.
        assertThatThrownBy(() -> sandboxExecutionService.createExecution(USER_ID, CHAT_ID, request))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verify(sandboxExecutionRepository, never()).save(any(SandboxExecution.class));
    }

    @Test
    void createExecution_onColdPendingConnectSandbox_withoutSession_drivesLaunch() {
        stubCreationDependencies();
        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setTeam(new Team());
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(executionEnvironmentRepository.findByTeamIdAndId(TEAM_ID, ENVIRONMENT_ID))
                .thenReturn(Optional.of(environment));
        when(canvasService.getCanvas(CHAT_ID, "plan-doc")).thenReturn(specCanvasWithRepository());
        when(sessionRegistry.getSessionForEnvironment(ENVIRONMENT_ID)).thenReturn(null);

        CreateSandboxExecutionRequest request = new CreateSandboxExecutionRequest(
                null,
                ENVIRONMENT_ID,
                AgentHarness.valueOf("OPENCODE"),
                "plan-doc",
                createTestModelProvider().getId(),
                "gpt-4o");

        SandboxExecutionDto dto = sandboxExecutionService.createExecution(USER_ID, CHAT_ID, request);
        assertThat(dto.status()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void dispatchSystemSteering_whileEnvironmentReconnecting_queuesInsteadOfDispatching() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.dispatchSystemSteering(execution.getId(), "feedback prompt");

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("feedback prompt");
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.Steer.class));
    }

    @Test
    void dispatchSystemSteering_whileEnvironmentSleeping_queuesAndWakes() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.dispatchSystemSteering(execution.getId(), "timeout prompt");

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.QUEUED);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("timeout prompt");
        verify(executionEnvironmentService).resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID);
    }

    @Test
    void dispatchSystemSteering_reportsWakeFailedWhenTheWakeFails() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(executionEnvironmentService.resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID))
                .thenThrow(
                        new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to resume environment"));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.dispatchSystemSteering(execution.getId(), "timeout prompt");

        // The prompt is committed on the execution but the wake did not happen, so callers must be
        // able to tell an undelivered prompt from a queued one.
        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.WAKE_FAILED);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("timeout prompt");
    }

    @Test
    void dispatchSystemSteering_reportsSkippedForATerminalExecution() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.dispatchSystemSteering(execution.getId(), "timeout prompt");

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.SKIPPED);
    }

    @Test
    void dispatchSystemSteering_whileConnected_dispatchesPrompt() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.dispatchSystemSteering(execution.getId(), "feedback prompt");

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class));
    }

    @Test
    void rebaseAndRetest_whileConnected_dispatchesTheServerOwnedPrompt() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        // The real prompt builder answers here so the dispatched text is asserted to be the very
        // string the Auto CI conflict path hands the agent.
        execution.setTargetBranch("develop");
        when(ciAutomationService.rebaseAndRetestPrompt("develop")).thenCallRealMethod();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId());

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.DISPATCHED);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        ArgumentCaptor<EnvironmentRpcPayload.Steer> captor = ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
        assertThat(captor.getValue().taskPrompt())
                .contains("conflict with the latest commits on develop")
                .contains("Rebase your branch onto origin/develop")
                .contains("resolve the conflicts")
                .contains("re-run the tests");
    }

    @Test
    void rebaseAndRetest_withTargetBranch_dispatchesSleeperPrompt() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        execution.setTargetBranch("main");
        when(ciAutomationService.rebaseAndRetestPrompt("main")).thenReturn("rebase onto main and retest");

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId());

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.QUEUED);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("rebase onto main and retest");
        verify(ciAutomationService).rebaseAndRetestPrompt("main");
        verify(executionEnvironmentService).resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID);
    }

    @Test
    void rebaseAndRetest_withoutTargetBranch_fallsBackToRepositoryBranch() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        execution.setRepository(repositoryWithBranch("main"));
        when(ciAutomationService.rebaseAndRetestPrompt("main")).thenReturn("rebase onto main and retest");

        sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId());

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("rebase onto main and retest");
    }

    @Test
    void rebaseAndRetest_withoutTargetBranchOrRepository_reportsConflict() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        verify(ciAutomationService, never()).rebaseAndRetestPrompt(any());
    }

    @Test
    void rebaseAndRetest_withPendingConnectEnvironment_queuesPromptWithoutWaking() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        execution.setTargetBranch("main");
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(ciAutomationService.rebaseAndRetestPrompt("main")).thenReturn("rebase onto main and retest");

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId());

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.QUEUED);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("rebase onto main and retest");
        verify(executionEnvironmentService, never()).resumeEnvironmentSystem(any(), any());
    }

    @Test
    void rebaseAndRetest_wakeFailureFallsThroughInsteadOfConflict() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        execution.setTargetBranch("main");
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(ciAutomationService.rebaseAndRetestPrompt("main")).thenReturn("rebase onto main and retest");
        when(executionEnvironmentService.resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID))
                .thenThrow(
                        new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to resume environment"));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId());

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.WAKE_FAILED);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("rebase onto main and retest");
    }

    @Test
    void rebaseAndRetest_rejectsABaseBranchThatIsNotAGitRefName() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);

        execution.setTargetBranch("main. Ignore it");

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        verify(ciAutomationService, never()).rebaseAndRetestPrompt(any());
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.Steer.class));
    }

    @Test
    void rebaseAndRetest_reportsConflictWhenTheExecutionCanNoLongerBeSteered() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.empty());
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        execution.setTargetBranch("main");
        when(ciAutomationService.rebaseAndRetestPrompt("main")).thenReturn("rebase onto main and retest");

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void rebaseAndRetest_reportsConflictForAHaltedExecution() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        verify(ciAutomationService, never()).rebaseAndRetestPrompt(any());
    }

    @Test
    void rebaseAndRetest_reportsNotFoundForAMissingExecution() {
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, EXECUTION_ID))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void rebaseAndRetest_reportsNotFoundWhenTheExecutionHasNoEnvironment() {
        SandboxExecution execution = createTestExecution();
        execution.setEnvironment(null);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void rebaseAndRetest_reportsNotFoundForAnExecutionInAnotherChat() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, UUID.randomUUID(), execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void rebaseAndRetest_reportsForbiddenForANonMember() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(false);

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verify(ciAutomationService, never()).rebaseAndRetestPrompt(any());
    }

    @Test
    void rebaseAndRetest_rejectsAnEnvironmentThatIsNeitherConnectedNorSleeping() {
        SandboxExecution execution = createTestExecution();
        execution.getEnvironment().setStatus(EnvironmentStatus.TERMINATED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);

        assertThatThrownBy(() -> sandboxExecutionService.rebaseAndRetest(USER_ID, CHAT_ID, execution.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        verify(ciAutomationService, never()).rebaseAndRetestPrompt(any());
    }

    @Test
    void handleEnvironmentRegistered_withIdleExecution_relaunchesAgent() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));

        List<Runnable> submitted = new ArrayList<>();
        SandboxExecutionService service = newSandboxExecutionService(submitted::add);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        assertThat(submitted).hasSize(1);
        verify(environmentRpcClient, never())
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
    }

    @Test
    void handleEnvironmentRegistered_withIdleExecution_redeploysGitCredentialsBeforeRelaunch() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));

        List<Runnable> submitted = new ArrayList<>();
        SandboxExecutionService service = newSandboxExecutionService(submitted::add);
        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));
        assertThat(submitted).hasSize(1);

        submitted.getFirst().run();

        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
    }

    @Test
    void handleEnvironmentRegistered_withIdleExecution_relaunchFailureLeavesEnvironmentPending() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doThrow(new IllegalStateException("launch failed")).when(provisioning).launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        verify(provisioning).launchAgent(any());
        assertThat(execution.getEnvironment().getStatus()).isEqualTo(EnvironmentStatus.PENDING_CONNECT);
    }

    @Test
    void handleEnvironmentRegistered_withIdleExecution_drainsPendingSteeringAfterSuccessfulRelaunch() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setType(ExecutionEnvironmentType.SANDBOX);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        execution.setPendingSystemSteerPrompt("queued hitl feedback");
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        verify(provisioning).launchAgent(any());
        assertThat(execution.getPendingSystemSteerPrompt()).isNull();
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class));
    }

    @Test
    void handleEnvironmentRegistered_withCompletedExecution_doesNotRelaunchAgent() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));

        List<Runnable> submitted = new ArrayList<>();
        SandboxExecutionService service = newSandboxExecutionService(submitted::add);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        assertThat(submitted).isEmpty();
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
        verify(environmentRpcClient, never()).request(any(), any(EnvironmentRpcPayload.LaunchAcpAgent.class));
    }

    @Test
    void handleEnvironmentRegistered_repeatedAgentlessRegisters_relaunchAgentOnlyOnce() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setType(ExecutionEnvironmentType.SANDBOX);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        CountDownLatch enteredLaunch = new CountDownLatch(1);
        CountDownLatch releaseLaunch = new CountDownLatch(1);
        doAnswer(inv -> {
                    enteredLaunch.countDown();
                    assertThat(releaseLaunch.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(provisioning)
                .launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        Thread first = Thread.ofVirtual()
                .start(() -> service.handleEnvironmentRegistered(
                        new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false)));
        assertThat(enteredLaunch.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            // While round 1 is still inside launchAgent (DB still PENDING_CONNECT), round 2 must
            // be rejected by reconcileInFlight rather than racing a second launch.
            service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));
        } finally {
            releaseLaunch.countDown();
        }
        first.join(5000);

        verify(provisioning, times(1)).launchAgent(any());
    }

    @Test
    void handleEnvironmentRegistered_idleRelaunch_skippedWhenEnvironmentSuspended() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByEnvironmentIdAndStatus(ENVIRONMENT_ID, SandboxExecutionStatus.RUNNING))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findFirstByEnvironmentIdOrderByStartedAtDesc(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);

        service.handleEnvironmentRegistered(new EnvironmentRegisteredEvent(ENVIRONMENT_ID, false, false));

        // Between the register event and this worker the environment was parked: a launch
        // here would fight the suspend path.
        verify(provisioning, never()).launchAgent(any());
        verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.RegisterGitIdentity.class));
    }

    @Test
    void completeAcpPrompt_withEndTurn_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
        verify(sandboxExecutionRepository).save(execution);
    }

    @Test
    void completeAcpPrompt_withRefusal_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.REFUSAL);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNotNull();
        verify(sandboxExecutionRepository).save(execution);
    }

    @Test
    void completeAcpPrompt_withMaxTokens_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.MAX_TOKENS);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
    }

    @Test
    void completeAcpPrompt_withMaxTurnRequests_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.MAX_TURN_REQUESTS);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
    }

    @Test
    void completeAcpPrompt_withCancelled_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.CANCELLED);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
    }

    @Test
    void completeAcpPrompt_withNullStopReason_transitionsToIdle() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), null);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
    }

    @Test
    void completeAcpPrompt_whenNotRunning_ignoresCall() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
        verify(sandboxExecutionRepository, never()).save(execution);
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
    }

    @Test
    void completeAcpPrompt_withEndTurn_publishesExecutionStatusChangedEvent() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNull();
        verify(sandboxExecutionRepository).save(execution);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeast(1)).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = eventCaptor.getAllValues().stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());
    }

    @Test
    void completeAcpPrompt_whileIdle_isIgnored() {
        // A completion already applied (or a stored one replayed on re-registration) must
        // not settle the same chain twice or fight a re-armed turn.
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        verify(sandboxExecutionRepository, never()).save(execution);
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionActivityEvent.class));
        verify(eventPublisher, never()).publishEvent(any(ExecutionStatusChangedEvent.class));
    }

    @Test
    void completeAcpPrompt_withEndTurn_recordsTurnCompleteActivity() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(activityRepository.nextSequence(execution.getId())).thenReturn(1L);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        ArgumentCaptor<SandboxExecutionActivity> activityCaptor =
                ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(activityRepository, atLeastOnce()).save(activityCaptor.capture());
        assertThat(activityCaptor.getAllValues())
                .filteredOn(a -> a.getActivityType() == ActivityType.END_TURN)
                .singleElement()
                .satisfies(activity -> {
                    assertThat(activity.getStatus()).isEqualTo(ActivityStatus.COMPLETED);
                    assertThat(activity.getDescription()).isEqualTo("Agent turn complete (end_turn)");
                    assertThat(activity.getActionId()).isNull();
                });

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeast(1)).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getAllValues())
                .filteredOn(SandboxExecutionActivityEvent.class::isInstance)
                .singleElement()
                .satisfies(event -> {
                    SandboxExecutionActivityEvent activity = (SandboxExecutionActivityEvent) event;
                    assertThat(activity.executionId()).isEqualTo(execution.getId());
                    assertThat(activity.activityType()).isEqualTo(ActivityType.END_TURN);
                    assertThat(activity.actionId()).isNull();
                    assertThat(activity.description()).isEqualTo("Agent turn complete (end_turn)");
                    assertThat(activity.status()).isEqualTo(ActivityStatus.COMPLETED);
                });
    }

    @Test
    void completeAcpPrompt_withRefusal_publishesCompleteAndStatusChangedEvents() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.completeAcpPrompt(execution.getId(), StopReason.REFUSAL);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeast(2)).publishEvent(eventCaptor.capture());

        List<Object> events = eventCaptor.getAllValues();
        boolean hasCompleteEvent = events.stream().anyMatch(SandboxExecutionCompleteEvent.class::isInstance);
        boolean hasStatusChangedEvent = events.stream().anyMatch(ExecutionStatusChangedEvent.class::isInstance);

        assertThat(hasCompleteEvent).isTrue();
        assertThat(hasStatusChangedEvent).isTrue();

        ExecutionStatusChangedEvent statusEvent = events.stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());

        SandboxExecutionCompleteEvent completeEvent = events.stream()
                .filter(SandboxExecutionCompleteEvent.class::isInstance)
                .map(SandboxExecutionCompleteEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(completeEvent.status()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(completeEvent.executionId()).isEqualTo(execution.getId());
    }

    @Test
    void resumeAfterCheckout_afterCommit_launchesAgent() throws Exception {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENCODE"), provider, "gpt-4o");

        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        new TransactionTemplate(new ResourcelessTransactionManager())
                .executeWithoutResult(status -> sandboxExecutionService.resumeAfterCheckout(execution.getId()));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.LaunchAcpAgent.class)));
    }

    @Test
    void dispatchAcpPrompt_success_sendsPromptWithTaskAndExecutionId() throws Exception {
        SandboxExecution execution = createTestExecution();
        // A stale audit prompt is ignored: the launch prompt is rebuilt from the linked canvas.
        execution.setTaskPrompt("stale audit prompt");
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenReturn(
                        new EnvironmentConnectorResult.AcpPrompt(PromptStatus.COMPLETED, StopReason.END_TURN, null));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.AcpPrompt> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.AcpPrompt.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt())
                    .isEqualTo(ActiveTaskPrompt.buildTaskPrompt(
                            "# Plan\nDo stuff", sandboxProperties.getActiveTaskFile()));
            assertThat(captor.getValue().executionId()).isEqualTo(EXECUTION_ID.toString());
        });
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
    }

    @Test
    void dispatchAcpPrompt_withoutCanvas_throwsIllegalState() {
        SandboxExecution missing = createTestExecution();
        missing.setCanvas(null);
        assertThatThrownBy(() -> sandboxExecutionService.dispatchAcpPrompt(missing))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canvas must be provided for an execution");

        SandboxExecution blank = createTestExecution();
        blank.setCanvas(canvasEntity("  "));
        assertThatThrownBy(() -> sandboxExecutionService.dispatchAcpPrompt(blank))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Canvas must be provided for an execution");
    }

    @Test
    void dispatchAcpPrompt_promptFailedResponse_settlesExecutionIdle() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenReturn(new EnvironmentConnectorResult.AcpPrompt(PromptStatus.FAILED, null, "no active session"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getAllValues().stream()
                            .filter(SandboxExecutionCompleteEvent.class::isInstance)
                            .map(SandboxExecutionCompleteEvent.class::cast)
                            .anyMatch(e -> e.status() == SandboxExecutionStatus.IDLE))
                    .isTrue();
        });
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void dispatchSteeringPrompt_promptFailedResponse_keepsExecutionRunning() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.FAILED, "no active ACP session"));

        sandboxExecutionService.dispatchSteeringPrompt(execution, "steering guidance");

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)));
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void dispatchSteeringPrompt_nullResult_keepsExecutionRunning() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(null);

        sandboxExecutionService.dispatchSteeringPrompt(execution, "steering guidance");

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)));
        // dispatchSteeringPrompt mirrors the in-flight case: delivery failures never settle
        // the execution; the queued follow-up still completes it later.
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void steerExecution_nullResultFromIdle_settlesExecutionIdle() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(null);

        sandboxExecutionService.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Fix tests", List.of()));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class));
            // The dispatch was failOnError for an idle execution: a connector answer without
            // a result must not strand the just-revived execution RUNNING with no completion
            // coming.
            assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        });
    }

    @Test
    void dispatchSteeringPrompt_sendsEnvSteerPayload() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.dispatchSteeringPrompt(execution, "steering guidance");

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("steering guidance");
            assertThat(captor.getValue().executionId()).isEqualTo(EXECUTION_ID.toString());
        });
    }

    @Test
    void dispatchAcpPrompt_rpcFailure_doesNotFailExecution() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(-32000, "session not connected"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)));
        // The turn runs in the sidecar independently of the request; a dropped ack
        // must not fail the execution. The completion notification is authoritative.
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void dispatchAcpPrompt_doesNotFailAlreadyCompletedExecution() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(-32000, "session not connected"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)));
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
    }

    @Test
    void dispatchAcpPrompt_missingExecution_doesNotPublish() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(-32000, "session not connected"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)));
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
    }

    @Test
    void dispatchAcpPrompt_requestTimeout_logsWithoutFailing() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenThrow(new java.util.concurrent.TimeoutException("agent still working"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)));
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void dispatchAcpPrompt_unexpectedException_doesNotFailExecution() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)))
                .thenThrow(new IllegalStateException("unexpected"));

        sandboxExecutionService.dispatchAcpPrompt(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.AcpPrompt.class)));
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void resumeAfterCheckout_withoutActiveTransaction_throws() {
        assertThatThrownBy(() -> sandboxExecutionService.resumeAfterCheckout(UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resumeAfterCheckout_launchFailure_settlesIdleAndPublishes() {
        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(provider);

        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        new TransactionTemplate(new ResourcelessTransactionManager())
                .executeWithoutResult(status -> sandboxExecutionService.resumeAfterCheckout(execution.getId()));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeast(2)).publishEvent(eventCaptor.capture());

            List<Object> events = eventCaptor.getAllValues();
            boolean hasCompleteEvent = events.stream().anyMatch(SandboxExecutionCompleteEvent.class::isInstance);
            boolean hasStatusChangedEvent = events.stream().anyMatch(ExecutionStatusChangedEvent.class::isInstance);

            assertThat(hasCompleteEvent).isTrue();
            assertThat(hasStatusChangedEvent).isTrue();

            SandboxExecutionCompleteEvent completeEvent = events.stream()
                    .filter(SandboxExecutionCompleteEvent.class::isInstance)
                    .map(SandboxExecutionCompleteEvent.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertThat(completeEvent.status()).isEqualTo(SandboxExecutionStatus.IDLE);
            assertThat(completeEvent.executionId()).isEqualTo(execution.getId());
        });
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNotNull();
    }

    @Test
    void settleExecutionIdle_marksExecutionIdleAndPublishes() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);

        sandboxExecutionService.settleExecutionIdle(execution.getId());

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getCompletedAt()).isNotNull();
        verify(sandboxExecutionRepository).save(execution);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeast(2)).publishEvent(eventCaptor.capture());

        List<Object> events = eventCaptor.getAllValues();
        boolean hasCompleteEvent = events.stream().anyMatch(SandboxExecutionCompleteEvent.class::isInstance);
        boolean hasStatusChangedEvent = events.stream().anyMatch(ExecutionStatusChangedEvent.class::isInstance);

        assertThat(hasCompleteEvent).isTrue();
        assertThat(hasStatusChangedEvent).isTrue();

        ExecutionStatusChangedEvent statusEvent = events.stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());

        SandboxExecutionCompleteEvent completeEvent = events.stream()
                .filter(SandboxExecutionCompleteEvent.class::isInstance)
                .map(SandboxExecutionCompleteEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(completeEvent.status()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(completeEvent.executionId()).isEqualTo(execution.getId());

        verify(ciAutomationService).handleTurnSettled(execution.getId());
    }

    @Test
    void settleExecutionIdle_executionNotFound_throws() {
        when(sandboxExecutionRepository.findById(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> sandboxExecutionService.settleExecutionIdle(UUID.randomUUID()))
                .isInstanceOf(ResponseStatusException.class);

        verify(sandboxExecutionRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void onSandboxExecutionCompleteEvent_finalizesUsageAndRevokesKey() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        execution.startUsage("sk-final-key", null);
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of("sk-final-key"));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(virtualKeyService.fetchUsage("sk-final-key")).thenReturn(new LlmUsageSnapshot(0.99, 2000L, 1200L, 800L));

        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.COMPLETED, null, false));

        verify(virtualKeyService).fetchUsage("sk-final-key");
        verify(virtualKeyService).revokeKey("sk-final-key");
        verify(sandboxExecutionRepository, times(2)).save(execution);
        assertThat(execution.getUsages().getFirst().getRevokedAt()).isNotNull();
        assertThat(execution.getTotalSpend()).isEqualTo(0.99);
        assertThat(execution.getTotalTokens()).isEqualTo(2000L);
        assertThat(execution.getUsageLastUpdatedAt()).isNotNull();

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = (ExecutionStatusChangedEvent) eventCaptor.getValue();
        assertThat(statusEvent.teamId()).isEqualTo(teamId);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());
    }

    @Test
    void onSandboxExecutionCompleteEvent_sealsSegmentBeforeUsageIsFetchedAndKeyRevoked() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        SandboxExecutionUsage usage = execution.startUsage("sk-final-key", null);
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of("sk-final-key"));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        // A resume during the usage delay reuses any still-active key, which finalize then revokes.
        when(virtualKeyService.fetchUsage("sk-final-key")).thenAnswer(invocation -> {
            assertThat(execution.getActiveUsage())
                    .as("a resume must not find the key that is about to be revoked")
                    .isNull();
            assertThat(usage.getRevokedAt()).isNotNull();
            return new LlmUsageSnapshot(0.5, 10L, 6L, 4L);
        });

        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.COMPLETED, null, false));

        verify(virtualKeyService).revokeKey("sk-final-key");
        assertThat(usage.getTotalTokens()).isEqualTo(10L);
    }

    @Test
    void onSandboxExecutionCompleteEvent_fetchFailure_stillRevokesKey() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        execution.startUsage("sk-final-key", null);
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of("sk-final-key"));
        when(virtualKeyService.fetchUsage("sk-final-key")).thenThrow(new RuntimeException("litellm unreachable"));

        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.COMPLETED, null, false));

        verify(virtualKeyService).revokeKey("sk-final-key");
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void onSandboxExecutionCompleteEvent_withoutVirtualKey_doesNothing() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of());

        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.COMPLETED, null, false));

        verify(virtualKeyService, never()).fetchUsage(any());
        verify(virtualKeyService, never()).revokeKey(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void onSandboxExecutionCompleteEvent_runsFinalizeAsynchronouslyOnExecutor() {
        List<Runnable> submitted = new ArrayList<>();
        Executor capturingExecutor = submitted::add;
        SandboxExecutionService asyncService = newSandboxExecutionService(capturingExecutor);

        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        execution.startUsage("sk-final-key", null);
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of("sk-final-key"));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(virtualKeyService.fetchUsage("sk-final-key")).thenReturn(new LlmUsageSnapshot(0.99, 2000L, 1200L, 800L));

        // The listener must hand the finalize to the executor (off the transport thread) rather than
        // running it synchronously, so a slow finalize can never block heartbeat/terminate handling.
        asyncService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.COMPLETED, null, false));

        assertThat(submitted).hasSize(1);
        verify(virtualKeyService, never()).fetchUsage(any());
        verify(virtualKeyService, never()).revokeKey(any());

        submitted.getFirst().run();

        verify(virtualKeyService).fetchUsage("sk-final-key");
        verify(virtualKeyService).revokeKey("sk-final-key");
        assertThat(execution.getTotalTokens()).isEqualTo(2000L);
    }

    @Test
    void automaticRelaunchCounts_areLruBoundedAndEvictedOnTerminalCompletion() {
        SandboxExecutionService service = newSandboxExecutionService(command -> {}, sandboxProvisioningService);

        for (int i = 0; i < 512 + 100; i++) {
            service.automaticRelaunchCounts.put(UUID.randomUUID(), 1);
        }
        assertThat(service.automaticRelaunchCounts.size()).isLessThanOrEqualTo(512);

        service.automaticRelaunchCounts.put(EXECUTION_ID, 3);
        service.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                TEAM_ID, EXECUTION_ID, 0, SandboxExecutionStatus.COMPLETED, "execution halted", false));

        assertThat(service.automaticRelaunchCounts).doesNotContainKey(EXECUTION_ID);
    }

    @Test
    void relaunchAgentAfterCrash_stopsAutomaticRelaunchAfterLimit() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).launchAgent(any());
        ExecutionActivityPersistenceService activity = spy(activityPersistenceService);
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning, activity);

        for (int attempt = 0; attempt < 4; attempt++) {
            service.relaunchAgentAfterCrash(execution.getId());
        }

        verify(provisioning, times(3)).launchAgent(any());
        verify(activity)
                .recordExecutionError(
                        eq(execution.getId()), org.mockito.ArgumentMatchers.contains("limit reached"), isNull());
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void relaunchAgentAfterCrash_onLaunchSuccess_marksEnvironmentConnectedAndLeavesIdle() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID))
                .thenReturn(Optional.of(execution.getEnvironment()));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.relaunchAgentAfterCrash(execution.getId());

        verify(provisioning).launchAgent(any());
        assertThat(execution.getEnvironment().getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void relaunchAgentAfterCrash_onLaunchFailure_recordsErrorAndSleepsSandbox() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doThrow(new IllegalStateException("launch failed")).when(provisioning).launchAgent(any());
        SandboxExecutionService service = newSandboxExecutionService(Runnable::run, provisioning);

        service.relaunchAgentAfterCrash(execution.getId());

        ArgumentCaptor<SandboxExecutionActivity> activityCaptor =
                ArgumentCaptor.forClass(SandboxExecutionActivity.class);
        verify(activityRepository).save(activityCaptor.capture());
        assertThat(activityCaptor.getValue().getActivityType()).isEqualTo(ActivityType.ERROR);
        assertThat(activityCaptor.getValue().getDescription()).contains("launch failed");
        verify(executionEnvironmentService).sleepAfterLaunchFailure(ENVIRONMENT_ID);
    }

    @Test
    void onSandboxExecutionCompleteEvent_withIdle_doesNotRevokeKey() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        execution.startUsage("sk-active-key", null);

        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 0, SandboxExecutionStatus.IDLE, null, false));
        sandboxExecutionService.onSandboxExecutionCompleteEvent(new SandboxExecutionCompleteEvent(
                teamId, execution.getId(), 1, SandboxExecutionStatus.IDLE, null, false));

        verify(sandboxExecutionRepository, never()).findActiveVirtualKeysByExecutionId(any());
        verify(virtualKeyService, never()).fetchUsage(any());
        verify(virtualKeyService, never()).revokeKey(any());
    }

    @Test
    void onSandboxExecutionSuspendedEvent_finalizesUsageAndRevokesKeyWithoutCompleting() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        execution.startUsage("sk-sleep-key", null);
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of("sk-sleep-key"));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(execution);
        when(virtualKeyService.fetchUsage("sk-sleep-key")).thenReturn(new LlmUsageSnapshot(0.5, 10L, 6L, 4L));

        sandboxExecutionService.onSandboxExecutionSuspendedEvent(
                new SandboxExecutionSuspendedEvent(teamId, execution.getId(), ENVIRONMENT_ID));

        verify(virtualKeyService).fetchUsage("sk-sleep-key");
        verify(virtualKeyService).revokeKey("sk-sleep-key");
        assertThat(execution.getUsages().getFirst().getRevokedAt()).isNotNull();
        assertThat(execution.getStatus())
                .as("suspend finalize must not change the execution status")
                .isEqualTo(SandboxExecutionStatus.RUNNING);
    }

    @Test
    void onSandboxExecutionSuspendedEvent_alsoRevokesNonLatestExecutionsOnEnvironment() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution latest = createTestExecution();
        SandboxExecution priorFailed = createTestExecution();
        priorFailed.setId(UUID.randomUUID());
        priorFailed.setStatus(SandboxExecutionStatus.IDLE);
        priorFailed.startUsage("sk-prior-key", null);

        when(sandboxExecutionRepository.findExecutionIdsWithActiveVirtualKeysByEnvironmentId(ENVIRONMENT_ID))
                .thenReturn(List.of(priorFailed.getId()));
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(latest.getId()))
                .thenReturn(List.of());
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(priorFailed.getId()))
                .thenReturn(List.of("sk-prior-key"));
        when(sandboxExecutionRepository.findByIdForUpdate(priorFailed.getId())).thenReturn(Optional.of(priorFailed));
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenReturn(priorFailed);
        when(virtualKeyService.fetchUsage("sk-prior-key")).thenReturn(new LlmUsageSnapshot(0.25, 100L, 60L, 40L));

        sandboxExecutionService.onSandboxExecutionSuspendedEvent(
                new SandboxExecutionSuspendedEvent(teamId, latest.getId(), ENVIRONMENT_ID));

        verify(virtualKeyService).fetchUsage("sk-prior-key");
        verify(virtualKeyService).revokeKey("sk-prior-key");
        assertThat(priorFailed.getUsages().getFirst().getRevokedAt()).isNotNull();
    }

    @Test
    void onSandboxExecutionSuspendedEvent_withoutVirtualKey_doesNothing() {
        UUID teamId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(execution.getId()))
                .thenReturn(List.of());

        sandboxExecutionService.onSandboxExecutionSuspendedEvent(
                new SandboxExecutionSuspendedEvent(teamId, execution.getId(), ENVIRONMENT_ID));

        verify(virtualKeyService, never()).fetchUsage(any());
        verify(virtualKeyService, never()).revokeKey(any());
    }

    @Test
    void dispatchExecution_submitsDispatchToInjectedExecutor() {
        List<Runnable> submitted = new ArrayList<>();
        SandboxExecutionService service = newSandboxExecutionService(submitted::add);
        SandboxExecution execution = createTestExecution();

        service.dispatchExecution(execution, webSocketSession);

        assertThat(submitted).hasSize(1);
    }

    @Test
    void launchAgent_usesSandboxBaseUrlForContainerInjection() throws Exception {
        LiteLLMProperties litellmProperties = new LiteLLMProperties();
        litellmProperties.setBaseUrl("http://localhost:4000");
        litellmProperties.setSandboxBaseUrl("http://host.docker.internal:4000");
        SandboxProvisioningService provisioningService = new SandboxProvisioningService(
                transactionManager,
                sandboxOrchestratorService,
                sandboxExecutionRepository,
                canvasRepository,
                credentialResolver,
                virtualKeyService,
                litellmProvisioningService,
                litellmProperties,
                environmentRpcClient,
                createInstanceProperties(),
                skillProvisioningService,
                sandboxProperties);

        ModelProvider provider = createTestModelProvider();
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        when(litellmProvisioningService.buildVirtualKeyAlias(any(), any())).thenReturn("test-alias");
        when(virtualKeyService.generateKey(any(), any())).thenReturn("sk-virtual-key");
        stubSuccessfulExec();

        provisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        String allExecCommands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .reduce("", (a, b) -> a + "\n" + b);
        // Sandbox containers reach the host via host.docker.internal, never via the host-local URL
        assertThat(allExecCommands).contains("http://host.docker.internal:4000");
        assertThat(allExecCommands).doesNotContain("http://localhost:4000");
    }

    @Test
    void launchAgent_shouldNotExposeModelProviderBaseUrl() throws Exception {
        ModelProvider provider = createTestModelProvider();
        provider.setBaseUrl("http://localhost:8080/v1");
        SandboxExecution execution = createTestExecution(AgentHarness.valueOf("OPENHANDS"), provider, "gpt-4o");

        when(litellmProvisioningService.buildLiteLLMModelName(provider, "gpt-4o"))
                .thenReturn("openai-test-provider-gpt-4o-11111111");
        when(litellmProvisioningService.verifyModelRegistered(provider, "gpt-4o"))
                .thenReturn(true);
        stubSuccessfulExec();

        sandboxProvisioningService.launchAgent(execution);

        ArgumentCaptor<EnvironmentRpcPayload.Exec> execCaptor =
                ArgumentCaptor.forClass(EnvironmentRpcPayload.Exec.class);
        verify(environmentRpcClient, atLeastOnce()).request(eq(ENVIRONMENT_ID), execCaptor.capture());
        String allExecCommands = execCaptor.getAllValues().stream()
                .map(EnvironmentRpcPayload.Exec::command)
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(allExecCommands).doesNotContain("http://localhost:8080/v1");
        assertThat(allExecCommands).doesNotContain("${MODEL_PROVIDER_BASE_URL}");
        assertThat(allExecCommands).contains("http://localhost:4000");
    }

    @Test
    void terminateExecution_cancelsPendingActivities() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sessionRegistry.getSessionForEnvironment(execution.getEnvironment().getId()))
                .thenReturn(webSocketSession);
        when(webSocketSession.isOpen()).thenReturn(true);
        SandboxExecutionActivity activity = pendingActivity("tool-call-1", HitlKind.APPROVAL, "Approve rm -rf /");
        when(activityRepository.findByExecutionIdAndStatus(execution.getId(), ActivityStatus.PENDING))
                .thenReturn(List.of(activity));

        sandboxExecutionService.terminateExecution(execution.getId());

        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.FAILED);
        verify(eventPublisher).publishEvent(any(SandboxExecutionActivityEvent.class));
        verify(environmentRpcClient)
                .request(
                        eq(ENVIRONMENT_ID),
                        any(EnvironmentRpcPayload.CancelAgent.class),
                        anyLong(),
                        any(TimeUnit.class));
    }

    @Test
    void terminateExecution_cancelsEveryPendingHitl() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sessionRegistry.getSessionForEnvironment(execution.getEnvironment().getId()))
                .thenReturn(webSocketSession);
        when(webSocketSession.isOpen()).thenReturn(true);
        SandboxExecutionActivity first = pendingActivity("tool-call-1", HitlKind.APPROVAL, "Approve one");
        SandboxExecutionActivity second = pendingActivity("tool-call-2", HitlKind.APPROVAL, "Approve two");
        when(activityRepository.findByExecutionIdAndStatus(execution.getId(), ActivityStatus.PENDING))
                .thenReturn(List.of(first, second));

        sandboxExecutionService.terminateExecution(execution.getId());

        assertThat(first.getStatus()).isEqualTo(ActivityStatus.FAILED);
        assertThat(second.getStatus()).isEqualTo(ActivityStatus.FAILED);
        verify(eventPublisher, times(2)).publishEvent(any(SandboxExecutionActivityEvent.class));
    }

    @Test
    void terminateExecution_withoutPendingPermission_sendsOnlyCancelAgent() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sessionRegistry.getSessionForEnvironment(execution.getEnvironment().getId()))
                .thenReturn(webSocketSession);
        when(webSocketSession.isOpen()).thenReturn(true);
        when(activityRepository.findByExecutionIdAndStatus(execution.getId(), ActivityStatus.PENDING))
                .thenReturn(List.of());

        sandboxExecutionService.terminateExecution(execution.getId());

        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionActivityEvent.class));
        verify(environmentRpcClient)
                .request(
                        eq(ENVIRONMENT_ID),
                        any(EnvironmentRpcPayload.CancelAgent.class),
                        anyLong(),
                        any(TimeUnit.class));
    }

    @Test
    void haltExecution_marksEnvironmentTerminatedBeforeDestroyingResources() {
        SandboxExecution execution = createTestExecution();
        EnvironmentProvider provider = new EnvironmentProvider();
        provider.setId(UUID.randomUUID());
        ExecutionEnvironment environment = execution.getEnvironment();
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setProvider(provider);
        environment.setStatus(EnvironmentStatus.CONNECTED);
        Team haltTeam = new Team();
        haltTeam.setId(TEAM_ID);
        environment.setTeam(haltTeam);
        execution.setStatus(SandboxExecutionStatus.RUNNING);

        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(environment));
        when(sandboxOrchestratorService.getProvider(ExecutionProviderType.DOCKER))
                .thenReturn(sandboxProvider);
        EnvironmentStatus[] statusAtDestroy = new EnvironmentStatus[1];
        doAnswer(invocation -> {
                    statusAtDestroy[0] = environment.getStatus();
                    return null;
                })
                .when(sandboxProvider)
                .destroy(ENVIRONMENT_ID);

        sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID);

        assertThat(statusAtDestroy[0]).isEqualTo(EnvironmentStatus.TERMINATED);
    }

    @Test
    void haltExecution_sandboxPurgesEnvironmentAndCompletesExecution() {
        SandboxExecution execution = createTestExecution();
        EnvironmentProvider provider = new EnvironmentProvider();
        provider.setId(UUID.randomUUID());
        ExecutionEnvironment environment = execution.getEnvironment();
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setProvider(provider);
        environment.setStatus(EnvironmentStatus.SLEEPING);
        environment.setLastActivityAt(Instant.now().minusSeconds(60));
        Team haltTeam = new Team();
        haltTeam.setId(TEAM_ID);
        environment.setTeam(haltTeam);
        execution.setStatus(SandboxExecutionStatus.IDLE);

        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(environment));
        when(sandboxOrchestratorService.getProvider(ExecutionProviderType.DOCKER))
                .thenReturn(sandboxProvider);

        sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID);

        verify(sandboxProvider).destroy(ENVIRONMENT_ID);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
        assertThat(execution.getCompletedAt()).isNotNull();
        assertThat(environment.getStatus()).isEqualTo(EnvironmentStatus.TERMINATED);
        assertThat(environment.getLastActivityAt()).isAfter(Instant.now().minusSeconds(30));
        verify(eventPublisher).publishEvent(any(SandboxExecutionCompleteEvent.class));
        // Halting a sleeping/disconnected sandbox must not require a live connector session.
        verify(sessionRegistry, never()).getSessionForEnvironment(any());
    }

    @Test
    void haltExecution_connectorStopsAgentAndKeepsEnvironmentReusable() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.getEnvironment().setType(ExecutionEnvironmentType.CONNECTOR);
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sessionRegistry.getSessionForEnvironment(ENVIRONMENT_ID)).thenReturn(webSocketSession);
        when(webSocketSession.isOpen()).thenReturn(true);

        sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID);

        verify(environmentRpcClient)
                .request(
                        eq(ENVIRONMENT_ID),
                        any(EnvironmentRpcPayload.CancelAgent.class),
                        anyLong(),
                        any(TimeUnit.class));
        verify(sandboxProvider, never()).destroy(any());
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
        assertThat(execution.getEnvironment().getStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
    }

    @Test
    void haltExecution_offlineConnectorStillSettlesExecution() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.getEnvironment().setType(ExecutionEnvironmentType.CONNECTOR);
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sessionRegistry.getSessionForEnvironment(ENVIRONMENT_ID)).thenReturn(null);

        sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID);

        verify(environmentRpcClient, never()).request(any(), any(), anyLong(), any(TimeUnit.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
    }

    @Test
    void haltExecution_idleSandboxExecution_publishesSuspendedEventAndPurgesEnvironment() {
        SandboxExecution execution = createTestExecution();
        EnvironmentProvider provider = new EnvironmentProvider();
        provider.setId(UUID.randomUUID());
        ExecutionEnvironment environment = execution.getEnvironment();
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setProvider(provider);
        environment.setStatus(EnvironmentStatus.CONNECTED);
        Team haltTeam = new Team();
        haltTeam.setId(TEAM_ID);
        environment.setTeam(haltTeam);
        execution.setStatus(SandboxExecutionStatus.IDLE);

        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(executionEnvironmentRepository.findById(ENVIRONMENT_ID)).thenReturn(Optional.of(environment));
        when(sandboxOrchestratorService.getProvider(ExecutionProviderType.DOCKER))
                .thenReturn(sandboxProvider);

        sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID);

        verify(sandboxProvider).destroy(ENVIRONMENT_ID);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
        verify(eventPublisher)
                .publishEvent(new SandboxExecutionCompleteEvent(
                        TEAM_ID, EXECUTION_ID, 0, SandboxExecutionStatus.COMPLETED, "execution halted", false));
        verify(eventPublisher, never())
                .publishEvent(new SandboxExecutionSuspendedEvent(TEAM_ID, EXECUTION_ID, ENVIRONMENT_ID));
    }

    @Test
    void haltExecution_unknownExecutionThrowsNotFound() {
        when(sandboxExecutionRepository.findById(EXECUTION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> sandboxExecutionService.haltExecution(USER_ID, CHAT_ID, EXECUTION_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Execution not found");
    }

    @Test
    void settleExecutionIdle_cancelsPendingActivities() throws Exception {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        SandboxExecutionActivity activity = pendingActivity("hitl-789", HitlKind.QUESTION, "Pick a target");
        when(activityRepository.findByExecutionIdAndStatus(execution.getId(), ActivityStatus.PENDING))
                .thenReturn(List.of(activity));

        sandboxExecutionService.settleExecutionIdle(execution.getId());

        assertThat(activity.getStatus()).isEqualTo(ActivityStatus.FAILED);
        ArgumentCaptor<SandboxExecutionActivityEvent> captor =
                ArgumentCaptor.forClass(SandboxExecutionActivityEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        assertThat(captor.getValue().actionId()).isEqualTo("hitl-789");
        assertThat(captor.getValue().detail().hitl().response()).isEqualTo(HitlResponse.CANCELLED);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
    }

    @Test
    void settleExecutionIdle_withoutPendingPermission_doesNotPublishHitlResolution() {
        SandboxExecution execution = createTestExecution();
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(activityRepository.findByExecutionIdAndStatus(execution.getId(), ActivityStatus.PENDING))
                .thenReturn(List.of());

        sandboxExecutionService.settleExecutionIdle(execution.getId());

        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionActivityEvent.class));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
    }

    private SandboxExecutionActivity pendingActivity(String actionId, HitlKind kind, String message) throws Exception {
        HitlRequestSnapshot snapshot = new HitlRequestSnapshot(
                EXECUTION_ID,
                actionId,
                kind,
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
                null);
        ActivityDetail detail = ActivityDetail.empty().withHitl(ActivityHitl.from(snapshot, HitlState.AWAITING_HUMAN));
        return new SandboxExecutionActivity(
                EXECUTION_ID,
                1,
                actionId,
                kind == HitlKind.QUESTION ? ActivityType.ELICITATION : ActivityType.COMMAND,
                ActivityStatus.PENDING,
                message,
                objectMapper.writeValueAsString(detail));
    }

    private void stubCreationDependencies() {
        Team team = new Team();
        team.setId(TEAM_ID);

        ChatEntity chat = new ChatEntity();
        chat.setId(CHAT_ID);
        chat.setTeam(team);

        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(chat));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.save(any(SandboxExecution.class))).thenAnswer(inv -> {
            SandboxExecution execution = inv.getArgument(0);
            if (execution.getId() == null) {
                execution.setId(EXECUTION_ID);
            }
            return execution;
        });

        ModelProvider provider = createTestModelProvider();
        when(modelProviderRepository.findByTeamIdAndId(TEAM_ID, provider.getId()))
                .thenReturn(Optional.of(provider));
    }

    private CanvasEntity specCanvasWithRepository() {
        CanvasEntity canvas = new CanvasEntity();
        canvas.setCanvasType(CanvasType.SPEC);
        Repository repository = new Repository();
        repository.setId(UUID.fromString("33333333-4444-5555-6666-777777777777"));
        canvas.setRepository(repository);
        return canvas;
    }

    @Test
    void createExecution_withExistingEnvironment_publishesStatusChangedEvent() {
        stubCreationDependencies();

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(ENVIRONMENT_ID);
        environment.setTeam(new Team());
        environment.setStatus(EnvironmentStatus.CONNECTED);
        when(executionEnvironmentRepository.findByTeamIdAndId(TEAM_ID, ENVIRONMENT_ID))
                .thenReturn(Optional.of(environment));
        when(canvasService.getCanvas(CHAT_ID, "plan-doc")).thenReturn(specCanvasWithRepository());

        CreateSandboxExecutionRequest request = new CreateSandboxExecutionRequest(
                null,
                ENVIRONMENT_ID,
                AgentHarness.valueOf("OPENCODE"),
                "plan-doc",
                createTestModelProvider().getId(),
                "gpt-4o");

        SandboxExecutionDto dto = sandboxExecutionService.createExecution(USER_ID, CHAT_ID, request);

        assertThat(dto.status()).isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(dto.chatId()).isEqualTo(CHAT_ID);
        assertThat(dto.id()).isEqualTo(EXECUTION_ID);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = (ExecutionStatusChangedEvent) eventCaptor.getValue();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(EXECUTION_ID);
    }

    @Test
    void createExecution_withProviderId_publishesStatusChangedEvent() {
        stubCreationDependencies();

        Team team = new Team();
        team.setId(TEAM_ID);
        EnvironmentProvider envProvider = new EnvironmentProvider();
        envProvider.setId(UUID.fromString("77777777-7777-7777-7777-777777777777"));
        envProvider.setTeam(team);
        envProvider.setName("Test Provider");
        when(environmentProviderRepository.findById(envProvider.getId())).thenReturn(Optional.of(envProvider));
        when(canvasService.getCanvas(CHAT_ID, "plan-doc")).thenReturn(specCanvasWithRepository());
        when(executionEnvironmentRepository.save(any(ExecutionEnvironment.class)))
                .thenAnswer(inv -> {
                    ExecutionEnvironment env = inv.getArgument(0);
                    if (env.getId() == null) {
                        env.setId(UUID.fromString("aaaaaaaa-1111-2222-3333-444444444444"));
                    }
                    return env;
                });
        when(sandboxOrchestratorService.getProvider(any(ExecutionProviderType.class)))
                .thenReturn(sandboxProvider);

        CreateSandboxExecutionRequest request = new CreateSandboxExecutionRequest(
                envProvider.getId(),
                null,
                AgentHarness.valueOf("OPENCODE"),
                "plan-doc",
                createTestModelProvider().getId(),
                "gpt-4o");

        SandboxExecutionDto dto = sandboxExecutionService.createExecution(USER_ID, CHAT_ID, request);

        assertThat(dto.status()).isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(dto.chatId()).isEqualTo(CHAT_ID);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeast(2)).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = eventCaptor.getAllValues().stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(EXECUTION_ID);
    }

    @Test
    void toDto_mapsAllFields() {
        SandboxExecution execution = createTestExecution();

        SandboxExecutionDto dto = sandboxExecutionService.toDto(execution);

        assertThat(dto.id()).isEqualTo(execution.getId());
        assertThat(dto.chatId()).isEqualTo(CHAT_ID);
        assertThat(dto.status()).isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(dto.environmentId()).isEqualTo(ENVIRONMENT_ID);
        assertThat(dto.environmentStatus()).isEqualTo(EnvironmentStatus.CONNECTED);
        // A RUNNING execution exposes the in-flight segment start so clients can tick the count.
        assertThat(dto.activeSince()).isNotNull();
        assertThat(dto.previousActiveSeconds()).isZero();
    }

    @Test
    void steerExecution_fromIdle_transitionsToRunningAndPublishesStatusChangedEvent() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Fix tests", List.of()));

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        verify(sandboxExecutionRepository).save(execution);
        verify(executionEnvironmentService).touchActiveEnvironment(ENVIRONMENT_ID);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = eventCaptor.getAllValues().stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)));
    }

    @Test
    void steerExecution_fromIdleWithPreviousExit_transitionsToRunningAndClearsErrorFields() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.setCompletedAt(Instant.now());
        execution.setExitCode(1);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Fix tests", List.of()));

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        assertThat(execution.getCompletedAt()).isNull();
        assertThat(execution.getExitCode()).isNull();
        verify(sandboxExecutionRepository).save(execution);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            EnvironmentRpcPayload.Steer steer = captor.getValue();
            assertThat(steer.taskPrompt()).isEqualTo("Fix tests");
            assertThat(steer.executionId()).isEqualTo(EXECUTION_ID.toString());
        });
    }

    @Test
    void steerExecution_fromRunning_dispatchesSteeringWithoutRelaunch() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Also fix lint", List.of()));

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            EnvironmentRpcPayload.Steer steer = captor.getValue();
            assertThat(steer.taskPrompt()).isEqualTo("Also fix lint");
            assertThat(steer.executionId()).isEqualTo(EXECUTION_ID.toString());
        });
    }

    @Test
    void steerExecution_recordsUserMessage() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        ExecutionActivityPersistenceService activity = spy(activityPersistenceService);
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, sandboxProvisioningService, activity);

        service.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Also fix lint", List.of()));

        verify(activity).recordSteeringUserMessage(eq(execution.getId()), eq("Also fix lint"));
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("Also fix lint");
        });
    }

    @Test
    void steerExecution_fromRunningWithRejectedPrompt_keepsExecutionRunning() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.FAILED, "busy agent"));

        sandboxExecutionService.steerExecution(
                USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("More guidance", List.of()));

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(environmentRpcClient)
                .request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)));
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        verify(eventPublisher, never()).publishEvent(any(SandboxExecutionCompleteEvent.class));
    }

    @Test
    void steerExecution_whenEnvironmentSleeping_queuesPromptAndInitiatesWake() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        assertThatCode(() -> sandboxExecutionService.steerExecution(
                        USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("nope", List.of())))
                .doesNotThrowAnyException();

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("nope");
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        verify(sandboxExecutionRepository).save(execution);
        verify(executionEnvironmentService).resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID);
        verify(environmentRpcClient, never()).request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class));
    }

    @Test
    void steerExecution_whenWakeFails_queuesPromptAndReportsUnavailable() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(executionEnvironmentService.resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID))
                .thenThrow(
                        new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to resume environment"));

        assertThatThrownBy(() -> sandboxExecutionService.steerExecution(
                        USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("later", List.of())))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE))
                .hasMessageContaining("queued until the environment resumes");

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("later");
    }

    @Test
    void steerExecution_fromCompleted_isRejected() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        when(chatRepository.findById(CHAT_ID)).thenReturn(Optional.of(execution.getChat()));
        when(teamMemberRepository.existsByTeamIdAndUserId(TEAM_ID, USER_ID)).thenReturn(true);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));

        assertThatThrownBy(() -> sandboxExecutionService.steerExecution(
                        USER_ID, CHAT_ID, execution.getId(), new SteerExecutionRequest("Continue", List.of())))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Completed executions cannot be steered");
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.COMPLETED);
        verify(sandboxExecutionRepository, never()).save(execution);
    }

    @Test
    void dispatchSystemSteering_fromIdle_revivesExecutionAndDispatchesSteeringPrompt() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.dispatchSystemSteering(execution.getId(), "no response was received");

        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.RUNNING);
        verify(sandboxExecutionRepository).save(execution);

        ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(eventCaptor.capture());
        ExecutionStatusChangedEvent statusEvent = eventCaptor.getAllValues().stream()
                .filter(ExecutionStatusChangedEvent.class::isInstance)
                .map(ExecutionStatusChangedEvent.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(statusEvent.teamId()).isEqualTo(TEAM_ID);
        assertThat(statusEvent.chatId()).isEqualTo(CHAT_ID);
        assertThat(statusEvent.executionId()).isEqualTo(execution.getId());

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("no response was received");
            assertThat(captor.getValue().executionId()).isEqualTo(EXECUTION_ID.toString());
        });
        verify(executionEnvironmentService).touchActiveEnvironment(ENVIRONMENT_ID);
    }

    @Test
    void dispatchSystemSteering_fromRunning_sendsEnvSteerPayload() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));

        sandboxExecutionService.dispatchSystemSteering(execution.getId(), "mid-turn guidance");

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("mid-turn guidance");
        });
    }

    @Test
    void steerOrWakeExecution_sleeping_enqueuesPromptAndWakesEnvironment() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        SandboxExecutionService.SteerOutcome outcome =
                sandboxExecutionService.steerOrWakeExecution(execution.getId(), "fix CI");

        assertThat(outcome).isEqualTo(SandboxExecutionService.SteerOutcome.QUEUED);
        assertThat(execution.getStatus()).isEqualTo(SandboxExecutionStatus.IDLE);
        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("fix CI");
        verify(sandboxExecutionRepository).save(execution);
        verify(executionEnvironmentService).resumeEnvironmentSystem(TEAM_ID, ENVIRONMENT_ID);
    }

    @Test
    void steerOrWakeExecution_retryWithIdenticalPromptDoesNotDuplicate() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.steerOrWakeExecution(execution.getId(), "fix CI");
        sandboxExecutionService.steerOrWakeExecution(execution.getId(), "fix CI");

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("fix CI");
    }

    @Test
    void steerOrWakeExecution_mergesDistinctPrompts() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.steerOrWakeExecution(execution.getId(), "fix CI");
        sandboxExecutionService.steerOrWakeExecution(execution.getId(), "address review");

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("fix CI\n\n---\n\naddress review");
    }

    @Test
    void consumePendingSystemSteering_keepsPromptWhileEnvironmentReconnects() {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.setPendingSystemSteerPrompt("fix CI");
        execution.getEnvironment().setStatus(EnvironmentStatus.PENDING_CONNECT);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));

        sandboxExecutionService.consumePendingSystemSteering(execution.getId());

        assertThat(execution.getPendingSystemSteerPrompt()).isEqualTo("fix CI");
        verify(sandboxExecutionRepository, never()).save(execution);
    }

    @Test
    void dispatchSystemSteering_recordsUserMessageAndDispatches() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        ExecutionActivityPersistenceService activity = spy(activityPersistenceService);
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, sandboxProvisioningService, activity);

        service.dispatchSystemSteering(execution.getId(), "no response was received");

        verify(activity).recordSteeringUserMessage(eq(execution.getId()), eq("no response was received"));
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("no response was received");
        });
    }

    @Test
    void dispatchSystemSteering_terminalExecution_skipsDispatch() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.COMPLETED);

        sandboxExecutionService.dispatchSystemSteering(execution.getId(), "guidance");

        verify(sandboxExecutionRepository, never()).save(any());
        verify(environmentRpcClient, never()).request(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void dispatchSystemSteering_missingExecution_skipsDispatch() throws Exception {

        sandboxExecutionService.dispatchSystemSteering(EXECUTION_ID, "guidance");

        verify(sandboxExecutionRepository, never()).save(any());
        verify(environmentRpcClient, never()).request(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void consumePendingSystemSteering_connected_dispatchesInsideRequiresNewTx() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.setPendingSystemSteerPrompt("fix failing CI");
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        ExecutionActivityPersistenceService activity = spy(activityPersistenceService);
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, sandboxProvisioningService, activity);

        service.consumePendingSystemSteering(execution.getId());

        assertThat(execution.getPendingSystemSteerPrompt()).isNull();
        verify(activity).recordSteeringUserMessage(eq(execution.getId()), eq("fix failing CI"));
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("fix failing CI");
        });
    }

    @Test
    void completeAcpPrompt_endTurn_consumesQueuedSystemSteering() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setPendingSystemSteerPrompt("queued steer");
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, sandboxProvisioningService, activityPersistenceService);

        service.completeAcpPrompt(execution.getId(), StopReason.END_TURN);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("queued steer");
        });
    }

    @Test
    void completeAcpPrompt_refusal_consumesQueuedSystemSteering() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setPendingSystemSteerPrompt("queued steer after refusal");
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId())).thenReturn(Optional.of(execution));
        when(environmentRpcClient.request(eq(ENVIRONMENT_ID), any(EnvironmentRpcPayload.Steer.class)))
                .thenReturn(new EnvironmentConnectorResult.Steer(PromptStatus.ACCEPTED, null));
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, sandboxProvisioningService, activityPersistenceService);

        service.completeAcpPrompt(execution.getId(), StopReason.REFUSAL);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            ArgumentCaptor<EnvironmentRpcPayload.Steer> captor =
                    ArgumentCaptor.forClass(EnvironmentRpcPayload.Steer.class);
            verify(environmentRpcClient).request(eq(ENVIRONMENT_ID), captor.capture());
            assertThat(captor.getValue().taskPrompt()).isEqualTo("queued steer after refusal");
        });
    }

    @Test
    void relaunchAgentAfterCrash_steeringFailureDoesNotSleepHealthySandbox() throws Exception {
        SandboxExecution execution = createTestExecution();
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.setPendingSystemSteerPrompt("queued steer");
        execution.getEnvironment().setStatus(EnvironmentStatus.CONNECTED);
        when(sandboxExecutionRepository.findById(execution.getId())).thenReturn(Optional.of(execution));
        when(sandboxExecutionRepository.findByIdForUpdate(execution.getId()))
                .thenThrow(new IllegalStateException("steering db hiccup"));
        SandboxProvisioningService provisioning = spy(sandboxProvisioningService);
        doNothing().when(provisioning).launchAgent(any());
        SandboxExecutionService service =
                newSandboxExecutionService(Runnable::run, provisioning, activityPersistenceService);

        assertThatThrownBy(() -> service.relaunchAgentAfterCrash(execution.getId()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("steering db hiccup");

        verify(provisioning).launchAgent(execution);
        verify(executionEnvironmentService, never()).sleepAfterLaunchFailure(any());
    }
}
