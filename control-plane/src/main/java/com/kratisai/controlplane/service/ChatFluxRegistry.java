package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * Registry holding active turns by chatId so late-joining WebSocket subscribers can attach to
 * in-progress streams. Entries live for the duration of the turn chain, independent of how many
 * subscribers are attached.
 */
@Component
public class ChatFluxRegistry {

    public sealed interface Claim permits Claim.Claimed, Claim.Busy {
        record Claimed(ActiveTurn turn) implements Claim {}

        record Busy(ActiveTurn turn) implements Claim {}
    }

    public sealed interface Handover permits Handover.Successor, Handover.Released {
        record Successor(ActiveTurn turn, QueuedPrompt prompt) implements Handover {}

        record Released() implements Handover {}
    }

    public record CaptureSnapshot(List<ActiveTurn> turns, ActiveTurn active) {}

    private final Map<UUID, ActiveTurn> activeTurns = new ConcurrentHashMap<>();
    private final Map<UUID, List<TurnCapture>> activeCaptures = new HashMap<>();

    /** Atomically claim the chat slot for a new turn. */
    public Claim claim(UUID chatId, ActiveTurn turn) {
        synchronized (this) {
            ActiveTurn existing = activeTurns.putIfAbsent(chatId, turn);
            if (existing != null) {
                return new Claim.Busy(existing);
            }
            notifyCapturesLocked(chatId, turn);
            return new Claim.Claimed(turn);
        }
    }

    public TurnCapture captureTurns(UUID chatId) {
        synchronized (this) {
            TurnCapture capture = new TurnCapture(this, chatId);
            ActiveTurn active = activeTurns.get(chatId);
            if (active != null) {
                capture.record(active);
            }
            activeCaptures.computeIfAbsent(chatId, ignored -> new ArrayList<>()).add(capture);
            return capture;
        }
    }

    private CaptureSnapshot closeCapture(TurnCapture capture) {
        synchronized (this) {
            synchronized (capture) {
                if (!capture.closed) {
                    capture.closed = true;
                    removeCaptureLocked(capture);
                    capture.snapshot = new CaptureSnapshot(List.copyOf(capture.turns), activeTurns.get(capture.chatId));
                }
                return capture.snapshot;
            }
        }
    }

    private void cancelCapture(TurnCapture capture) {
        synchronized (this) {
            synchronized (capture) {
                if (!capture.closed) {
                    capture.closed = true;
                    removeCaptureLocked(capture);
                }
            }
        }
    }

    private void removeCaptureLocked(TurnCapture capture) {
        List<TurnCapture> captures = activeCaptures.get(capture.chatId);
        if (captures == null) {
            return;
        }
        captures.remove(capture);
        if (captures.isEmpty()) {
            activeCaptures.remove(capture.chatId);
        }
    }

    private void notifyCapturesLocked(UUID chatId, ActiveTurn turn) {
        List<TurnCapture> captures = activeCaptures.get(chatId);
        if (captures == null) {
            return;
        }
        for (TurnCapture capture : captures) {
            capture.record(turn);
        }
    }

    /** Enqueue a steering prompt on the currently active turn, if any and still open. */
    public boolean enqueue(UUID chatId, QueuedPrompt prompt) {
        ActiveTurn turn = activeTurns.get(chatId);
        return turn != null && turn.enqueue(prompt);
    }

    public ActiveTurn active(UUID chatId) {
        return activeTurns.get(chatId);
    }

    /**
     * Atomically finish a turn: if a queued prompt exists, pop it and install a successor turn
     * holding the remaining queue; otherwise release the chat slot. The finished turn is closed
     * under its monitor so concurrent enqueue attempts either land in the handover or are rejected.
     */
    public Handover handover(UUID chatId, ActiveTurn finished) {
        synchronized (this) {
            synchronized (finished) {
                finished.closeLocked();
                QueuedPrompt next = finished.pollPendingLocked();
                List<QueuedPrompt> remaining = finished.drainPendingLocked();
                if (next == null) {
                    activeTurns.remove(chatId, finished);
                    return new Handover.Released();
                }
                ActiveTurn successor = new ActiveTurn(finished);
                successor.enqueueAllLocked(remaining);
                if (activeTurns.replace(chatId, finished, successor)) {
                    notifyCapturesLocked(chatId, successor);
                    return new Handover.Successor(successor, next);
                }
                activeTurns.remove(chatId, finished);
                return new Handover.Released();
            }
        }
    }

    public void release(UUID chatId, ActiveTurn turn) {
        releaseWithTerminal(chatId, turn, new ClientPayload.CompleteResult(chatId, 0, false));
    }

    public void releaseWithTerminal(UUID chatId, ActiveTurn turn, ClientPayload.ChatStreamPayload terminalPayload) {
        boolean removed;
        synchronized (this) {
            synchronized (turn) {
                turn.closeLocked();
                turn.clearPendingLocked();
                removed = activeTurns.remove(chatId, turn);
            }
        }
        if (!removed || turn.isCompleted()) {
            return;
        }
        turn.emitNext(terminalPayload);
        turn.emitComplete();
    }

    public Flux<ClientPayload.ChatStreamPayload> get(UUID chatId) {
        ActiveTurn turn = activeTurns.get(chatId);
        return turn != null ? turn.flux() : null;
    }

    public boolean containsKey(UUID chatId) {
        return activeTurns.containsKey(chatId);
    }

    public Set<UUID> activeChatIds() {
        return Set.copyOf(activeTurns.keySet());
    }

    public int size() {
        return activeTurns.size();
    }

    public static final class TurnCapture {
        private final ChatFluxRegistry registry;
        private final UUID chatId;
        private final List<ActiveTurn> turns = new ArrayList<>();
        private boolean closed;
        private CaptureSnapshot snapshot;

        private TurnCapture(ChatFluxRegistry registry, UUID chatId) {
            this.registry = registry;
            this.chatId = chatId;
        }

        private synchronized void record(ActiveTurn turn) {
            if (closed) {
                return;
            }
            boolean seen = turns.stream().anyMatch(existing -> existing == turn || existing.sharesStreamWith(turn));
            if (!seen) {
                turns.add(turn);
            }
        }

        public CaptureSnapshot close() {
            return registry.closeCapture(this);
        }

        public void cancel() {
            registry.cancelCapture(this);
        }
    }
}
