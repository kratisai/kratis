package com.kratisai.controlplane.websocket.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ChatMemoryEntity;
import com.kratisai.controlplane.repository.AgentChatMemoryRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.service.ActiveTurn;
import com.kratisai.controlplane.service.CanvasService;
import com.kratisai.controlplane.service.ChatFluxRegistry;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.ChatSubscriptionRegistry;
import com.kratisai.controlplane.service.ClientSessionRegistry;
import com.kratisai.controlplane.service.QueuedPrompt;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class ClientChatSubscribeRpcHandlerTest {

    private ChatFluxRegistry chatFluxRegistry;
    private AgentChatMemoryRepository chatMemoryRepository;
    private ChatSubscriptionRegistry chatSubscriptionRegistry;
    private ClientChatSubscribeRpcHandler handler;

    private ClientSessionRegistry sessionRegistry;
    private UUID teamId;
    private UUID userId;
    private UUID chatId;

    @BeforeEach
    void setUp() {
        ChatService chatService = mock(ChatService.class);
        chatMemoryRepository = mock(AgentChatMemoryRepository.class);
        sessionRegistry = mock(ClientSessionRegistry.class);
        TeamMemberRepository teamMemberRepository = mock(TeamMemberRepository.class);
        CanvasService canvasService = mock(CanvasService.class);
        chatFluxRegistry = new ChatFluxRegistry();
        chatSubscriptionRegistry = new ChatSubscriptionRegistry();

        handler = new ClientChatSubscribeRpcHandler(
                chatService,
                chatMemoryRepository,
                sessionRegistry,
                teamMemberRepository,
                canvasService,
                chatFluxRegistry,
                chatSubscriptionRegistry);

        userId = UUID.randomUUID();
        teamId = UUID.randomUUID();
        chatId = UUID.randomUUID();

        when(sessionRegistry.getUserId("ws-1")).thenReturn(Optional.of(userId.toString()));
        when(teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)).thenReturn(true);
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of());
        when(canvasService.getCanvasesForChat(chatId)).thenReturn(List.of());
    }

    private static List<ClientPayload> collectComplete(Flux<ClientPayload> flux) {
        return Objects.requireNonNull(flux.collectList().block());
    }

    private static List<ClientPayload> collect(Flux<ClientPayload> flux) {
        List<ClientPayload> items = new ArrayList<>();
        flux.subscribe(items::add);
        return items;
    }

    @Test
    void buildHistoryPayload_marksPersistedErrorAsChatErrorResult() {
        ChatMemoryEntity entity = new ChatMemoryEntity();
        entity.setId(42L);
        entity.setChatId(chatId);
        entity.setMessageType(MessageRole.ASSISTANT);
        entity.setMessageText("Agent exceeded maximum iterations (3).");
        entity.setMetadata("{\"isError\":true,\"code\":-32008}");
        entity.setCreatedAt(Instant.now());

        ClientPayload payload = ClientChatSubscribeRpcHandler.buildHistoryPayload(entity, chatId);

        assertThat(payload).isInstanceOf(ClientPayload.ChatErrorResult.class);
        ClientPayload.ChatErrorResult error = (ClientPayload.ChatErrorResult) payload;
        assertThat(error.chatId()).isEqualTo(chatId);
        assertThat(error.code()).isEqualTo(-32008);
        assertThat(error.message()).isEqualTo("Agent exceeded maximum iterations (3).");
    }

    @Test
    void buildHistoryPayload_returnsMessageResultForRegularMessage() {
        ChatMemoryEntity entity = new ChatMemoryEntity();
        entity.setId(42L);
        entity.setChatId(chatId);
        entity.setMessageType(MessageRole.USER);
        entity.setMessageText("hello");
        entity.setCreatedAt(Instant.now());

        ClientPayload payload = ClientChatSubscribeRpcHandler.buildHistoryPayload(entity, chatId);

        assertThat(payload).isInstanceOf(ClientPayload.MessageResult.class);
    }

    @Test
    void buildHistoryPayload_mapsInterstitialEntityToPlanningStatusResult() {
        ChatMemoryEntity entity = new ChatMemoryEntity();
        entity.setId(43L);
        entity.setChatId(chatId);
        entity.setMessageType(MessageRole.ASSISTANT);
        entity.setMessageText("");
        entity.setMetadata(
                "{\"interstitial\":true,\"status\":\"paused\",\"reason\":\"max_iterations\",\"directive\":\"resume directive\",\"nextMaxIterations\":98}");
        entity.setCreatedAt(Instant.now());

        ClientPayload payload = ClientChatSubscribeRpcHandler.buildHistoryPayload(entity, chatId);

        assertThat(payload).isInstanceOf(ClientPayload.PlanningStatusResult.class);
        ClientPayload.PlanningStatusResult statusResult = (ClientPayload.PlanningStatusResult) payload;
        assertThat(statusResult.chatId()).isEqualTo(chatId);
        assertThat(statusResult.status()).isEqualTo("paused");
        assertThat(statusResult.reason()).isEqualTo("max_iterations");
        assertThat(statusResult.metadata()).containsEntry("directive", "resume directive");
        assertThat(statusResult.metadata()).doesNotContainKey("nextMaxIterations");
    }

    @Test
    void handle_noLiveFlux_sendsAckThenCompleteResult() {
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        List<ClientPayload> sent = collectComplete(handler.handle("ws-1", 101, params));

        assertThat(sent).hasSize(2);
        ClientPayload.ChatSubscriptionResult ack = (ClientPayload.ChatSubscriptionResult) sent.get(0);
        assertThat(ack.status()).isEqualTo("subscribed");
        assertThat(ack.chatId()).isEqualTo(chatId);
        ClientPayload.CompleteResult result = (ClientPayload.CompleteResult) sent.get(1);
        assertThat(result.chatId()).isEqualTo(chatId);
        assertThat(result.messageCount()).isZero();
    }

    @Test
    void handle_withLiveFlux_pipesTokensToSession() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);

        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        List<ClientPayload> sent = collect(handler.handle("ws-1", 102, params));

        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token 1"));
        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token 2"));
        turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1"));
        turn.emitComplete();

        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOf(ClientPayload.CompleteResult.class);
        assertThat(((ClientPayload.MessageChunkResult) sent.get(2)).content()).isEqualTo("Token 1");
        assertThat(((ClientPayload.MessageChunkResult) sent.get(3)).content()).isEqualTo("Token 2");
        assertThat(sent.get(4)).isInstanceOf(ClientPayload.CompleteResult.class);
    }

    @Test
    void handle_turnFinishesBeforeSubscription_usesSnapshotAndReportsInactive() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);

        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());
        Flux<ClientPayload> subscription = handler.handle("ws-1", 103, params);

        turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1", false));
        turn.emitComplete();
        chatFluxRegistry.release(chatId, turn);
        ChatMemoryEntity assistant = new ChatMemoryEntity();
        assistant.setId(51L);
        assistant.setChatId(chatId);
        assistant.setMessageType(MessageRole.ASSISTANT);
        assistant.setMessageText("Final answer");
        assistant.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(assistant));

        List<ClientPayload> sent = collectComplete(subscription);

        assertThat(sent).hasSize(3);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOfSatisfying(ClientPayload.MessageResult.class, message -> {
            assertThat(message.chatId()).isEqualTo(chatId);
            assertThat(message.content()).isEqualTo("Final answer");
        });
        assertThat(sent.get(2)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.chatId()).isEqualTo(chatId);
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void handle_turnCompletesDuringReplay_completeMarkerIsInactiveAndTerminalStreamReplays() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        ChatMemoryEntity userEntity = new ChatMemoryEntity();
        userEntity.setId(52L);
        userEntity.setChatId(chatId);
        userEntity.setMessageType(MessageRole.USER);
        userEntity.setMessageText("Hello");
        userEntity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(userEntity));
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 104, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.MessageResult) {
                turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1", false));
                turn.emitComplete();
                chatFluxRegistry.release(chatId, turn);
            }
        });

        assertThat(sent).hasSize(4);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOf(ClientPayload.MessageResult.class);
        assertThat(sent.get(2)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isFalse();
        });
        assertThat(sent.get(3)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("msg-1");
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void handle_turnStartsAndCompletesDuringReplay_replaysCapturedStream() {
        AtomicBoolean started = new AtomicBoolean();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 107, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.ChatSubscriptionResult && started.compareAndSet(false, true)) {
                ActiveTurn turn = new ActiveTurn();
                chatFluxRegistry.claim(chatId, turn);
                turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Quick token"));
                turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1", false));
                turn.emitComplete();
                chatFluxRegistry.release(chatId, turn);
            }
        });

        assertThat(sent).hasSize(4);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isFalse();
        });
        assertThat(sent.get(2))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("Quick token"));
        assertThat(sent.get(3)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("msg-1");
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void handle_newTurnStartsDuringReplay_neutralizesInactiveTerminalCompletion() {
        ActiveTurn oldTurn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, oldTurn);
        oldTurn.emitNext(new ClientPayload.MessageChunkResult(chatId, "old-msg", 1, "Old token"));
        ChatMemoryEntity userEntity = new ChatMemoryEntity();
        userEntity.setId(53L);
        userEntity.setChatId(chatId);
        userEntity.setMessageType(MessageRole.USER);
        userEntity.setMessageText("Hello");
        userEntity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(userEntity));
        AtomicBoolean transitioned = new AtomicBoolean();
        AtomicReference<ActiveTurn> newTurnRef = new AtomicReference<>();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 108, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.MessageResult && transitioned.compareAndSet(false, true)) {
                oldTurn.emitNext(new ClientPayload.CompleteResult(chatId, "old-msg", false));
                oldTurn.emitComplete();
                chatFluxRegistry.release(chatId, oldTurn);
                ActiveTurn newTurn = new ActiveTurn();
                chatFluxRegistry.claim(chatId, newTurn);
                newTurnRef.set(newTurn);
                newTurn.emitNext(new ClientPayload.MessageChunkResult(chatId, "new-msg", 1, "New token"));
            }
        });

        assertThat(sent).hasSize(6);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOf(ClientPayload.MessageResult.class);
        assertThat(sent.get(2)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isTrue();
        });
        assertThat(sent.get(3))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("Old token"));
        assertThat(sent.get(4)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("old-msg");
            assertThat(complete.turnActive()).isTrue();
        });
        assertThat(sent.get(5))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("New token"));
        assertThat(newTurnRef.get()).isSameAs(chatFluxRegistry.active(chatId));

        ActiveTurn newTurn = newTurnRef.get();
        newTurn.emitNext(new ClientPayload.CompleteResult(chatId, "new-msg", false));
        newTurn.emitComplete();
        chatFluxRegistry.release(chatId, newTurn);
    }

    @Test
    void handle_newTurnStartsDuringReplay_neutralizesInactiveChatError() {
        ActiveTurn oldTurn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, oldTurn);
        oldTurn.emitNext(new ClientPayload.MessageChunkResult(chatId, "old-msg", 1, "Old token"));
        ChatMemoryEntity userEntity = new ChatMemoryEntity();
        userEntity.setId(54L);
        userEntity.setChatId(chatId);
        userEntity.setMessageType(MessageRole.USER);
        userEntity.setMessageText("Hello");
        userEntity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(userEntity));
        AtomicBoolean transitioned = new AtomicBoolean();
        AtomicReference<ActiveTurn> newTurnRef = new AtomicReference<>();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 110, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.MessageResult && transitioned.compareAndSet(false, true)) {
                oldTurn.emitNext(new ClientPayload.ChatErrorResult(chatId, "old-msg", -32008, "Old failure"));
                oldTurn.emitComplete();
                chatFluxRegistry.release(chatId, oldTurn);
                ActiveTurn newTurn = new ActiveTurn();
                chatFluxRegistry.claim(chatId, newTurn);
                newTurnRef.set(newTurn);
                newTurn.emitNext(new ClientPayload.MessageChunkResult(chatId, "new-msg", 1, "New token"));
            }
        });

        assertThat(sent.get(4)).isInstanceOfSatisfying(ClientPayload.ChatErrorResult.class, error -> {
            assertThat(error.messageId()).isEqualTo("old-msg");
            assertThat(error.code()).isEqualTo(-32008);
            assertThat(error.message()).isEqualTo("Old failure");
            assertThat(error.turnActive()).isTrue();
        });
        assertThat(sent.get(5))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("New token"));

        ActiveTurn newTurn = newTurnRef.get();
        newTurn.emitNext(new ClientPayload.CompleteResult(chatId, "new-msg", false));
        newTurn.emitComplete();
        chatFluxRegistry.release(chatId, newTurn);
    }

    @Test
    void handle_newTurnStartsDuringReplay_neutralizesInactivePausedStatus() {
        ActiveTurn oldTurn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, oldTurn);
        ChatMemoryEntity userEntity = new ChatMemoryEntity();
        userEntity.setId(55L);
        userEntity.setChatId(chatId);
        userEntity.setMessageType(MessageRole.USER);
        userEntity.setMessageText("Hello");
        userEntity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(userEntity));
        AtomicBoolean transitioned = new AtomicBoolean();
        AtomicReference<ActiveTurn> newTurnRef = new AtomicReference<>();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 111, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.MessageResult && transitioned.compareAndSet(false, true)) {
                oldTurn.emitNext(new ClientPayload.PlanningStatusResult(
                        chatId, "paused", "max_iterations", Map.of("directive", "continue")));
                oldTurn.emitComplete();
                chatFluxRegistry.release(chatId, oldTurn);
                ActiveTurn newTurn = new ActiveTurn();
                chatFluxRegistry.claim(chatId, newTurn);
                newTurnRef.set(newTurn);
                newTurn.emitNext(new ClientPayload.MessageChunkResult(chatId, "new-msg", 1, "New token"));
            }
        });

        assertThat(sent.get(3)).isInstanceOfSatisfying(ClientPayload.PlanningStatusResult.class, status -> {
            assertThat(status.status()).isEqualTo("paused");
            assertThat(status.reason()).isEqualTo("max_iterations");
            assertThat(status.turnActive()).isTrue();
        });
        assertThat(sent.get(4))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("New token"));

        ActiveTurn newTurn = newTurnRef.get();
        newTurn.emitNext(new ClientPayload.CompleteResult(chatId, "new-msg", false));
        newTurn.emitComplete();
        chatFluxRegistry.release(chatId, newTurn);
    }

    @Test
    void handle_capturedTurnReleasedWithoutCompletion_terminatesReplayStream() throws Exception {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "old-msg", 1, "Old token"));
        ChatMemoryEntity userEntity = new ChatMemoryEntity();
        userEntity.setId(56L);
        userEntity.setChatId(chatId);
        userEntity.setMessageType(MessageRole.USER);
        userEntity.setMessageText("Hello");
        userEntity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(userEntity));
        AtomicBoolean released = new AtomicBoolean();
        List<ClientPayload> sent = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 112, params)
                .subscribe(
                        payload -> {
                            sent.add(payload);
                            if (payload instanceof ClientPayload.MessageResult && released.compareAndSet(false, true)) {
                                chatFluxRegistry.release(chatId, turn);
                            }
                        },
                        error -> completed.countDown(),
                        completed::countDown);

        assertThat(completed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(sent)
                .anyMatch(p ->
                        p instanceof ClientPayload.MessageChunkResult chunk && "Old token".equals(chunk.content()));
        assertThat(sent)
                .filteredOn(ClientPayload.CompleteResult.class::isInstance)
                .map(ClientPayload.CompleteResult.class::cast)
                .anySatisfy(complete -> {
                    assertThat(complete.messageId()).isNull();
                    assertThat(complete.turnActive()).isFalse();
                });
    }

    @Test
    void handle_activeCapturedTurnReleasedWithoutTerminalPayload_emitsInactiveComplete() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        List<ClientPayload> sent =
                collectComplete(handler.handle("ws-1", 113, params).doOnNext(payload -> {
                    if (payload instanceof ClientPayload.CompleteResult complete
                            && complete.messageId() == null
                            && Boolean.TRUE.equals(complete.turnActive())) {
                        chatFluxRegistry.release(chatId, turn);
                    }
                }));

        assertThat(sent).hasSize(3);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isNull();
            assertThat(complete.turnActive()).isTrue();
        });
        assertThat(sent.get(2)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.chatId()).isEqualTo(chatId);
            assertThat(complete.messageId()).isNull();
            assertThat(complete.messageCount()).isZero();
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void handle_turnStartsDuringReplay_isCapturedWithTurnActiveTrueAndLiveStream() {
        ActiveTurn turn = new ActiveTurn();
        AtomicBoolean claimed = new AtomicBoolean();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 105, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.ChatSubscriptionResult && claimed.compareAndSet(false, true)) {
                chatFluxRegistry.claim(chatId, turn);
            }
            if (payload instanceof ClientPayload.CompleteResult complete
                    && Boolean.TRUE.equals(complete.turnActive())) {
                turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token during replay"));
                turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1", false));
                turn.emitComplete();
            }
        });

        assertThat(sent).hasSize(4);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> assertThat(
                        complete.turnActive())
                .isTrue());
        assertThat(sent.get(2))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("Token during replay"));
        assertThat(sent.get(3)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> assertThat(
                        complete.turnActive())
                .isFalse());
    }

    @Test
    void handle_handoverDuringReplay_replaysSharedSuccessorStreamOnce() {
        ActiveTurn oldTurn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, oldTurn);
        assertThat(oldTurn.enqueue(new QueuedPrompt(teamId, UUID.randomUUID(), "model", "steer")))
                .isTrue();
        AtomicBoolean handedOver = new AtomicBoolean();
        List<ClientPayload> sent = new ArrayList<>();
        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());

        handler.handle("ws-1", 106, params).subscribe(payload -> {
            sent.add(payload);
            if (payload instanceof ClientPayload.ChatSubscriptionResult && handedOver.compareAndSet(false, true)) {
                ChatFluxRegistry.Handover.Successor handover =
                        (ChatFluxRegistry.Handover.Successor) chatFluxRegistry.handover(chatId, oldTurn);
                ActiveTurn successor = handover.turn();
                oldTurn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1", true));
                successor.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-2", 1, "Next turn"));
                successor.emitNext(new ClientPayload.CompleteResult(chatId, "msg-2", false));
                successor.emitComplete();
            }
        });

        assertThat(sent).hasSize(5);
        assertThat(sent.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent.get(1)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> assertThat(
                        complete.turnActive())
                .isTrue());
        assertThat(sent.get(2)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("msg-1");
            assertThat(complete.turnActive()).isTrue();
        });
        assertThat(sent.get(3))
                .isInstanceOfSatisfying(ClientPayload.MessageChunkResult.class, chunk -> assertThat(chunk.content())
                        .isEqualTo("Next turn"));
        assertThat(sent.get(4)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("msg-2");
            assertThat(complete.turnActive()).isFalse();
        });
    }

    @Test
    void handle_multipleSubscribersJoinMidStream_bothReceiveAllTokensFromBeginning() {
        ActiveTurn turn = new ActiveTurn();
        chatFluxRegistry.claim(chatId, turn);

        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token 0"));

        when(sessionRegistry.getUserId("ws-2")).thenReturn(Optional.of(userId.toString()));

        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());
        List<ClientPayload> sent1 = collect(handler.handle("ws-1", 201, params));
        List<ClientPayload> sent2 = collect(handler.handle("ws-2", 202, params));

        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token 1"));
        turn.emitNext(new ClientPayload.CompleteResult(chatId, "msg-1"));
        turn.emitComplete();

        assertThat(sent1.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent1.get(1)).isInstanceOf(ClientPayload.CompleteResult.class);
        assertThat(((ClientPayload.MessageChunkResult) sent1.get(2)).content()).isEqualTo("Token 0");
        assertThat(sent2.get(0)).isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        assertThat(sent2.get(1)).isInstanceOf(ClientPayload.CompleteResult.class);
        assertThat(((ClientPayload.MessageChunkResult) sent2.get(2)).content()).isEqualTo("Token 0");
    }

    @Test
    void handle_duplicateSubscriptionFromSameSession_acknowledgesWithoutReplayingHistory() {
        ChatMemoryEntity entity = new ChatMemoryEntity();
        entity.setId(7L);
        entity.setChatId(chatId);
        entity.setMessageType(MessageRole.USER);
        entity.setMessageText("hello");
        entity.setCreatedAt(Instant.now());
        when(chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(chatId)).thenReturn(List.of(entity));

        ClientRpcPayload.ChatSubscribe params =
                new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString());
        collectComplete(handler.handle("ws-1", 301, params));

        List<ClientPayload> duplicate = collectComplete(handler.handle("ws-1", 302, params));

        assertThat(duplicate).singleElement().isInstanceOf(ClientPayload.ChatSubscriptionResult.class);
        ClientPayload.ChatSubscriptionResult ack = (ClientPayload.ChatSubscriptionResult) duplicate.getFirst();
        assertThat(ack.status()).isEqualTo("subscribed");
        assertThat(ack.chatId()).isEqualTo(chatId);
        verify(chatMemoryRepository, times(1)).findByChatIdOrderByCreatedAtAsc(chatId);
    }

    @Test
    void handle_notAuthenticated_throwsNotAuthenticatedError() {
        when(sessionRegistry.getUserId("ws-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> handler.handle(
                        "ws-1", 1, new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString())))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.NOT_AUTHENTICATED));
    }

    @Test
    void handle_invalidChatId_throwsInvalidParamsError() {
        assertThatThrownBy(() ->
                        handler.handle("ws-1", 1, new ClientRpcPayload.ChatSubscribe("not-a-uuid", teamId.toString())))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.INVALID_PARAMS));
    }

    @Test
    void handle_nonMemberTeam_throwsNotAuthorised() {
        TeamMemberRepository teamMemberRepository = mock(TeamMemberRepository.class);
        when(teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)).thenReturn(false);
        ClientChatSubscribeRpcHandler restricted = new ClientChatSubscribeRpcHandler(
                mock(ChatService.class),
                chatMemoryRepository,
                sessionRegistry,
                teamMemberRepository,
                mock(CanvasService.class),
                chatFluxRegistry,
                new ChatSubscriptionRegistry());

        assertThatThrownBy(() -> restricted.handle(
                        "ws-1", 1, new ClientRpcPayload.ChatSubscribe(chatId.toString(), teamId.toString())))
                .isInstanceOf(RpcErrorException.class)
                .satisfies(ex -> assertThat(((RpcErrorException) ex).error().code())
                        .isEqualTo(JsonRpcErrorCodes.NOT_AUTHORIZED));
    }
}
