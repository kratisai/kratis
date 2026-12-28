package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * Per-chat active turn state: replayable output stream, hard-cancel signal, in-memory steering
 * queue, and lifecycle state. All state transitions are serialized on this turn's monitor so
 * enqueue and handover cannot lose a prompt.
 */
public final class ActiveTurn {

    private static final Logger log = LoggerFactory.getLogger(ActiveTurn.class);

    private final SharedStream shared;
    private final Sinks.Empty<Void> cancelSignal = Sinks.empty();
    private final Queue<QueuedPrompt> pending = new ArrayDeque<>();
    private final List<String> userRowIds = new ArrayList<>();
    private boolean closed;
    private volatile boolean cancelled;

    public ActiveTurn() {
        this(new SharedStream());
    }

    ActiveTurn(ActiveTurn finished) {
        this(finished.shared);
    }

    private ActiveTurn(SharedStream shared) {
        this.shared = shared;
    }

    public Flux<ClientPayload.ChatStreamPayload> flux() {
        return shared.stream.asFlux();
    }

    public boolean sharesStreamWith(ActiveTurn other) {
        return shared == other.shared;
    }

    /** Completes when this turn is hard-cancelled. */
    public Flux<Void> cancelSignal() {
        return cancelSignal.asMono().flux();
    }

    public void emitNext(ClientPayload.ChatStreamPayload payload) {
        Sinks.EmitResult emitResult;
        synchronized (shared.emitLock) {
            emitResult = shared.stream.tryEmitNext(payload);
        }
        if (emitResult.isFailure()) {
            log.warn("Dropped {} for planning stream: {}", payload.getClass().getSimpleName(), emitResult);
        }
    }

    public void emitComplete() {
        synchronized (shared.emitLock) {
            if (shared.completed) {
                return;
            }
            Sinks.EmitResult emitResult = shared.stream.tryEmitComplete();
            if (emitResult.isSuccess() || emitResult == Sinks.EmitResult.FAIL_TERMINATED) {
                shared.completed = true;
                return;
            }
            log.warn("Failed to complete planning stream: {}", emitResult);
        }
    }

    boolean isCompleted() {
        synchronized (shared.emitLock) {
            return shared.completed;
        }
    }

    /** Appends a steering prompt. Returns false once the turn is closed for handover. */
    public boolean enqueue(QueuedPrompt prompt) {
        synchronized (this) {
            if (closed) {
                return false;
            }
            pending.add(prompt);
            return true;
        }
    }

    /**
     * Drains every queued prompt. A drain is a removal and never starts another turn. A cancelled
     * turn does not drain: prompts sent after cancel stay queued for the handover successor.
     */
    public List<QueuedPrompt> drainPending() {
        synchronized (this) {
            if (cancelled || pending.isEmpty()) {
                return List.of();
            }
            List<QueuedPrompt> drained = new ArrayList<>(pending);
            pending.clear();
            return drained;
        }
    }

    /** Hard-cancel: clear the steering queue and abort the in-flight LLM call. */
    public void cancel() {
        synchronized (this) {
            cancelled = true;
            pending.clear();
        }
        cancelSignal.tryEmitEmpty();
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public void trackUserRowId(String messageId) {
        if (messageId == null) {
            return;
        }
        synchronized (this) {
            userRowIds.add(messageId);
        }
    }

    public List<String> userRowIds() {
        synchronized (this) {
            return List.copyOf(userRowIds);
        }
    }

    // --- Lifecycle helpers owned by ChatFluxRegistry; callers must hold this turn's monitor. ---

    synchronized void closeLocked() {
        closed = true;
    }

    synchronized void clearPendingLocked() {
        pending.clear();
    }

    synchronized QueuedPrompt pollPendingLocked() {
        return pending.poll();
    }

    synchronized List<QueuedPrompt> drainPendingLocked() {
        if (pending.isEmpty()) {
            return List.of();
        }
        List<QueuedPrompt> drained = new ArrayList<>(pending);
        pending.clear();
        return drained;
    }

    synchronized void enqueueAllLocked(List<QueuedPrompt> prompts) {
        pending.addAll(prompts);
    }

    private static final class SharedStream {
        private final Sinks.Many<ClientPayload.ChatStreamPayload> stream =
                Sinks.many().replay().all();
        private final Object emitLock = new Object();
        private boolean completed;
    }
}
