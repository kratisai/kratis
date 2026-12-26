package com.kratisai.controlplane.service;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive;
import static org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization;

import com.kratisai.controlplane.api.restdto.CreateSandboxExecutionRequest;
import com.kratisai.controlplane.api.restdto.LatestPullRequestStatusDto;
import com.kratisai.controlplane.api.restdto.SandboxExecutionDto;
import com.kratisai.controlplane.api.restdto.SteerCommentDto;
import com.kratisai.controlplane.api.restdto.SteerExecutionRequest;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.PromptStatus;
import com.kratisai.controlplane.api.wsdto.StopReason;
import com.kratisai.controlplane.config.LiteLLMProperties;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.*;
import com.kratisai.controlplane.model.event.EnvironmentRegisteredEvent;
import com.kratisai.controlplane.model.event.ExecutionStatusChangedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionCompleteEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionSuspendedEvent;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.repository.*;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.Serial;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.WebSocketSession;

@Service
public class SandboxExecutionService {

    private static final Logger logger = LoggerFactory.getLogger(SandboxExecutionService.class);

    private static final long CANCEL_AGENT_TIMEOUT_SECONDS = 30;

    private final SandboxExecutionRepository sandboxExecutionRepository;
    private final ChatRepository chatRepository;
    private final ExecutionEnvironmentRepository executionEnvironmentRepository;
    private final EnvironmentProviderRepository environmentProviderRepository;
    private final TeamMemberRepository teamMemberRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final EnvironmentSessionRegistry sessionRegistry;
    private final CanvasService canvasService;
    private final ModelProviderRepository modelProviderRepository;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final SandboxProvisioningService sandboxProvisioningService;
    private final VirtualKeyService virtualKeyService;
    private final EnvironmentRpcClient environmentRpcClient;
    private final LiteLLMProperties litellmProperties;
    private final Executor dispatchExecutor;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final SandboxOrchestratorService sandboxOrchestratorService;
    private final SandboxProperties sandboxProperties;
    private final ObjectProvider<PullRequestAgentService> pullRequestAgentServiceProvider;
    // Provider breaks the constructor cycle with ExecutionEnvironmentService; resolved lazily
    // because every call site already holds a transaction.
    private final ObjectProvider<ExecutionEnvironmentService> executionEnvironmentServiceProvider;
    // Provider breaks the constructor cycle with CiAutomationService, which steers through this
    // service; resolved lazily on the post-commit settle path.
    private final ObjectProvider<CiAutomationService> ciAutomationServiceProvider;

    static final int MAX_AUTOMATIC_RELAUNCHES = 3;
    static final int MAX_TRACKED_AUTOMATIC_RELAUNCHES = 512;

    private final Set<UUID> automaticRelaunchInFlight = ConcurrentHashMap.newKeySet();
    final Map<UUID, Integer> automaticRelaunchCounts = Collections.synchronizedMap(new BoundedRelaunchCounts());

    // Dedupes reconcile rounds inside a single dispatchExecutor worker (same shape as
    // automaticRelaunchInFlight); scope-protected by try/finally, nothing to sweep later.
    private final Set<UUID> reconcileInFlight = ConcurrentHashMap.newKeySet();

    /** LRU-bounded so abandoned capped executions cannot grow this state forever. */
    private static final class BoundedRelaunchCounts extends LinkedHashMap<UUID, Integer> {
        @Serial
        private static final long serialVersionUID = 1L;

        BoundedRelaunchCounts() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<UUID, Integer> eldest) {
            return size() > MAX_TRACKED_AUTOMATIC_RELAUNCHES;
        }
    }

    public SandboxExecutionService(
            PlatformTransactionManager transactionManager,
            SandboxExecutionRepository sandboxExecutionRepository,
            ChatRepository chatRepository,
            ExecutionEnvironmentRepository executionEnvironmentRepository,
            EnvironmentProviderRepository environmentProviderRepository,
            TeamMemberRepository teamMemberRepository,
            ApplicationEventPublisher eventPublisher,
            EnvironmentSessionRegistry sessionRegistry,
            CanvasService canvasService,
            ModelProviderRepository modelProviderRepository,
            SandboxProvisioningService sandboxProvisioningService,
            VirtualKeyService virtualKeyService,
            EnvironmentRpcClient environmentRpcClient,
            LiteLLMProperties litellmProperties,
            @Qualifier("dispatchExecutor") Executor dispatchExecutor,
            ExecutionActivityPersistenceService activityPersistenceService,
            SandboxOrchestratorService sandboxOrchestratorService,
            SandboxProperties sandboxProperties,
            ObjectProvider<PullRequestAgentService> pullRequestAgentServiceProvider,
            ObjectProvider<ExecutionEnvironmentService> executionEnvironmentServiceProvider,
            ObjectProvider<CiAutomationService> ciAutomationServiceProvider) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTransactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.sandboxExecutionRepository = sandboxExecutionRepository;
        this.chatRepository = chatRepository;
        this.executionEnvironmentRepository = executionEnvironmentRepository;
        this.environmentProviderRepository = environmentProviderRepository;
        this.teamMemberRepository = teamMemberRepository;
        this.eventPublisher = eventPublisher;
        this.sessionRegistry = sessionRegistry;
        this.canvasService = canvasService;
        this.modelProviderRepository = modelProviderRepository;
        this.sandboxProvisioningService = sandboxProvisioningService;
        this.virtualKeyService = virtualKeyService;
        this.environmentRpcClient = environmentRpcClient;
        this.litellmProperties = litellmProperties;
        this.dispatchExecutor = dispatchExecutor;
        this.activityPersistenceService = activityPersistenceService;
        this.sandboxOrchestratorService = sandboxOrchestratorService;
        this.sandboxProperties = sandboxProperties;
        this.pullRequestAgentServiceProvider = pullRequestAgentServiceProvider;
        this.executionEnvironmentServiceProvider = executionEnvironmentServiceProvider;
        this.ciAutomationServiceProvider = ciAutomationServiceProvider;
    }

    private void requireTeamMembership(UUID userId, UUID teamId) {
        boolean isMember = teamMemberRepository.existsByTeamIdAndUserId(teamId, userId);
        if (!isMember) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of this team");
        }
    }

    private record DbResult(
            ExecutionEnvironment environment, SandboxExecution execution, boolean isNewEnvironment, String token) {}

    public SandboxExecutionDto createExecution(UUID userId, UUID chatId, CreateSandboxExecutionRequest request) {
        validateRequest(request);

        DbResult dbResult = transactionTemplate.execute(status -> {
            ChatEntity chat = chatRepository
                    .findById(chatId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat not found"));

            requireTeamMembership(userId, chat.getTeam().getId());

            CanvasEntity canvas = canvasService.getCanvas(chatId, request.canvasId());
            if (canvas == null) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "Canvas document not found: " + request.canvasId());
            }

            ExecutionEnvironment environment;
            boolean isNewEnvironment = false;
            String token = null;

            if (request.environmentId() != null) {
                environment = executionEnvironmentRepository
                        .findByTeamIdAndId(chat.getTeam().getId(), request.environmentId())
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Environment not found"));
                // A mid-replay PENDING_CONNECT sandbox with a routable session must not take a
                // new task; the row is not persisted on this path, so a retry cannot orphan it.
                if (environment.getType() == ExecutionEnvironmentType.SANDBOX
                        && environment.getStatus() == EnvironmentStatus.PENDING_CONNECT
                        && sessionRegistry.getSessionForEnvironment(environment.getId()) != null) {
                    throw new ResponseStatusException(
                            HttpStatus.SERVICE_UNAVAILABLE, "Environment is connecting; retry shortly");
                }
            } else if (request.providerId() != null) {
                EnvironmentProvider provider = environmentProviderRepository
                        .findById(request.providerId())
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider not found"));

                if (!provider.getTeam().getId().equals(chat.getTeam().getId())) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Provider does not belong to this team");
                }

                environment = new ExecutionEnvironment();
                environment.setTeam(chat.getTeam());
                environment.setName("Sandbox - " + provider.getName());
                environment.setType(ExecutionEnvironmentType.SANDBOX);
                environment.setStatus(EnvironmentStatus.PENDING_CONNECT);
                environment.setProvider(provider);

                token = UUID.randomUUID().toString();
                environment.setAuthToken(token);

                environment = executionEnvironmentRepository.save(environment);
                isNewEnvironment = true;
            } else {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Must specify environmentId or providerId");
            }

            Repository repository = null;
            String newRepoName = null;
            if (canvas.getCanvasType() == CanvasType.DOCUMENT) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Document canvases cannot be launched; the canvas must be SPEC with a repository definition");
            }
            if (canvas.getRepository() != null) {
                repository = canvas.getRepository();
            } else if (canvas.getNewRepoName() != null) {
                newRepoName = canvas.getNewRepoName();
            }

            ModelProvider modelProvider = modelProviderRepository
                    .findByTeamIdAndId(chat.getTeam().getId(), request.modelProviderId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Model provider not found"));

            SandboxExecution execution =
                    createAndSaveExecution(chat, environment, canvas, repository, newRepoName, modelProvider, request);

            eventPublisher.publishEvent(
                    new ExecutionStatusChangedEvent(chat.getTeam().getId(), chat.getId(), execution.getId()));

            touchEnvironmentProvider(environment);

            return new DbResult(environment, execution, isNewEnvironment, token);
        });

        ExecutionEnvironment environment = dbResult.environment();
        SandboxExecution execution = dbResult.execution();

        if (dbResult.isNewEnvironment()) {
            try {
                sandboxProvisioningService.provisionEnvironment(environment, dbResult.token());

                transactionTemplate.executeWithoutResult(status -> eventPublisher.publishEvent(
                        new TeamEntityChangedEvent(environment.getTeam().getId(), TeamEntityType.ENVIRONMENTS)));

            } catch (Exception e) {
                handleExecutionError(execution, "Failed to spawn or initialize sandbox container", e);
                throw new RuntimeException("Failed to provision environment", e);
            }
        } else {
            dispatchExecutor.execute(() -> finalizePriorEnvironmentKeys(environment.getId(), execution.getId()));
            dispatchExecutionIfConnected(execution, environment);
        }

        return toDto(execution);
    }

    private void validateRequest(CreateSandboxExecutionRequest request) {
        if (request.canvasId() == null || request.canvasId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "canvasId is required");
        }

        if (request.modelProviderId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "modelProviderId is required");
        }

        if (request.modelName() == null || request.modelName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "modelName is required");
        }
    }

    private SandboxExecution createAndSaveExecution(
            ChatEntity chat,
            ExecutionEnvironment environment,
            CanvasEntity canvas,
            Repository repository,
            String newRepoName,
            ModelProvider modelProvider,
            CreateSandboxExecutionRequest request) {
        String taskPrompt =
                ActiveTaskPrompt.buildTaskPrompt(canvas.getContent(), sandboxProperties.getActiveTaskFile());

        SandboxExecution execution = new SandboxExecution();
        execution.setEnvironment(environment);
        execution.setChat(chat);
        execution.setHarness(request.harness());
        execution.setTaskPrompt(taskPrompt);
        execution.setCanvas(canvas);
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setStartedAt(Instant.now());
        execution.setRepository(repository);
        execution.setTargetBranch(
                repository != null
                                && repository.getBranch() != null
                                && !repository.getBranch().isBlank()
                        ? repository.getBranch()
                        : "main");
        execution.setNewRepoName(newRepoName);
        execution.setModelProvider(modelProvider);
        execution.setModelName(request.modelName());
        return sandboxExecutionRepository.save(execution);
    }

    private void dispatchExecutionIfConnected(SandboxExecution execution, ExecutionEnvironment environment) {
        WebSocketSession envSession = sessionRegistry.getSessionForEnvironment(environment.getId());
        if (envSession != null && envSession.isOpen()) {
            dispatchExecution(execution, envSession);
        }
    }

    public void dispatchExecution(SandboxExecution execution, WebSocketSession session) {
        Objects.requireNonNull(session, "session is required");
        UUID executionId = execution.getId();
        // Run after commit so the worker can reload a committed row.
        Runnable work = () -> dispatchExecutor.execute(() -> runDispatch(executionId, false));
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    work.run();
                }
            });
        } else {
            work.run();
        }
    }

    public void resumeAfterCheckout(UUID executionId) {
        if (!isSynchronizationActive()) {
            throw new IllegalStateException("resumeAfterCheckout must be invoked within an active transaction");
        }
        registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatchExecutor.execute(() -> runDispatch(executionId, true));
            }
        });
    }

    private boolean runDispatch(UUID executionId, boolean launchOnly) {
        UUID environmentId = null;
        try {
            SandboxExecution managed = transactionTemplate.execute(status -> {
                SandboxExecution reloaded = sandboxExecutionRepository
                        .findById(executionId)
                        .orElseThrow(() -> new IllegalStateException("Execution not found: " + executionId));
                touchExecutionGraph(reloaded);
                return reloaded;
            });
            environmentId =
                    managed.getEnvironment() != null ? managed.getEnvironment().getId() : null;
            if (!launchOnly && managed.getRepository() != null) {
                sandboxProvisioningService.dispatchCheckout(managed);
            } else {
                markEnvironmentPending(environmentId);
                sandboxProvisioningService.launchAgent(managed);
                markEnvironmentConnected(environmentId);
                if (managed.getStatus() == SandboxExecutionStatus.RUNNING) {
                    dispatchAcpPrompt(managed);
                }
            }
            return true;
        } catch (Exception e) {
            handleExecutionError(
                    executionId,
                    null,
                    launchOnly ? "Failed to launch agent after checkout" : "Failed to dispatch execution",
                    e);
            sleepSandboxAfterLaunchFailure(environmentId);
            return false;
        }
    }

    // Getter call intentionally forces the lazy provider association to load while
    // the
    // session is open so the detached environment can be used after the
    // transaction.
    @SuppressFBWarnings({"RV_RETURN_VALUE_IGNORED", "RV_RETURN_VALUE_IGNORED_NO_SIDE_EFFECT"})
    private static void touchEnvironmentProvider(ExecutionEnvironment environment) {
        if (environment.getProvider() != null) {
            environment.getProvider().getType();
        }
    }

    @SuppressFBWarnings({
        "RV_RETURN_VALUE_IGNORED",
        "RV_RETURN_VALUE_IGNORED_NO_SIDE_EFFECT",
        "RV_RETURN_VALUE_IGNORED_BAD_PRACTICE"
    })
    @SuppressWarnings("ResultOfMethodCallIgnored")
    private static void touchExecutionGraph(SandboxExecution execution) {
        if (execution.getModelProvider() != null) {
            execution.getModelProvider().getModelNames();
            execution.getModelProvider().getDisplayName();
        }
        if (execution.getChat() != null && execution.getChat().getTeam() != null) {
            execution.getChat().getTeam().getId();
        }
        if (execution.getEnvironment() != null) {
            execution.getEnvironment().getId();
            execution.getEnvironment().getType();
        }
        if (execution.getRepository() != null) {
            execution.getRepository().getUrl();
            if (execution.getRepository().getCredential() != null) {
                execution.getRepository().getCredential().getType();
            }
        }
        if (execution.getNewRepoCredential() != null) {
            execution.getNewRepoCredential().getType();
        }
        if (execution.getCanvas() != null) {
            execution.getCanvas().getContent();
        }
        execution.getHarness();
        execution.getUsages().size();
    }

    public void dispatchAcpPrompt(SandboxExecution execution) {
        CanvasEntity canvas = execution.getCanvas();
        if (canvas == null || isBlank(canvas.getContent())) {
            throw new IllegalStateException("Canvas must be provided for an execution");
        }
        String taskPrompt =
                ActiveTaskPrompt.buildTaskPrompt(canvas.getContent(), sandboxProperties.getActiveTaskFile());
        dispatchPrompt(execution, taskPrompt, true);
    }

    public void dispatchSteeringPrompt(SandboxExecution execution, String promptText) {
        dispatchSteer(execution, promptText, false);
    }

    private void dispatchPrompt(SandboxExecution execution, String promptText, boolean failOnError) {
        dispatchTurn(execution, failOnError, () -> {
            EnvironmentConnectorResult.AcpPrompt result = environmentRpcClient.request(
                    execution.getEnvironment().getId(),
                    new EnvironmentRpcPayload.AcpPrompt(
                            promptText != null ? promptText : "",
                            execution.getId().toString()));
            return new TurnRequest.Outcome(
                    result != null ? result.status() : null, result != null ? result.error() : null);
        });
    }

    // Steering delivery goes through env.steer: the sidecar logs the guidance entry in
    // ACTIVE_TASK.md (keyed on the prompt's content hash, so retries and redeliveries of the
    // same guidance are no-ops), then interrupts any in-flight turn and queues this prompt as a
    // follow-up. Failures never mark the execution failed; a failed dispatch settles an
    // execution that was idle back to IDLE and leaves an in-flight one RUNNING, mirroring the
    // pre-env.steer call chain.
    private void dispatchSteer(SandboxExecution execution, String promptText, boolean failOnError) {
        dispatchTurn(execution, failOnError, () -> {
            EnvironmentConnectorResult.Steer result = environmentRpcClient.request(
                    execution.getEnvironment().getId(),
                    new EnvironmentRpcPayload.Steer(
                            promptText != null ? promptText : "",
                            execution.getId().toString()));
            return new TurnRequest.Outcome(
                    result != null ? result.status() : null, result != null ? result.error() : null);
        });
    }

    private void dispatchTurn(SandboxExecution execution, boolean failOnError, TurnRequest request) {
        UUID executionId = execution.getId();
        UUID environmentId = execution.getEnvironment().getId();
        Runnable task = () -> {
            try {
                TurnRequest.Outcome outcome = request.run();
                // A null result or status means the connector never answered; treat it like
                // a rejected dispatch so a failOnError execution does not strand RUNNING
                // with no completion coming.
                if (outcome == null || outcome.status() == null || outcome.status() == PromptStatus.FAILED) {
                    handlePromptDispatchFailure(
                            executionId,
                            "Turn dispatch rejected for execution " + executionId
                                    + (outcome != null && outcome.error() != null
                                            ? ": " + outcome.error()
                                            : " (no result)"),
                            failOnError);
                } else {
                    logger.info(
                            "Dispatched turn to execution environment {} for execution {}", environmentId, executionId);
                }
            } catch (EnvironmentRpcClient.EnvironmentRpcException e) {
                logger.warn(
                        "Turn dispatch for execution {} did not receive an ack ({}); the"
                                + " agent may still report completion via env.acp_prompt_complete",
                        executionId,
                        e.getMessage());
            } catch (TimeoutException e) {
                logger.warn(
                        "Turn dispatch for execution {} timed out awaiting ack; the agent may"
                                + " still report completion via env.acp_prompt_complete",
                        executionId);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.warn("Turn dispatch interrupted for execution {}", executionId);
            } catch (Exception e) {
                logger.warn(
                        "Turn dispatch for execution {} raised {}: {}; the agent may still"
                                + " report completion via env.acp_prompt_complete",
                        executionId,
                        e.getClass().getSimpleName(),
                        e.getMessage());
            }
        };

        // Run after commit so any fast PromptFailed callback sees the committed RUNNING status.
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchExecutor.execute(task);
                }
            });
        } else {
            dispatchExecutor.execute(task);
        }
    }

    private void handlePromptDispatchFailure(UUID executionId, String message, boolean failOnError) {
        if (failOnError) {
            settleExecutionIdleIfRunning(executionId, message);
        } else {
            logger.warn(message + " (steering prompt; execution stays RUNNING)");
        }
    }

    public void steerExecution(UUID userId, UUID chatId, UUID executionId, SteerExecutionRequest request) {
        Objects.requireNonNull(request, "request is required");
        transactionTemplate.executeWithoutResult(status -> {
            ChatEntity chat = chatRepository
                    .findById(chatId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat not found"));

            requireTeamMembership(userId, chat.getTeam().getId());

            SandboxExecution execution = sandboxExecutionRepository
                    .findById(executionId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));

            if (!execution.getChat().getId().equals(chatId)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Execution does not belong to chat");
            }

            ExecutionEnvironment environment = execution.getEnvironment();
            if (environment == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Execution has no associated environment");
            }
            if (execution.getStatus() == SandboxExecutionStatus.COMPLETED) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "Completed executions cannot be steered; start a new execution");
            }
        });

        String compiledPrompt = compileSteeringPrompt(request);
        SteerOutcome outcome = steerOrWakeExecution(executionId, compiledPrompt);
        if (outcome == SteerOutcome.SKIPPED) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Execution is no longer in a state that can be steered");
        }
        if (outcome == SteerOutcome.WAKE_FAILED) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Failed to wake the environment; the prompt is queued until the environment resumes");
        }
    }

    public SteerOutcome dispatchSystemSteering(UUID executionId, String promptText) {
        // Same predicate as user steering: dispatch when connected, queue on transiently
        // unavailable environments (waking SLEEPING), skip terminal ones.
        return steerOrWakeExecution(executionId, promptText);
    }

    /**
     * Row-locks the execution to avoid racing {@link #consumePendingSystemSteering(UUID)} while
     * dispatching (CONNECTED) or queuing and waking (SLEEPING / PENDING_CONNECT).
     *
     * @return whether a steering prompt was DISPATCHED, durably QUEUED (wake initiated), left
     *     WAKE_FAILED (queued but the wake failed — the prompt will be delivered on a later wake),
     *     or SKIPPED when the execution or its environment cannot accept one right now (terminal or
     *     transiently unavailable)
     */
    public SteerOutcome steerOrWakeExecution(UUID executionId, String promptText) {
        SteerOutcome[] outcome = {SteerOutcome.SKIPPED};
        WakeTarget wakeTarget = requiresNewTransactionTemplate.execute(status -> {
            SandboxExecution execution =
                    sandboxExecutionRepository.findByIdForUpdate(executionId).orElse(null);
            if (execution == null || execution.getEnvironment() == null) {
                logger.warn("Cannot steer or wake execution {}: not found or has no environment", executionId);
                return null;
            }
            if (execution.getStatus() != SandboxExecutionStatus.RUNNING
                    && execution.getStatus() != SandboxExecutionStatus.IDLE) {
                logger.info(
                        "Skipping system steering for execution {} in state {}", executionId, execution.getStatus());
                return null;
            }
            ExecutionEnvironment environment = execution.getEnvironment();
            EnvironmentStatus envStatus = environment.getStatus();
            if (envStatus == EnvironmentStatus.CONNECTED) {
                beginAndDispatchTurn(execution, promptText);
                outcome[0] = SteerOutcome.DISPATCHED;
                return null;
            }
            if (envStatus == EnvironmentStatus.SLEEPING || envStatus == EnvironmentStatus.PENDING_CONNECT) {
                String merged = mergeSteeringPrompt(execution.getPendingSystemSteerPrompt(), promptText);
                execution.setPendingSystemSteerPrompt(merged);
                sandboxExecutionRepository.save(execution);
                outcome[0] = SteerOutcome.QUEUED;
                if (envStatus == EnvironmentStatus.SLEEPING) {
                    return new WakeTarget(execution.getChat().getTeam().getId(), environment.getId());
                }
                return null;
            }
            logger.debug(
                    "Skipping system steering for execution {}: environment {} is {}",
                    executionId,
                    environment.getId(),
                    envStatus);
            return null;
        });
        if (wakeTarget != null) {
            try {
                executionEnvironmentServiceProvider.ifAvailable(
                        service -> service.resumeEnvironmentSystem(wakeTarget.teamId(), wakeTarget.environmentId()));
            } catch (RuntimeException e) {
                // The prompt is durably queued, but a failed wake leaves nothing to deliver it.
                // Report WAKE_FAILED so callers refund the attempt and retry on a later wake instead
                // of treating an undelivered prompt as delivered.
                logger.warn(
                        "Failed to wake environment {} for execution {}; the steering prompt is queued but undelivered",
                        wakeTarget.environmentId(),
                        executionId,
                        e);
                return SteerOutcome.WAKE_FAILED;
            }
        }
        return outcome[0];
    }

    private void beginAndDispatchTurn(SandboxExecution execution, String promptText) {
        UUID executionId = execution.getId();
        ExecutionEnvironment environment = execution.getEnvironment();
        ChatEntity chat = execution.getChat();

        touchExecutionGraph(execution);
        try {
            executionEnvironmentServiceProvider.getObject().touchActiveEnvironment(environment.getId());
        } catch (Exception e) {
            logger.warn("Failed to record user activity on environment {}: {}", environment.getId(), e.getMessage());
        }
        boolean wasRunning = execution.getStatus() == SandboxExecutionStatus.RUNNING;
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution.setCompletedAt(null);
        execution.setExitCode(null);
        sandboxExecutionRepository.save(execution);
        eventPublisher.publishEvent(
                new ExecutionStatusChangedEvent(chat.getTeam().getId(), chat.getId(), executionId));

        activityPersistenceService.recordSteeringUserMessage(executionId, promptText);
        dispatchSteer(execution, promptText, !wasRunning);
    }

    /**
     * Manually investigate CI failures for an execution: resume a sleeping sandbox, then steer the
     * agent. Authorization matches the other chat execution endpoints.
     */
    public void investigateCiFailure(UUID userId, UUID chatId, UUID executionId) {
        boolean[] autoPublish = {false};
        transactionTemplate.executeWithoutResult(status -> {
            SandboxExecution execution = sandboxExecutionRepository
                    .findById(executionId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));
            if (!execution.getChat().getId().equals(chatId) || execution.getEnvironment() == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found");
            }
            requireTeamMembership(userId, execution.getChat().getTeam().getId());
            if (execution.getStatus() == SandboxExecutionStatus.COMPLETED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Execution has already halted");
            }
            EnvironmentStatus envStatus = execution.getEnvironment().getStatus();
            if (envStatus != EnvironmentStatus.CONNECTED
                    && envStatus != EnvironmentStatus.SLEEPING
                    && envStatus != EnvironmentStatus.PENDING_CONNECT) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Environment is not connected or sleeping");
            }
            autoPublish[0] = execution.getChat().isAutoSteerCiFailures();
        });
        List<CiSteeringPrompt.Failure> failedChecks = fetchFailedChecksBestEffort(executionId);
        String prompt = CiSteeringPrompt.build(failedChecks, List.of(), autoPublish[0]);
        SteerOutcome outcome = steerOrWakeExecution(executionId, prompt);
        if (outcome == SteerOutcome.SKIPPED) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Execution is no longer in a state that can be steered");
        }
    }

    public SteerOutcome rebaseAndRetest(UUID userId, UUID chatId, UUID executionId) {
        String baseBranch = transactionTemplate.execute(status -> {
            SandboxExecution execution = sandboxExecutionRepository
                    .findById(executionId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));
            if (!execution.getChat().getId().equals(chatId) || execution.getEnvironment() == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found");
            }
            requireTeamMembership(userId, execution.getChat().getTeam().getId());
            if (execution.getStatus() == SandboxExecutionStatus.COMPLETED) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Execution has already halted");
            }
            EnvironmentStatus envStatus = execution.getEnvironment().getStatus();
            if (envStatus != EnvironmentStatus.CONNECTED
                    && envStatus != EnvironmentStatus.SLEEPING
                    && envStatus != EnvironmentStatus.PENDING_CONNECT) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Environment is not connected or sleeping");
            }
            String branch = execution.getTargetBranch();
            if (branch == null || branch.isBlank()) {
                Repository repository = execution.getRepository();
                branch = repository == null ? null : repository.getBranch();
            }
            if (branch == null || branch.isBlank()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Execution has no base branch to rebase onto");
            }
            return branch;
        });
        if (!SandboxExecutionPublishService.isValidGitRefName(baseBranch)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid git branch name");
        }
        String prompt = ciAutomationServiceProvider.getObject().rebaseAndRetestPrompt(baseBranch);
        SteerOutcome outcome = steerOrWakeExecution(executionId, prompt);
        if (outcome == SteerOutcome.SKIPPED) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Execution is no longer in a state that can be steered");
        }
        return outcome;
    }

    private List<CiSteeringPrompt.Failure> fetchFailedChecksBestEffort(UUID executionId) {
        PullRequestAgentService service = pullRequestAgentServiceProvider.getIfAvailable();
        if (service == null) {
            return List.of();
        }
        try {
            EnvironmentResponsePayload.PrActivityResult result =
                    service.listActivity(executionId, null, null, 100, false, true, true);
            if (result.items() == null) {
                return List.of();
            }
            return result.items().stream()
                    .map(item ->
                            new CiSteeringPrompt.Failure(item.title() != null ? item.title() : item.id(), item.url()))
                    .toList();
        } catch (Exception e) {
            logger.debug("Could not fetch live failed checks for execution {}: {}", executionId, e.getMessage());
            return List.of();
        }
    }

    private record WakeTarget(UUID teamId, UUID environmentId) {}

    /** Turns the prompt-dispatch RPC into the only thing the shared turn runner cares about. */
    @FunctionalInterface
    private interface TurnRequest {
        Outcome run() throws Exception;

        record Outcome(PromptStatus status, String error) {}
    }

    public enum SteerOutcome {
        DISPATCHED,
        QUEUED,
        // The prompt was durably queued, but waking the sleeping environment failed, so the
        // agent was not asked yet. Callers must not treat this as delivered.
        WAKE_FAILED,
        SKIPPED
    }

    /** Consumes and dispatches a queued steering prompt once the resumed agent is connected. */
    public void consumePendingSystemSteering(UUID executionId) {
        String prompt = transactionTemplate.execute(status -> {
            SandboxExecution execution =
                    sandboxExecutionRepository.findByIdForUpdate(executionId).orElse(null);
            if (execution == null) {
                return null;
            }
            if (execution.getEnvironment() == null
                    || execution.getEnvironment().getStatus() != EnvironmentStatus.CONNECTED) {
                // Leave the prompt queued while the sandbox reconnects; an idle transition during a
                // failed launch must not dequeue a prompt the agent cannot receive yet.
                return null;
            }
            String pending = execution.getPendingSystemSteerPrompt();
            if (pending == null || pending.isBlank()) {
                return null;
            }
            execution.setPendingSystemSteerPrompt(null);
            sandboxExecutionRepository.save(execution);
            return pending;
        });
        if (prompt != null) {
            dispatchSystemSteering(executionId, prompt);
        }
    }

    static String mergeSteeringPrompt(String existing, String promptText) {
        if (existing == null || existing.isBlank()) {
            return promptText;
        }
        for (String segment : existing.split("\n\n---\n\n")) {
            if (segment.equals(promptText)) {
                return existing;
            }
        }
        return existing + "\n\n---\n\n" + promptText;
    }

    public static String compileSteeringPrompt(SteerExecutionRequest request) {
        StringBuilder sb = new StringBuilder();
        if (request.comments() != null && !request.comments().isEmpty()) {
            sb.append("### Code Review Feedback\n\n");
            int idx = 1;
            for (SteerCommentDto comment : request.comments()) {
                sb.append(idx++).append(". **File:** `").append(comment.path()).append("`");
                if (comment.line() != null) {
                    sb.append(" (Line ").append(comment.line()).append(")");
                }
                sb.append("\n");
                if (comment.codeSnippet() != null && !comment.codeSnippet().isBlank()) {
                    sb.append("   > ")
                            .append(comment.codeSnippet().replace("\n", "\n   > "))
                            .append("\n");
                }
                sb.append("   **Feedback:** ").append(comment.comment()).append("\n\n");
            }
        }

        if (request.prompt() != null && !request.prompt().isBlank()) {
            if (!sb.isEmpty()) {
                sb.append("### Additional Guidance\n\n");
            }
            sb.append(request.prompt().trim());
        }

        return sb.toString();
    }

    private void settleExecutionIdleIfRunning(UUID executionId, String message) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                SandboxExecution execution =
                        sandboxExecutionRepository.findById(executionId).orElse(null);
                if (execution == null
                        || (execution.getStatus() != SandboxExecutionStatus.RUNNING
                                && execution.getStatus() != SandboxExecutionStatus.IDLE)) {
                    return;
                }
                logger.error(message);
                markIdleAndPublish(execution, message);
            });
        } catch (Exception e) {
            logger.error("Failed to settle execution {} after prompt dispatch error", executionId, e);
        }
    }

    @Transactional(readOnly = true)
    public List<SandboxExecutionDto> listExecutions(UUID userId, UUID chatId) {
        ChatEntity chat = chatRepository
                .findById(chatId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat not found"));

        requireTeamMembership(userId, chat.getTeam().getId());

        return sandboxExecutionRepository.findByChatIdOrderByStartedAtAsc(chatId).stream()
                .map(this::toDto)
                .toList();
    }

    public void haltExecution(UUID userId, UUID chatId, UUID executionId) {
        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));

        if (!execution.getChat().getId().equals(chatId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found in this chat");
        }

        requireTeamMembership(userId, execution.getChat().getTeam().getId());

        ExecutionEnvironment environment = execution.getEnvironment();
        UUID environmentId = environment != null ? environment.getId() : null;
        ExecutionEnvironmentType environmentType = environment != null ? environment.getType() : null;

        cancelPendingPermissions(execution, "execution halted");
        settleHaltedExecution(executionId);

        if (environmentId == null) {
            return;
        }
        if (environmentType == ExecutionEnvironmentType.SANDBOX) {
            purgeSandboxEnvironment(environmentId);
        } else {
            stopConnectorAgent(environmentId);
        }
    }

    private void settleHaltedExecution(UUID executionId) {
        transactionTemplate.executeWithoutResult(status -> {
            SandboxExecution execution =
                    sandboxExecutionRepository.findById(executionId).orElse(null);
            if (execution == null || execution.getStatus() == SandboxExecutionStatus.COMPLETED) {
                return;
            }
            automaticRelaunchCounts.remove(executionId);
            execution.setStatus(SandboxExecutionStatus.COMPLETED);
            execution.setCompletedAt(Instant.now());
            sandboxExecutionRepository.save(execution);
            UUID teamId = execution.getChat().getTeam().getId();
            String reason = "execution halted";
            eventPublisher.publishEvent(new SandboxExecutionCompleteEvent(
                    teamId, executionId, 0, SandboxExecutionStatus.COMPLETED, reason, false));
            eventPublisher.publishEvent(
                    new ExecutionStatusChangedEvent(teamId, execution.getChat().getId(), executionId));
        });
    }

    private void purgeSandboxEnvironment(UUID environmentId) {
        ExecutionEnvironment environment =
                executionEnvironmentRepository.findById(environmentId).orElse(null);
        if (environment == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            ExecutionEnvironment managed =
                    executionEnvironmentRepository.findById(environmentId).orElse(null);
            if (managed == null) {
                return;
            }
            managed.setStatus(EnvironmentStatus.TERMINATED);
            managed.setLastActivityAt(Instant.now());
            executionEnvironmentRepository.save(managed);
            eventPublisher.publishEvent(
                    new TeamEntityChangedEvent(managed.getTeam().getId(), TeamEntityType.ENVIRONMENTS));
        });
        if (environment.getProvider() != null) {
            SandboxProvider provider = sandboxOrchestratorService.getProvider(
                    environment.getProvider().getType());
            try {
                provider.destroy(environmentId);
            } catch (Exception e) {
                logger.error(
                        "Failed to purge sandbox resources for environment {}; sweep will retry", environmentId, e);
            }
        }
    }

    private void stopConnectorAgent(UUID environmentId) {
        WebSocketSession session = sessionRegistry.getSessionForEnvironment(environmentId);
        if (session == null || !session.isOpen()) {
            logger.info(
                    "Connector for environment {} is offline; halted execution recorded without stopping the agent",
                    environmentId);
            return;
        }
        try {
            environmentRpcClient.request(
                    environmentId,
                    new EnvironmentRpcPayload.CancelAgent(),
                    CANCEL_AGENT_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.warn("Failed to stop agent on connector environment {}: {}", environmentId, e.getMessage());
        }
    }

    public void terminateExecution(UUID executionId) {
        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));

        if (execution.getStatus() != SandboxExecutionStatus.RUNNING
                && execution.getStatus() != SandboxExecutionStatus.IDLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Execution is not running");
        }

        WebSocketSession envSession = sessionRegistry.getSessionForEnvironment(
                execution.getEnvironment().getId());
        if (envSession == null || !envSession.isOpen()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Environment WebSocket session is not connected");
        }

        cancelPendingPermissions(execution, "execution terminated");

        try {
            EnvironmentConnectorResult.CancelAgent result = environmentRpcClient.request(
                    execution.getEnvironment().getId(),
                    new EnvironmentRpcPayload.CancelAgent(),
                    CANCEL_AGENT_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
            if (result == null) {
                logger.warn("Sidecar returned no terminate result for execution {}", execution.getId());
            } else {
                logger.info(
                        "Sent cancel_agent to execution environment {} for execution {} (status {})",
                        execution.getEnvironment().getId(),
                        execution.getId(),
                        result.status());
            }
        } catch (Exception e) {
            logger.error("Failed to send terminate to environment", e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to terminate execution");
        }
    }

    public void cancelPendingPermissions(SandboxExecution execution, String reason) {
        activityPersistenceService.cancelPendingActivities(execution.getId(), reason, HitlResolver.system());
    }

    public SandboxExecutionDto toDto(SandboxExecution execution) {
        return new SandboxExecutionDto(
                execution.getId(),
                execution.getChat().getId(),
                execution.getExitCode(),
                execution.getStatus(),
                execution.getStartedAt(),
                execution.getCompletedAt(),
                execution.getPreviousActiveSeconds(),
                execution.getActiveSince(),
                execution.getRepository() != null ? execution.getRepository().getId() : null,
                execution.getHarness(),
                execution.getTaskPrompt(),
                execution.getTotalTokens(),
                execution.getPromptTokens(),
                execution.getCompletionTokens(),
                execution.getTotalSpend(),
                execution.getUsageLastUpdatedAt(),
                execution.getEnvironment() != null ? execution.getEnvironment().getId() : null,
                execution.getEnvironment() != null ? execution.getEnvironment().getStatus() : null,
                execution.getLatestPullRequestChangeSet() != null
                        ? latestPullRequestStatus(execution.getLatestPullRequestChangeSet())
                        : null);
    }

    private static LatestPullRequestStatusDto latestPullRequestStatus(ChangeSet changeSet) {
        return new LatestPullRequestStatusDto(
                changeSet.getPrNumber(),
                changeSet.getPrStatus(),
                changeSet.getPrUrl(),
                changeSet.getBranchName(),
                changeSet.getBaseBranch(),
                changeSet.getPrChecksState());
    }

    @Transactional
    public void completeAcpPrompt(UUID executionId, StopReason stopReason) {
        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));

        if (execution.getStatus() != SandboxExecutionStatus.RUNNING) {
            logger.debug(
                    "Ignoring ACP prompt completion for execution {} in status {}", executionId, execution.getStatus());
            return;
        }

        automaticRelaunchCounts.remove(executionId);
        UUID teamId = execution.getChat().getTeam().getId();

        if (stopReason == StopReason.REFUSAL) {
            execution.setStatus(SandboxExecutionStatus.IDLE);
            execution.setCompletedAt(Instant.now());
            chatRepository.touchUpdatedAt(execution.getChat().getId(), Instant.now());
            sandboxExecutionRepository.save(execution);
            cancelPendingPermissions(execution, "execution refused");
            activityPersistenceService.recordExecutionError(executionId, "agent refused the task", 0);

            eventPublisher.publishEvent(new SandboxExecutionCompleteEvent(
                    teamId, execution.getId(), 0, execution.getStatus(), "agent refused the task", false));
            eventPublisher.publishEvent(
                    new ExecutionStatusChangedEvent(teamId, execution.getChat().getId(), execution.getId()));

            logger.info("ACP prompt refusal for execution {} → status=IDLE", executionId);
        } else {
            execution.setStatus(SandboxExecutionStatus.IDLE);
            execution.setCompletedAt(null);
            chatRepository.touchUpdatedAt(execution.getChat().getId(), Instant.now());
            sandboxExecutionRepository.save(execution);

            eventPublisher.publishEvent(
                    new ExecutionStatusChangedEvent(teamId, execution.getChat().getId(), execution.getId()));

            activityPersistenceService.recordTurnComplete(executionId, stopReason);

            logger.info(
                    "ACP prompt turn complete for execution {} with stopReason='{}' → status=IDLE",
                    executionId,
                    stopReason != null ? stopReason.getValue() : null);
        }

        // Drain any steering prompt queued while this turn was RUNNING (including on REFUSAL,
        // which also transitions the execution to IDLE).
        Runnable settleWork = () -> dispatchExecutor.execute(() -> {
            consumePendingSystemSteering(executionId);
            autoCiSettle(executionId);
        });
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    settleWork.run();
                }
            });
        } else {
            settleWork.run();
        }
    }

    /**
     * Auto CI publishes the workspace once the turn that produced it has settled. Runs after
     * commit and off the sidecar RPC thread.
     */
    private void autoCiSettle(UUID executionId) {
        ciAutomationServiceProvider.ifAvailable(
                ciAutomationService -> ciAutomationService.handleTurnSettled(executionId));
    }

    @Transactional
    public void settleExecutionIdle(UUID executionId) {
        settleExecutionIdle(executionId, null);
    }

    @Transactional
    public void settleExecutionIdle(UUID executionId, String reason) {
        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));
        markIdleAndPublish(execution, reason);
        Runnable settleWork = () -> dispatchExecutor.execute(() -> autoCiSettle(executionId));
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    settleWork.run();
                }
            });
        } else {
            settleWork.run();
        }
    }

    @Transactional
    public void completeReconnectionBarrier(UUID environmentId) {
        Boolean flipped = requiresNewTransactionTemplate.execute(status -> {
            ExecutionEnvironment env =
                    executionEnvironmentRepository.findById(environmentId).orElse(null);
            // The barrier only gates sandboxes; a CONNECTOR is ready at env.register.
            if (env == null
                    || env.getType() != ExecutionEnvironmentType.SANDBOX
                    || env.getStatus() == EnvironmentStatus.CONNECTED) {
                return false;
            }
            env.setStatus(EnvironmentStatus.CONNECTED);
            env.setLastActivityAt(Instant.now());
            executionEnvironmentRepository.save(env);
            eventPublisher.publishEvent(new TeamEntityChangedEvent(env.getTeam().getId(), TeamEntityType.ENVIRONMENTS));
            return true;
        });
        if (Boolean.TRUE.equals(flipped)) {
            // Publish only on a real transition so a repeated barrier delivery (consecutive
            // registration retries) runs the reconcile at most once per reconnection.
            eventPublisher.publishEvent(new EnvironmentRegisteredEvent(environmentId, true, false));
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleEnvironmentRegistered(EnvironmentRegisteredEvent event) {
        logger.info("Handling environment registered event for environment {}", event.environmentId());

        List<SandboxExecution> pendingExecutions = sandboxExecutionRepository.findByEnvironmentIdAndStatus(
                event.environmentId(), SandboxExecutionStatus.RUNNING);
        if (!pendingExecutions.isEmpty()) {
            boolean launchOnly = event.hasWorkspaceRepo()
                    && Boolean.TRUE.equals(transactionTemplate.execute(status -> executionEnvironmentRepository
                            .findById(event.environmentId())
                            .map(env -> env.getType() == ExecutionEnvironmentType.SANDBOX)
                            .orElse(false)));
            for (SandboxExecution exec : pendingExecutions) {
                if (event.hasActiveAgent()) {
                    // The sidecar owns any chain still in flight; its stored completion replays
                    // before the barrier and settles the execution. Re-sending a prompt would
                    // queue a duplicate chain with nothing to reject it.
                    continue;
                }
                // Schedule directly: a synchronization registered during the afterCommit
                // traversal never runs.
                dispatchExecutor.execute(() -> dispatchReconciledExecution(exec.getId(), launchOnly));
            }
            return;
        }

        SandboxExecution latest = transactionTemplate.execute(status -> sandboxExecutionRepository
                .findFirstByEnvironmentIdOrderByStartedAtDesc(event.environmentId())
                .map(execution -> {
                    touchExecutionGraph(execution);
                    return execution;
                })
                .orElse(null));
        if (latest != null && latest.getStatus() == SandboxExecutionStatus.IDLE) {
            automaticRelaunchCounts.remove(latest.getId());
            dispatchExecutor.execute(() -> {
                reestablishGitCredentials(event.environmentId());
                if (event.hasActiveAgent()) {
                    consumePendingSystemSteering(latest.getId());
                    return;
                }
                if (!reconcileInFlight.add(latest.getId())) {
                    return;
                }
                logger.info(
                        "Launching agent for idle execution {} on resumed environment {}",
                        latest.getId(),
                        event.environmentId());
                // Credentials live only in the connector's memory; the resumed sandbox needs
                // them, and the agent is launched here so a later prompt only sends the turn.
                try {
                    if (relaunchIdleExecution(
                            event.environmentId(), latest.getId().toString())) {
                        consumePendingSystemSteering(latest.getId());
                    }
                } finally {
                    reconcileInFlight.remove(latest.getId());
                }
            });
            return;
        }
        reestablishGitCredentials(event.environmentId());
        markEnvironmentConnected(event.environmentId());
    }

    private void dispatchReconciledExecution(UUID executionId, boolean launchOnly) {
        if (!reconcileInFlight.add(executionId)) {
            return;
        }
        try {
            runDispatch(executionId, launchOnly);
        } finally {
            reconcileInFlight.remove(executionId);
        }
    }

    private boolean relaunchIdleExecution(UUID environmentId, String executionId) {
        return relaunchIdleTransition(environmentId) && runDispatch(UUID.fromString(executionId), true);
    }

    private boolean relaunchIdleTransition(UUID environmentId) {
        Boolean ok = requiresNewTransactionTemplate.execute(status -> {
            SandboxExecution execution = sandboxExecutionRepository
                    .findFirstByEnvironmentIdOrderByStartedAtDesc(environmentId)
                    .orElse(null);
            ExecutionEnvironment env =
                    executionEnvironmentRepository.findById(environmentId).orElse(null);
            // A wake/suspend cycle moving the row out of IDLE/PENDING_CONNECT between the event
            // and this worker means another flow already owns the relaunch.
            return execution != null
                    && env != null
                    && execution.getStatus() == SandboxExecutionStatus.IDLE
                    && env.getStatus() != EnvironmentStatus.SLEEPING
                    && env.getStatus() != EnvironmentStatus.TERMINATED
                    && (env.getType() != ExecutionEnvironmentType.SANDBOX
                            || env.getStatus() != EnvironmentStatus.CONNECTED);
        });
        return Boolean.TRUE.equals(ok);
    }

    private void markEnvironmentPending(UUID environmentId) {
        if (environmentId == null) {
            return;
        }
        requiresNewTransactionTemplate.executeWithoutResult(status -> {
            ExecutionEnvironment env =
                    executionEnvironmentRepository.findById(environmentId).orElse(null);
            if (env == null
                    || env.getType() != ExecutionEnvironmentType.SANDBOX
                    || env.getStatus() == EnvironmentStatus.PENDING_CONNECT) {
                return;
            }
            env.setStatus(EnvironmentStatus.PENDING_CONNECT);
            env.setLastActivityAt(Instant.now());
            executionEnvironmentRepository.save(env);
            eventPublisher.publishEvent(new TeamEntityChangedEvent(env.getTeam().getId(), TeamEntityType.ENVIRONMENTS));
        });
    }

    private void markEnvironmentConnected(UUID environmentId) {
        if (environmentId == null) {
            return;
        }
        requiresNewTransactionTemplate.executeWithoutResult(status -> {
            ExecutionEnvironment env =
                    executionEnvironmentRepository.findById(environmentId).orElse(null);
            if (env == null || env.getStatus() == EnvironmentStatus.CONNECTED) {
                return;
            }
            env.setStatus(EnvironmentStatus.CONNECTED);
            env.setLastActivityAt(Instant.now());
            executionEnvironmentRepository.save(env);
            eventPublisher.publishEvent(new TeamEntityChangedEvent(env.getTeam().getId(), TeamEntityType.ENVIRONMENTS));
        });
    }

    public void relaunchAgentAfterCrash(UUID executionId) {
        Runnable work = () -> dispatchExecutor.execute(() -> {
            if (!automaticRelaunchInFlight.add(executionId)) {
                logger.debug("Automatic agent relaunch already in flight for execution {}", executionId);
                return;
            }
            UUID environmentId = null;
            boolean relaunched = false;
            try {
                SandboxExecution managed = transactionTemplate.execute(status -> {
                    SandboxExecution reloaded = sandboxExecutionRepository
                            .findById(executionId)
                            .orElseThrow(() -> new IllegalStateException("Execution not found: " + executionId));
                    touchExecutionGraph(reloaded);
                    return reloaded;
                });
                if (managed.getStatus() != SandboxExecutionStatus.IDLE || managed.getEnvironment() == null) {
                    return;
                }
                environmentId = managed.getEnvironment().getId();
                int attempt = automaticRelaunchCounts.merge(executionId, 1, Integer::sum);
                if (attempt > MAX_AUTOMATIC_RELAUNCHES) {
                    String reason =
                            "Automatic agent relaunch limit reached (" + MAX_AUTOMATIC_RELAUNCHES + " attempts)";
                    logger.warn("{} for execution {}; leaving IDLE", reason, executionId);
                    activityPersistenceService.recordExecutionError(executionId, reason, null);
                    sleepSandboxAfterLaunchFailure(environmentId);
                    return;
                }
                sandboxProvisioningService.launchAgent(managed);
                markEnvironmentConnected(environmentId);
                relaunched = true;
                logger.info(
                        "Relaunched ACP agent for execution {} after process exit (attempt {}/{})",
                        executionId,
                        attempt,
                        MAX_AUTOMATIC_RELAUNCHES);
            } catch (Exception e) {
                logger.error("Failed to relaunch ACP agent after crash for execution {}", executionId, e);
                String reason = "Failed to relaunch agent after crash: " + e.getMessage();
                activityPersistenceService.recordExecutionError(executionId, reason, null);
                sleepSandboxAfterLaunchFailure(environmentId);
            } finally {
                automaticRelaunchInFlight.remove(executionId);
            }
            if (relaunched) {
                consumePendingSystemSteering(executionId);
            }
        });
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    work.run();
                }
            });
        } else {
            work.run();
        }
    }

    private void sleepSandboxAfterLaunchFailure(UUID environmentId) {
        if (environmentId == null) {
            return;
        }
        Runnable work = () ->
                executionEnvironmentServiceProvider.ifAvailable(svc -> svc.sleepAfterLaunchFailure(environmentId));
        if (isSynchronizationActive()) {
            registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    work.run();
                }
            });
        } else {
            work.run();
        }
    }

    private void reestablishGitCredentials(UUID environmentId) {
        // Load the execution graph inside a transaction; the credential RPCs run detached from it.
        SandboxExecution active = transactionTemplate.execute(status -> sandboxExecutionRepository
                .findFirstByEnvironmentIdOrderByStartedAtDesc(environmentId)
                .map(execution -> {
                    touchExecutionGraph(execution);
                    return execution;
                })
                .orElse(null));
        if (active == null) {
            return;
        }
        try {
            sandboxProvisioningService.registerGitCredentials(active);
        } catch (Exception e) {
            // Credential re-deploy must not block the environment from coming online.
            logger.warn("Failed to re-establish git access for environment {}: {}", environmentId, e.getMessage());
        }
    }

    private void handleExecutionError(UUID executionId, SandboxExecution fallback, String logMessage, Exception e) {
        logger.error(logMessage, e);
        try {
            transactionTemplate.executeWithoutResult(status -> {
                SandboxExecution execution =
                        sandboxExecutionRepository.findById(executionId).orElse(null);
                if (execution == null && fallback != null) {
                    markIdleAndPublish(fallback, logMessage);
                    return;
                }
                if (execution == null) {
                    return;
                }
                markIdleAndPublish(execution, logMessage);
            });
        } catch (Exception nested) {
            if (fallback != null) {
                try {
                    transactionTemplate.executeWithoutResult(status -> markIdleAndPublish(fallback, logMessage));
                } catch (Exception ignored) {
                }
            }
            logger.error("Failed to persist execution failure for {}", executionId, nested);
        }
    }

    private void handleExecutionError(SandboxExecution execution, String logMessage, Exception e) {
        handleExecutionError(execution.getId(), execution, logMessage, e);
    }

    private void markIdleAndPublish(SandboxExecution execution, String reason) {
        execution.setStatus(SandboxExecutionStatus.IDLE);
        execution.setCompletedAt(Instant.now());
        sandboxExecutionRepository.save(execution);
        cancelPendingPermissions(execution, "execution failed");
        if (reason != null && !reason.isBlank()) {
            activityPersistenceService.recordExecutionError(execution.getId(), reason, null);
        }
        UUID teamId = execution.getChat().getTeam().getId();
        eventPublisher.publishEvent(
                new SandboxExecutionCompleteEvent(teamId, execution.getId(), -1, execution.getStatus(), reason, false));
        eventPublisher.publishEvent(
                new ExecutionStatusChangedEvent(teamId, execution.getChat().getId(), execution.getId()));
        if (execution.getEnvironment() != null
                && execution.getEnvironment().getType() == ExecutionEnvironmentType.SANDBOX
                && execution.getEnvironment().getStatus() == EnvironmentStatus.PENDING_CONNECT) {
            sleepSandboxAfterLaunchFailure(execution.getEnvironment().getId());
        }
        // The agent is idle; deliver any steering prompt queued while it was busy or reconnecting.
        UUID executionId = execution.getId();
        dispatchExecutor.execute(() -> consumePendingSystemSteering(executionId));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSandboxExecutionCompleteEvent(SandboxExecutionCompleteEvent event) {
        // IDLE executions remain steerable while the sandbox is awake; their virtual key is revoked
        // when the sandbox suspends/terminates or the execution finishes terminally.
        if (event.status() != SandboxExecutionStatus.COMPLETED) {
            return;
        }
        automaticRelaunchCounts.remove(event.executionId());
        // FinalizeUsage blocks for 3+LiteLLM seconds. Don't block the sidecar-rpc
        // thread.
        dispatchExecutor.execute(() -> finalizeUsageAndRevokeKey(event.executionId()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSandboxExecutionSuspendedEvent(SandboxExecutionSuspendedEvent event) {
        dispatchExecutor.execute(() -> {
            Set<UUID> executionIds = new LinkedHashSet<>();
            executionIds.add(event.executionId());
            executionIds.addAll(sandboxExecutionRepository.findExecutionIdsWithActiveVirtualKeysByEnvironmentId(
                    event.environmentId()));
            for (UUID executionId : executionIds) {
                finalizeUsageAndRevokeKey(executionId);
            }
        });
    }

    private void finalizePriorEnvironmentKeys(UUID environmentId, UUID activeExecutionId) {
        for (UUID executionId :
                sandboxExecutionRepository.findExecutionIdsWithActiveVirtualKeysByEnvironmentId(environmentId)) {
            if (!executionId.equals(activeExecutionId)) {
                finalizeUsageAndRevokeKey(executionId);
            }
        }
    }

    private void finalizeUsageAndRevokeKey(UUID executionId) {
        // Step-by-step to avoid holding a transaction open while we sleep. This runs on a worker
        // thread with no session, so read the key through a projection rather than the lazy usages.
        String token = sandboxExecutionRepository.findActiveVirtualKeysByExecutionId(executionId).stream()
                .findFirst()
                .orElse(null);

        if (token == null) {
            return;
        }

        // Seal the segment before the usage delay: a resume inside that window must mint a fresh
        // key, not reuse one this method is about to revoke.
        sealUsageSegment(executionId, token);

        try {
            Thread.sleep(litellmProperties.getUsageFinalizeDelay().toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while awaiting usage finalize delay for execution {}", executionId);
            return;
        }

        LlmUsageSnapshot snapshot = null;
        try {
            snapshot = virtualKeyService.fetchUsage(token);
        } catch (Exception e) {
            logger.warn("Failed to fetch final usage for execution {}: {}", executionId, e.getMessage());
        }

        if (snapshot != null) {
            applyFinalUsage(executionId, token, snapshot);
        }

        try {
            virtualKeyService.revokeKey(token);
        } catch (Exception e) {
            logger.warn("Failed to revoke virtual key for execution {}: {}", executionId, e.getMessage());
        }
    }

    private void sealUsageSegment(UUID executionId, String token) {
        try {
            requiresNewTransactionTemplate.executeWithoutResult(status -> {
                SandboxExecution execution = sandboxExecutionRepository
                        .findByIdForUpdate(executionId)
                        .orElse(null);
                if (execution == null) {
                    return;
                }
                execution.getUsages().stream()
                        .filter(usage -> usage.isActive() && token.equals(usage.getVirtualKey()))
                        .forEach(usage -> usage.setRevokedAt(Instant.now()));
                sandboxExecutionRepository.save(execution);
            });
        } catch (Exception e) {
            logger.error("Failed to seal usage segment for execution {}", executionId, e);
        }
    }

    private void applyFinalUsage(UUID executionId, String token, LlmUsageSnapshot snapshot) {
        try {
            requiresNewTransactionTemplate.executeWithoutResult(status -> {
                SandboxExecution execution = sandboxExecutionRepository
                        .findByIdForUpdate(executionId)
                        .orElse(null);
                if (execution == null) {
                    return;
                }
                execution.getUsages().stream()
                        .filter(usage -> token.equals(usage.getVirtualKey()))
                        .forEach(usage -> usage.apply(snapshot));
                sandboxExecutionRepository.save(execution);
                eventPublisher.publishEvent(new ExecutionStatusChangedEvent(
                        execution.getChat().getTeam().getId(),
                        execution.getChat().getId(),
                        executionId));
            });
        } catch (Exception e) {
            logger.error("Failed to persist final usage for execution {}", executionId, e);
        }
    }
}
