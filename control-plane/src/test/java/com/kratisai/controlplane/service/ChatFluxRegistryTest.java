package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChatFluxRegistryTest {

    private ChatFluxRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new ChatFluxRegistry();
    }

    @Test
    void claim_installsTurnAndGetReturnsItsFlux() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();

        assertThat(registry.claim(chatId, turn)).isEqualTo(new ChatFluxRegistry.Claim.Claimed(turn));
        assertThat(registry.containsKey(chatId)).isTrue();
        assertThat(registry.size()).isEqualTo(1);
        assertThat(registry.activeChatIds()).containsExactly(chatId);
        assertThat(registry.get(chatId)).isSameAs(turn.flux());
        assertThat(registry.active(chatId)).isSameAs(turn);
    }

    @Test
    void claim_returnsBusyWithExistingTurn() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn first = new ActiveTurn();
        ActiveTurn second = new ActiveTurn();

        registry.claim(chatId, first);

        assertThat(registry.claim(chatId, second)).isEqualTo(new ChatFluxRegistry.Claim.Busy(first));
        assertThat(registry.active(chatId)).isSameAs(first);
    }

    @Test
    void subscriberCancellation_doesNotRemoveRegisteredTurn() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);

        turn.flux().subscribe().dispose();

        assertThat(registry.containsKey(chatId)).isTrue();
        assertThat(registry.get(chatId)).isSameAs(turn.flux());
    }

    @Test
    void release_removesOnlyMatchingTurn() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn first = new ActiveTurn();
        ActiveTurn second = new ActiveTurn();
        registry.claim(chatId, first);

        registry.release(chatId, second);
        assertThat(registry.active(chatId)).isSameAs(first);

        registry.release(chatId, first);
        assertThat(registry.containsKey(chatId)).isFalse();
        assertThat(registry.get(chatId)).isNull();
    }

    @Test
    void release_emitsInactiveCompleteAndCompletesOpenReplayStream() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);
        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        List<Boolean> completed = new ArrayList<>();
        turn.flux().subscribe(received::add, ignored -> {}, () -> completed.add(true));
        turn.emitNext(new ClientPayload.MessageChunkResult(chatId, "msg-1", 1, "Token"));

        registry.release(chatId, turn);

        assertThat(completed).containsExactly(true);
        assertThat(received).hasSize(2);
        assertThat(received.get(1)).isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.chatId()).isEqualTo(chatId);
            assertThat(complete.messageId()).isNull();
            assertThat(complete.messageCount()).isZero();
            assertThat(complete.turnActive()).isFalse();
        });
        assertThat(registry.containsKey(chatId)).isFalse();
    }

    @Test
    void releaseWithTerminal_emitsPayloadBeforeCompletingStream() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);
        List<ClientPayload.ChatStreamPayload> received = new ArrayList<>();
        List<Boolean> completed = new ArrayList<>();
        turn.flux().subscribe(received::add, ignored -> {}, () -> completed.add(true));

        registry.releaseWithTerminal(chatId, turn, new ClientPayload.CompleteResult(chatId, "msg-1", false));

        assertThat(completed).containsExactly(true);
        assertThat(received).singleElement().isInstanceOfSatisfying(ClientPayload.CompleteResult.class, complete -> {
            assertThat(complete.messageId()).isEqualTo("msg-1");
            assertThat(complete.turnActive()).isFalse();
        });
        assertThat(registry.containsKey(chatId)).isFalse();
    }

    @Test
    void handover_withoutQueuedPrompt_releasesSlot() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);

        assertThat(registry.handover(chatId, turn)).isEqualTo(new ChatFluxRegistry.Handover.Released());
        assertThat(registry.containsKey(chatId)).isFalse();
    }

    @Test
    void handover_withQueuedPrompt_installsSuccessorAndMovesRemainingQueue() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);
        QueuedPrompt first = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "first");
        QueuedPrompt second = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "second");
        QueuedPrompt third = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "third");
        assertThat(turn.enqueue(first)).isTrue();
        assertThat(turn.enqueue(second)).isTrue();
        assertThat(turn.enqueue(third)).isTrue();

        ChatFluxRegistry.Handover handover = registry.handover(chatId, turn);

        assertThat(handover).isInstanceOfSatisfying(ChatFluxRegistry.Handover.Successor.class, successor -> {
            assertThat(successor.prompt()).isEqualTo(first);
            assertThat(registry.active(chatId)).isSameAs(successor.turn());
            assertThat(successor.turn().drainPending()).containsExactly(second, third);
        });
        assertThat(turn.enqueue(first)).isFalse();
        assertThat(turn.flux().subscribe()).isNotNull();
    }

    @Test
    void captureTurns_recordsSequentialTurnsAndReturnsActiveAtClose() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn first = new ActiveTurn();
        registry.claim(chatId, first);
        ChatFluxRegistry.TurnCapture capture = registry.captureTurns(chatId);
        registry.release(chatId, first);
        ActiveTurn second = new ActiveTurn();
        registry.claim(chatId, second);

        ChatFluxRegistry.CaptureSnapshot snapshot = capture.close();

        assertThat(snapshot.turns()).containsExactly(first, second);
        assertThat(snapshot.active()).isSameAs(second);
    }

    @Test
    void captureTurns_handoverSuccessorSharesCapturedStream() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn first = new ActiveTurn();
        registry.claim(chatId, first);
        assertThat(first.enqueue(new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "next")))
                .isTrue();
        ChatFluxRegistry.TurnCapture capture = registry.captureTurns(chatId);

        ChatFluxRegistry.Handover.Successor handover =
                (ChatFluxRegistry.Handover.Successor) registry.handover(chatId, first);
        ChatFluxRegistry.CaptureSnapshot snapshot = capture.close();

        assertThat(snapshot.turns()).containsExactly(first);
        assertThat(snapshot.active()).isSameAs(handover.turn());
    }

    @Test
    void claim_isAtomicUnderConcurrency() throws Exception {
        UUID chatId = UUID.randomUUID();
        int contenders = 8;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        CountDownLatch ready = new CountDownLatch(contenders);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ChatFluxRegistry.Claim>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < contenders; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return registry.claim(chatId, new ActiveTurn());
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ChatFluxRegistry.Claim> claims = new ArrayList<>();
            for (Future<ChatFluxRegistry.Claim> future : futures) {
                claims.add(future.get(5, TimeUnit.SECONDS));
            }

            List<ActiveTurn> claimedTurns = claims.stream()
                    .filter(ChatFluxRegistry.Claim.Claimed.class::isInstance)
                    .map(claim -> ((ChatFluxRegistry.Claim.Claimed) claim).turn())
                    .toList();
            assertThat(claimedTurns).hasSize(1);
            ActiveTurn winner = claimedTurns.getFirst();
            assertThat(registry.active(chatId)).isSameAs(winner);
            assertThat(claims)
                    .filteredOn(ChatFluxRegistry.Claim.Busy.class::isInstance)
                    .hasSize(contenders - 1)
                    .allSatisfy(claim -> assertThat(((ChatFluxRegistry.Claim.Busy) claim).turn())
                            .isSameAs(winner));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enqueue_afterHandover_landsInSuccessorAndOldTurnRejects() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);
        QueuedPrompt first = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "first");
        assertThat(turn.enqueue(first)).isTrue();

        ChatFluxRegistry.Handover handover = registry.handover(chatId, turn);
        assertThat(handover).isInstanceOf(ChatFluxRegistry.Handover.Successor.class);
        ActiveTurn successor = ((ChatFluxRegistry.Handover.Successor) handover).turn();

        QueuedPrompt late = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "late");
        assertThat(turn.enqueue(late)).isFalse();
        assertThat(registry.enqueue(chatId, late)).isTrue();
        assertThat(successor.drainPending()).containsExactly(late);
    }

    @Test
    void handover_successorSharesEmissionLockWithFinishedTurn() throws Exception {
        UUID chatId = UUID.randomUUID();
        ActiveTurn finished = new ActiveTurn();
        registry.claim(chatId, finished);
        assertThat(finished.enqueue(new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "next")))
                .isTrue();
        ChatFluxRegistry.Handover.Successor handover =
                (ChatFluxRegistry.Handover.Successor) registry.handover(chatId, finished);
        ActiveTurn successor = handover.turn();

        List<ClientPayload.ChatStreamPayload> received = new CopyOnWriteArrayList<>();
        successor.flux().subscribe(received::add);

        int threads = 6;
        int perThread = 300;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                int thread = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    ActiveTurn emitter = thread % 2 == 0 ? finished : successor;
                    for (int i = 0; i < perThread; i++) {
                        emitter.emitNext(
                                new ClientPayload.MessageChunkResult(chatId, "msg-" + thread, 1, thread + ":" + i));
                    }
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(received).hasSize(threads * perThread);
    }

    @Test
    void enqueue_withoutActiveTurn_isRejected() {
        QueuedPrompt prompt = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "orphan");

        assertThat(registry.enqueue(UUID.randomUUID(), prompt)).isFalse();
    }

    @Test
    void cancelledTurn_doesNotDrainPromptsQueuedAfterCancelForSuccessor() {
        UUID chatId = UUID.randomUUID();
        ActiveTurn turn = new ActiveTurn();
        registry.claim(chatId, turn);
        QueuedPrompt beforeCancel = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "before");
        assertThat(turn.enqueue(beforeCancel)).isTrue();

        turn.cancel();
        assertThat(turn.isCancelled()).isTrue();
        assertThat(turn.drainPending()).isEmpty();

        QueuedPrompt afterCancel = new QueuedPrompt(UUID.randomUUID(), UUID.randomUUID(), "m", "after");
        assertThat(registry.enqueue(chatId, afterCancel)).isTrue();
        ChatFluxRegistry.Handover handover = registry.handover(chatId, turn);
        assertThat(handover).isInstanceOfSatisfying(ChatFluxRegistry.Handover.Successor.class, successor -> assertThat(
                        successor.prompt())
                .isEqualTo(afterCancel));
    }
}
