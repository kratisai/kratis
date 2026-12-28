package com.kratisai.controlplane.planningagent;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.service.ActiveTurn;
import java.util.Objects;
import org.springframework.ai.chat.model.ToolContext;
import reactor.core.publisher.Flux;

/**
 * Per-turn write handle over the planning chat stream. All emissions and lifecycle state are
 * serialized by the owning {@link ActiveTurn}, which is shared by the loop thread, parallel tool
 * threads and turn completion in {@code PlanningAgentService}.
 */
public final class PlanningStream {

    private final ActiveTurn turn;

    public PlanningStream(ActiveTurn turn) {
        this.turn = Objects.requireNonNull(turn, "turn is required");
    }

    /** The subscriber-facing stream for the {@code ChatFluxRegistry} entry of the turn. */
    public Flux<ClientPayload.ChatStreamPayload> flux() {
        return turn.flux();
    }

    public void emitNext(ClientPayload.ChatStreamPayload payload) {
        turn.emitNext(payload);
    }

    public void emitComplete() {
        turn.emitComplete();
    }

    static final String TOOL_CONTEXT_KEY = "stream";

    static PlanningStream from(ToolContext toolContext) {
        return (PlanningStream) toolContext.getContext().get(TOOL_CONTEXT_KEY);
    }
}
