package com.kratisai.controlplane.planningagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.agentloop.AgentActivityListener;
import com.kratisai.controlplane.agentloop.ReActLoopCancelledException;
import com.kratisai.controlplane.agentloop.ReActLoopPausedException;
import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.config.PlanningProperties;
import com.kratisai.controlplane.model.ChatUsageSession;
import com.kratisai.controlplane.model.LlmUsage;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.repository.ModelProviderRepository;
import com.kratisai.controlplane.service.ActiveTurn;
import com.kratisai.controlplane.service.ChatFluxRegistry;
import com.kratisai.controlplane.service.ChatModelFactory;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.ChatTurnEventService;
import com.kratisai.controlplane.service.ChatUsageSessionService;
import com.kratisai.controlplane.service.LiteLLMProvisioningService;
import com.kratisai.controlplane.service.QueuedPrompt;
import com.kratisai.controlplane.service.SkillCatalogService;
import com.kratisai.controlplane.testsupport.PlanningTestStubs;
import com.kratisai.controlplane.testsupport.llm.FakeChatModel;
import com.kratisai.controlplane.testsupport.llm.PromptMatcher;
import com.kratisai.controlplane.validation.MermaidDiagramValidator;
import com.kratisai.controlplane.validation.mermaid.MermaidDiagramRepairer;
import com.kratisai.controlplane.validation.mermaid.MermaidNormalizer;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

class PlanningAgentServiceTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AgentActivityListener> mockAgentActivityListenerProvider() {
        ObjectProvider<AgentActivityListener> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static Flux<ClientPayload.ChatStreamPayload> started(PlanningAgentService.Submission submission) {
        return switch (submission) {
            case PlanningAgentService.Submission.Started started -> started.flux();
            case PlanningAgentService.Submission.Queued ignored ->
                throw new AssertionError("Expected a started turn but prompt was queued");
        };
    }

    private ModelProviderRepository modelProviderRepository;
    private ChatModelFactory chatModelFactory;
    private ChatService chatService;
    private ChatUsageSessionService chatUsageSessionService;
    private LiteLLMProvisioningService liteLLMProvisioningService;
    private ChatTitleService chatTitleService;
    private ChatFluxRegistry chatFluxRegistry;
    private ChatTurnEventService chatTurnEventService;
    private PlanningAgentService planningAgentService;

    @BeforeEach
    void setUp() {
        modelProviderRepository = mock(ModelProviderRepository.class);
        chatModelFactory = mock(ChatModelFactory.class);
        chatService = mock(ChatService.class);
        chatUsageSessionService = mock(ChatUsageSessionService.class);
        liteLLMProvisioningService = mock(LiteLLMProvisioningService.class);
        chatTitleService = mock(ChatTitleService.class);
        chatFluxRegistry = new ChatFluxRegistry();
        chatTurnEventService = mock(ChatTurnEventService.class);
        AsyncTaskExecutor planningAgentExecutor = new SimpleAsyncTaskExecutor("test-agent-");

        planningAgentService = new PlanningAgentService(
                modelProviderRepository,
                chatModelFactory,
                chatService,
                chatUsageSessionService,
                liteLLMProvisioningService,
                chatTitleService,
                mock(ChatMemory.class),
                mock(CanvasTool.class),
                mock(RepositoryTool.class),
                mock(DimensionTool.class),
                mock(WikiTool.class),
                mock(ScratchpadTool.class),
                mock(WebSearchTool.class),
                mock(SkillTool.class),
                PlanningTestStubs.emptyScratchpad(),
                mock(SkillCatalogService.class),
                new PlanningProperties(),
                chatFluxRegistry,
                new MermaidNormalizer(),
                new MermaidDiagramValidator(),
                new MermaidDiagramRepairer(new MermaidNormalizer()),
                planningAgentExecutor,
                Runnable::run,
                Runnable::run,
                mockAgentActivityListenerProvider(),
                chatTurnEventService);
    }

    @Test
    void submitPrompt_providerMissing_releasesAndCompletesClaimedTurnStream() {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.empty());
        ChatFluxRegistry.TurnCapture capture = chatFluxRegistry.captureTurns(chatId);

        assertThatThrownBy(() -> planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"))
                .isInstanceOf(PlanningAgentService.LlmProviderNotFoundException.class);

        ChatFluxRegistry.CaptureSnapshot snapshot = capture.close();
        assertThat(snapshot.active()).isNull();
        assertThat(snapshot.turns()).hasSize(1);
        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        snapshot.turns().getFirst().flux().subscribe(received::add, error -> {}, () -> completed.set(true));
        assertThat(completed).isTrue();
        assertThat(received).singleElement().isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.chatId()).isEqualTo(chatId);
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void continuePlanning_providerInactive_releasesAndCompletesClaimedTurnStream() {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        provider.setActive(false);
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        ChatFluxRegistry.TurnCapture capture = chatFluxRegistry.captureTurns(chatId);

        assertThatThrownBy(() ->
                        planningAgentService.continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive", null))
                .isInstanceOf(PlanningAgentService.LlmProviderInactiveException.class);

        ChatFluxRegistry.CaptureSnapshot snapshot = capture.close();
        assertThat(snapshot.active()).isNull();
        assertThat(snapshot.turns()).hasSize(1);
        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        snapshot.turns().getFirst().flux().subscribe(received::add, error -> {}, () -> completed.set(true));
        assertThat(completed).isTrue();
        assertThat(received).singleElement().isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.chatId()).isEqualTo(chatId);
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void submitPrompt_secondWhileActive_isQueuedWithoutProviderOrPersistence() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();
        CountDownLatch loopEntered = new CountDownLatch(1);
        CountDownLatch releaseLoop = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    loopEntered.countDown();
                    assertThat(releaseLoop.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        CountDownLatch completed = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "first"))
                .subscribe(payload -> {}, error -> completed.countDown(), completed::countDown);
        assertThat(loopEntered.await(3, TimeUnit.SECONDS)).isTrue();

        UUID otherProviderId = UUID.randomUUID();
        PlanningAgentService.Submission second =
                planningAgentService.submitPrompt(teamId, otherProviderId, "gpt-5", chatId, "second");

        assertThat(second).isInstanceOf(PlanningAgentService.Submission.Queued.class);
        verify(modelProviderRepository, times(1)).findByTeamIdAndId(teamId, providerId);
        verify(modelProviderRepository, never()).findByTeamIdAndId(teamId, otherProviderId);
        verify(chatService, times(1)).saveUserMessage(chatId, "first");
        verify(chatService, never()).saveUserMessage(chatId, "second");
        verify(chatModelFactory, times(1)).createChatModelViaLiteLLM(any(), any(), any(), eq(true));
        verify(chatUsageSessionService, times(1)).getOrCreateActiveSession(any(UUID.class), anyString(), anyString());

        chatFluxRegistry.active(chatId).cancel();
        releaseLoop.countDown();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void submitPrompt_queuedPromptStartsSuccessorWithOwnProviderAndModel() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID successorProviderId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        ModelProvider successorProvider = new ModelProvider("OtherProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(modelProviderRepository.findByTeamIdAndId(teamId, successorProviderId))
                .thenReturn(Optional.of(successorProvider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any()))
                .thenAnswer(invocation -> "litellm-" + invocation.getArgument(1));
        stubUsageSession(chatId, "gpt-4o", "litellm-gpt-4o");
        stubUsageSession(chatId, "gpt-5", "litellm-gpt-5");
        when(chatService.saveUserMessage(chatId, "second")).thenReturn("row-second");
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(mock(ChatModel.class));

        PlanningAgentLoop mockLoop = captureLoop();
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch successorEntered = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    if (runs.incrementAndGet() == 1) {
                        firstEntered.countDown();
                        assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                    } else {
                        successorEntered.countDown();
                    }
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        List<ClientPayload.ChatStreamPayload> firstStream = new CopyOnWriteArrayList<>();
        CountDownLatch firstCompleted = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "first"))
                .subscribe(firstStream::add, error -> firstCompleted.countDown(), firstCompleted::countDown);
        assertThat(firstEntered.await(3, TimeUnit.SECONDS)).isTrue();

        PlanningAgentService.Submission second =
                planningAgentService.submitPrompt(teamId, successorProviderId, "gpt-5", chatId, "second");

        assertThat(second).isInstanceOf(PlanningAgentService.Submission.Queued.class);
        verify(modelProviderRepository, never()).findByTeamIdAndId(teamId, successorProviderId);
        verify(chatService, never()).saveUserMessage(chatId, "second");

        releaseFirst.countDown();
        assertThat(successorEntered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(firstCompleted.await(3, TimeUnit.SECONDS)).isTrue();

        verify(modelProviderRepository, times(1)).findByTeamIdAndId(teamId, successorProviderId);
        verify(chatService, times(1)).saveUserMessage(chatId, "second");
        verify(chatUsageSessionService, times(1)).getOrCreateActiveSession(chatId, "gpt-5", "litellm-gpt-5");
        verify(mockLoop, times(2)).run(any(), any(), any());
        assertThat(firstStream)
                .anyMatch(p -> p instanceof ClientPayload.MessageResult message
                        && message.role() == MessageRole.USER
                        && message.content().equals("second"));
        assertThat(firstStream)
                .filteredOn(ClientPayload.CompleteResult.class::isInstance)
                .map(ClientPayload.CompleteResult.class::cast)
                .satisfiesExactly(
                        complete -> assertThat(complete.turnActive()).isTrue(),
                        complete -> assertThat(complete.turnActive()).isFalse());
    }

    @Test
    void execute_handoverAfterError_marksOldErrorSupersededAndStartsSuccessor() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-gpt-4o");
        stubUsageSession(chatId, "gpt-4o", "litellm-gpt-4o");
        when(chatService.saveUserMessage(chatId, "second")).thenReturn("row-second");
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(mock(ChatModel.class));

        PlanningAgentLoop mockLoop = captureLoop();
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch successorEntered = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    if (runs.incrementAndGet() == 1) {
                        firstEntered.countDown();
                        assertThat(releaseFirst.await(5, TimeUnit.SECONDS)).isTrue();
                        throw new RuntimeException("old failure");
                    }
                    successorEntered.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        List<ClientPayload.ChatStreamPayload> stream = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "first"))
                .subscribe(stream::add, error -> completed.countDown(), completed::countDown);
        assertThat(firstEntered.await(3, TimeUnit.SECONDS)).isTrue();

        PlanningAgentService.Submission second =
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "second");
        assertThat(second).isInstanceOf(PlanningAgentService.Submission.Queued.class);

        releaseFirst.countDown();
        assertThat(successorEntered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();

        assertThat(stream)
                .filteredOn(ClientPayload.ChatErrorResult.class::isInstance)
                .map(ClientPayload.ChatErrorResult.class::cast)
                .singleElement()
                .satisfies(error -> {
                    assertThat(error.message())
                            .isEqualTo("An unexpected error occurred while processing your request.");
                    assertThat(error.turnActive()).isTrue();
                });
        assertThat(stream)
                .filteredOn(ClientPayload.CompleteResult.class::isInstance)
                .map(ClientPayload.CompleteResult.class::cast)
                .satisfiesExactly(
                        complete -> assertThat(complete.turnActive()).isTrue(),
                        complete -> assertThat(complete.turnActive()).isFalse());
    }

    @Test
    void execute_cancel_clearsQueueDeletesPromptRowAndEmitsTurnActiveFalse() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        when(chatService.saveUserMessage(chatId, "cancel me")).thenReturn("row-1");
        PlanningAgentLoop mockLoop = captureLoop();
        CountDownLatch loopEntered = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    ActiveTurn activeTurn = invocation.getArgument(2);
                    loopEntered.countDown();
                    activeTurn.cancelSignal().blockFirst(Duration.ofSeconds(5));
                    throw new ReActLoopCancelledException("cancelled");
                })
                .when(mockLoop)
                .run(any(), any(), any());

        List<ClientPayload.ChatStreamPayload> received = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "cancel me"))
                .subscribe(received::add, error -> completed.countDown(), completed::countDown);
        assertThat(loopEntered.await(3, TimeUnit.SECONDS)).isTrue();
        ActiveTurn active = chatFluxRegistry.active(chatId);
        assertThat(active).isNotNull();
        assertThat(active.enqueue(new QueuedPrompt(teamId, providerId, "gpt-4o", "queued steer")))
                .isTrue();
        active.trackUserRowId("row-steer");

        active.cancel();

        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        verify(chatService).deleteMessage(chatId, "row-1");
        verify(chatService).deleteMessage(chatId, "row-steer");
        assertThat(chatFluxRegistry.containsKey(chatId)).isFalse();
        assertThat(received)
                .anyMatch(p -> p instanceof ClientPayload.MessageResult message
                        && message.role() == MessageRole.USER
                        && message.content().equals("cancel me")
                        && message.messageId().equals("row-1"));
        assertThat(received)
                .filteredOn(ClientPayload.CompleteResult.class::isInstance)
                .map(ClientPayload.CompleteResult.class::cast)
                .singleElement()
                .satisfies(complete -> assertThat(complete.turnActive()).isFalse());
    }

    @Test
    void continuePlanning_whileTurnActive_throwsTurnAlreadyActive() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();
        CountDownLatch loopEntered = new CountDownLatch(1);
        CountDownLatch releaseLoop = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    loopEntered.countDown();
                    assertThat(releaseLoop.await(5, TimeUnit.SECONDS)).isTrue();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        CountDownLatch completed = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "first"))
                .subscribe(payload -> {}, error -> completed.countDown(), completed::countDown);
        assertThat(loopEntered.await(3, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() ->
                        planningAgentService.continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive", null))
                .isInstanceOf(PlanningAgentService.TurnAlreadyActiveException.class)
                .hasMessage("A turn is already running");
        verify(mockLoop, times(1)).run(any(), any(), any());

        releaseLoop.countDown();
        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void replaySink_replaysAllItemsToLateSubscribers() {
        Sinks.Many<ClientPayload.ChatStreamPayload> sink = Sinks.many().replay().all();
        Flux<ClientPayload.ChatStreamPayload> flux = sink.asFlux();

        UUID chatId = UUID.randomUUID();

        // Emit item 1 and item 2 before any subscriber
        sink.tryEmitNext(new ClientPayload.MessageChunkResult(chatId, "m1", 1, "Hello "));
        sink.tryEmitNext(new ClientPayload.MessageChunkResult(chatId, "m1", 1, "world!"));

        // First late subscriber
        List<ClientPayload.ChatStreamPayload> list1 = new ArrayList<>();
        flux.subscribe(list1::add);

        // Emit item 3
        sink.tryEmitNext(new ClientPayload.CompleteResult(chatId, "m1"));
        sink.tryEmitComplete();

        // Second late subscriber (subscribes after completion)
        List<ClientPayload.ChatStreamPayload> list2 = new ArrayList<>();
        flux.subscribe(list2::add);

        assertThat(list1).hasSize(3);
        assertThat(list2).hasSize(3);

        assertThat(((ClientPayload.MessageChunkResult) list1.get(0)).content()).isEqualTo("Hello ");
        assertThat(((ClientPayload.MessageChunkResult) list1.get(1)).content()).isEqualTo("world!");
        assertThat(list1.get(2)).isInstanceOf(ClientPayload.CompleteResult.class);

        assertThat(((ClientPayload.MessageChunkResult) list2.get(0)).content()).isEqualTo("Hello ");
        assertThat(((ClientPayload.MessageChunkResult) list2.get(1)).content()).isEqualTo("world!");
        assertThat(list2.get(2)).isInstanceOf(ClientPayload.CompleteResult.class);
    }

    @Test
    void streamMessage_clientDisconnect_keepsRunningAndReplaysForReconnect() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");

        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(chatModel);

        CountDownLatch agentStarted = new CountDownLatch(1);
        CountDownLatch releaseAgent = new CountDownLatch(1);

        PlanningAgentLoop mockLoop = mock(PlanningAgentLoop.class);
        org.mockito.Mockito.doAnswer(invocation -> {
                    ActiveTurn stream = invocation.getArgument(2);
                    stream.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Chunk 1 "));
                    agentStarted.countDown();
                    assertThat(releaseAgent.await(3, TimeUnit.SECONDS)).isTrue();
                    stream.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Chunk 2"));
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mockLoop);

        Flux<ClientPayload.ChatStreamPayload> flux =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"));

        Disposable firstSubscription = flux.subscribe();
        assertThat(agentStarted.await(3, TimeUnit.SECONDS)).isTrue();

        firstSubscription.dispose();

        assertThat(chatFluxRegistry.containsKey(chatId)).isTrue();

        List<ClientPayload.ChatStreamPayload> reconnected = new ArrayList<>();
        CountDownLatch reconnectedComplete = new CountDownLatch(1);
        flux.subscribe(reconnected::add, error -> reconnectedComplete.countDown(), reconnectedComplete::countDown);

        assertThat(reconnected)
                .anyMatch(p -> p instanceof ClientPayload.MessageChunkResult chunk
                        && chunk.content().equals("Chunk 1 "));

        releaseAgent.countDown();

        assertThat(reconnectedComplete.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(reconnected)
                .anyMatch(p -> p instanceof ClientPayload.MessageChunkResult chunk
                        && chunk.content().equals("Chunk 2"));
        assertThat(reconnected.getLast())
                .isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> assertThat(complete.chatId())
                        .isEqualTo(chatId));

        verify(chatUsageSessionService, timeout(5000)).syncUsage(chatId, "vk-123");
        verify(chatService, never()).saveAssistantErrorMessage(any(), anyString(), anyInt());
        assertThat(chatFluxRegistry.containsKey(chatId)).isFalse();
    }

    @Test
    void execute_turnEventFailureStillPublishesChatsChanged() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");

        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(mock(ChatModel.class));

        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mock(PlanningAgentLoop.class));

        doThrow(new IllegalStateException("database unavailable"))
                .when(chatTurnEventService)
                .publishTurnCompleted(teamId, chatId);

        CountDownLatch completed = new CountDownLatch(1);
        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"))
                .subscribe(payload -> {}, error -> completed.countDown(), completed::countDown);

        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        verify(chatTurnEventService, timeout(5000)).publishTurnCompleted(teamId, chatId);
        verify(chatService, timeout(5000).times(2)).publishChatsChanged(teamId);
    }

    @Test
    void continuePlanning_doesNotCallSaveUserMessage_andInvokesLoopWithDirective() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");

        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(chatModel);

        PlanningAgentLoop mockLoop = mock(PlanningAgentLoop.class);
        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mockLoop);

        CountDownLatch completedLatch = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    completedLatch.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        Flux<ClientPayload.ChatStreamPayload> flux =
                planningAgentService.continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive-123", null);

        flux.subscribe();

        assertThat(completedLatch.await(3, TimeUnit.SECONDS)).isTrue();
        verify(chatService, never()).saveUserMessage(any(), anyString());
        verify(mockLoop).run(any(), any(), any());
    }

    @Test
    void continuePlanning_nullDirective_throws() {
        assertThatThrownBy(() -> nullDirectiveContinue(planningAgentService)).isInstanceOf(NullPointerException.class);
    }

    @SuppressFBWarnings("NP_NULL_PARAM_DEREF_ALL_TARGETS_DANGEROUS")
    private static void nullDirectiveContinue(PlanningAgentService service) {
        service.continuePlanning(null, null, null, null, null, null);
    }

    @Test
    void execute_reactLoopExhausted_persistsGrownBudget() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");

        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(chatModel);

        PlanningAgentLoop mockLoop = mock(PlanningAgentLoop.class);
        org.mockito.Mockito.doThrow(
                        new com.kratisai.controlplane.agentloop.ReActLoopExhaustedException(10, null, List.of()))
                .when(mockLoop)
                .run(any(), any(), any());

        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mockLoop);

        Flux<ClientPayload.ChatStreamPayload> flux =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"));

        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        CountDownLatch completeLatch = new CountDownLatch(1);
        flux.subscribe(received::add, error -> completeLatch.countDown(), completeLatch::countDown);

        assertThat(completeLatch.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(received).hasSize(1);
        assertThat(received.getFirst()).isInstanceOf(ClientPayload.PlanningStatusResult.class);
        ClientPayload.PlanningStatusResult status = (ClientPayload.PlanningStatusResult) received.getFirst();
        assertThat(status.status()).isEqualTo("paused");
        assertThat(status.reason()).isEqualTo("max_iterations");
        assertThat(status.metadata()).doesNotContainKey("nextMaxIterations");

        verify(chatService).saveInterstitialMessage(eq(chatId), eq("paused"), eq("max_iterations"), any(), eq(14));
        verify(chatService, never()).saveAssistantErrorMessage(any(), anyString(), anyInt());
    }

    @Test
    void execute_reactLoopPausedByShutdown_keepsBudget() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");

        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(chatModel);

        PlanningAgentLoop mockLoop = mock(PlanningAgentLoop.class);
        org.mockito.Mockito.doThrow(
                        new ReActLoopPausedException("Agent task pool rejected a tool call", new RuntimeException()))
                .when(mockLoop)
                .run(any(), any(), any());

        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mockLoop);

        Flux<ClientPayload.ChatStreamPayload> flux =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"));

        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        CountDownLatch completeLatch = new CountDownLatch(1);
        flux.subscribe(received::add, error -> completeLatch.countDown(), completeLatch::countDown);

        assertThat(completeLatch.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(received).hasSize(1);
        assertThat(received.getFirst()).isInstanceOf(ClientPayload.PlanningStatusResult.class);
        ClientPayload.PlanningStatusResult status = (ClientPayload.PlanningStatusResult) received.getFirst();
        assertThat(status.status()).isEqualTo("paused");
        assertThat(status.reason()).isEqualTo(PlanningAgentService.PAUSED_REASON_SHUTDOWN);
        assertThat(status.metadata()).containsEntry("directive", PlanningAgentService.DEFAULT_CONTINUATION_DIRECTIVE);

        verify(chatService)
                .saveInterstitialMessage(
                        eq(chatId), eq("paused"), eq(PlanningAgentService.PAUSED_REASON_SHUTDOWN), any(), eq(25));
        verify(chatService, never()).saveAssistantErrorMessage(any(), anyString(), anyInt());
        verify(chatTitleService, never()).maybeUpdateTitle(any(), anyString(), any(), any());
        Awaitility.await()
                .atMost(Duration.ofSeconds(3))
                .pollDelay(Duration.ZERO)
                .untilAsserted(
                        () -> assertThat(chatFluxRegistry.containsKey(chatId)).isFalse());
    }

    @Test
    void streamMessage_passesBaseBudgetToContext() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();

        CountDownLatch started = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    started.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", chatId, "Hello"))
                .subscribe();

        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<PlanningContext> contextCaptor = ArgumentCaptor.forClass(PlanningContext.class);
        verify(mockLoop).run(any(), contextCaptor.capture(), any());
        assertThat(contextCaptor.getValue().maxIterations()).isEqualTo(25);
    }

    @Test
    void continuePlanning_usesStoredBudget() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();

        CountDownLatch started = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    started.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        planningAgentService
                .continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive", 98)
                .subscribe();

        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<PlanningContext> contextCaptor = ArgumentCaptor.forClass(PlanningContext.class);
        verify(mockLoop).run(any(), contextCaptor.capture(), any());
        assertThat(contextCaptor.getValue().maxIterations()).isEqualTo(98);
    }

    @Test
    void continuePlanning_withoutStoredBudget_usesBaseBudget() throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();

        CountDownLatch started = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    started.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        planningAgentService
                .continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive", null)
                .subscribe();

        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<PlanningContext> contextCaptor = ArgumentCaptor.forClass(PlanningContext.class);
        verify(mockLoop).run(any(), contextCaptor.capture(), any());
        assertThat(contextCaptor.getValue().maxIterations()).isEqualTo(25);
    }

    @ParameterizedTest
    @CsvSource({"0", "-1"})
    void continuePlanning_nonPositiveStoredBudget_usesBaseBudget(int storedBudget) throws Exception {
        UUID teamId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        stubProvider(teamId, providerId, chatId);
        PlanningAgentLoop mockLoop = captureLoop();

        CountDownLatch started = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(invocation -> {
                    started.countDown();
                    return null;
                })
                .when(mockLoop)
                .run(any(), any(), any());

        planningAgentService
                .continuePlanning(teamId, providerId, "gpt-4o", chatId, "directive", storedBudget)
                .subscribe();

        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<PlanningContext> contextCaptor = ArgumentCaptor.forClass(PlanningContext.class);
        verify(mockLoop).run(any(), contextCaptor.capture(), any());
        assertThat(contextCaptor.getValue().maxIterations()).isEqualTo(25);
    }

    @ParameterizedTest
    @CsvSource({"1, 2", "3, 5", "50, 70", "70, 98", "98, 138"})
    void growBudget_roundsUp(int failedBudget, int expected) {
        assertThat(PlanningAgentService.growBudget(failedBudget)).isEqualTo(expected);
    }

    @Test
    void growBudget_saturatesAtIntegerMax() {
        assertThat(PlanningAgentService.growBudget(Integer.MAX_VALUE)).isEqualTo(Integer.MAX_VALUE);
    }

    private void stubUsageSession(UUID chatId, String modelName, String litellmModelName) {
        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, modelName, litellmModelName))
                .thenReturn(session);
    }

    private void stubProvider(UUID teamId, UUID providerId, UUID chatId) {
        ModelProvider provider = new ModelProvider("TestProvider", ProviderType.OPENAI, "key", "url");
        when(modelProviderRepository.findByTeamIdAndId(teamId, providerId)).thenReturn(Optional.of(provider));
        when(liteLLMProvisioningService.buildLiteLLMModelName(any(), any())).thenReturn("litellm-model");
        ChatUsageSession session = mock(ChatUsageSession.class);
        LlmUsage usage = mock(LlmUsage.class);
        when(usage.getVirtualKey()).thenReturn("vk-123");
        when(session.getUsage()).thenReturn(usage);
        when(chatUsageSessionService.getOrCreateActiveSession(chatId, "gpt-4o", "litellm-model"))
                .thenReturn(session);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), eq(true)))
                .thenReturn(mock(ChatModel.class));
    }

    private PlanningAgentLoop captureLoop() throws Exception {
        PlanningAgentLoop mockLoop = mock(PlanningAgentLoop.class);
        Field orchestrationLoopField = PlanningAgentService.class.getDeclaredField("orchestrationLoop");
        orchestrationLoopField.setAccessible(true);
        orchestrationLoopField.set(planningAgentService, mockLoop);
        return mockLoop;
    }

    @Test
    void evaluateContinuationDirective_sendsToolResultsInPlainTranscript() {
        FakeChatModel model = new FakeChatModel();
        model.addMatcher(PromptMatcher.builder()
                .response("Use the AuthService finding and finish the plan.")
                .build());
        ChatClient chatClient = ChatClient.builder(model).build();

        List<Message> history = List.of(
                new SystemMessage("planning system prompt"),
                new UserMessage("Find the authentication bug"),
                AssistantMessage.builder()
                        .content("Searching the repository.")
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                "call-1", "function", "search_repository", "{\"query\":\"authentication\"}")))
                        .build(),
                ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(
                                "call-1", "search_repository", "AuthService.java:42 drops the token")))
                        .build());

        String directive = planningAgentService.evaluateContinuationDirective(chatClient, history);

        assertThat(directive).isEqualTo("Use the AuthService finding and finish the plan.");
        Prompt prompt = model.getInvocations().getLast().prompt();
        assertThat(prompt.getInstructions()).hasSize(2);
        assertThat(prompt.getInstructions().get(0)).isInstanceOf(SystemMessage.class);
        Message transcriptMessage = prompt.getInstructions().get(1);
        assertThat(transcriptMessage).isInstanceOf(UserMessage.class);
        assertThat(transcriptMessage.getText())
                .contains("Find the authentication bug")
                .contains("search_repository")
                .contains("AuthService.java:42 drops the token");
        assertThat(prompt.getInstructions()).noneMatch(AssistantMessage.class::isInstance);
        assertThat(prompt.getInstructions()).noneMatch(ToolResponseMessage.class::isInstance);
    }

    @Test
    void evaluateContinuationDirective_blankLlmResponseFallsBackToDefault() {
        FakeChatModel model = new FakeChatModel();
        model.addMatcher(PromptMatcher.builder().response("   ").build());
        ChatClient chatClient = ChatClient.builder(model).build();

        String directive = planningAgentService.evaluateContinuationDirective(
                chatClient, List.of(new UserMessage("Find the authentication bug")));

        assertThat(directive).isEqualTo(PlanningAgentService.DEFAULT_CONTINUATION_DIRECTIVE);
    }

    @Test
    void formatContinuationTranscript_keepsRecentWorkAndStaysWithinLimits() {
        List<Message> history = new ArrayList<>();
        history.add(new UserMessage("Investigate the bug"));
        for (int i = 0; i < 100; i++) {
            history.add(new AssistantMessage("step-" + i));
        }

        String transcript = PlanningAgentService.formatContinuationTranscript(history);

        assertThat(transcript).contains("TURN REQUEST:\nInvestigate the bug");
        assertThat(transcript).doesNotContain("step-59");
        assertThat(transcript).contains("step-60").contains("step-99");
        assertThat(PlanningAgentService.formatContinuationTranscript(null)).isEmpty();
        assertThat(PlanningAgentService.formatContinuationTranscript(List.of())).isEmpty();
    }
}
