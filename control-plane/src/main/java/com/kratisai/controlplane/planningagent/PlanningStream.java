package com.kratisai.controlplane.planningagent;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * Per-turn write handle over the planning chat stream. The underlying reactive sink rejects
 * concurrent emissions ({@code FAIL_NON_SERIALIZED}), and emissions race across the loop thread,
 * the parallel {@code agentToolExecutor} tool threads, and turn completion in {@link
 * PlanningAgentService}. Owning the lock here — instead of callers synchronizing on a sink
 * parameter — guarantees every emitter shares exactly one monitor for the turn's lifetime.
 */
public final class PlanningStream {

    private static final Logger log = LoggerFactory.getLogger(PlanningStream.class);

    private final Sinks.Many<ClientPayload.ChatStreamPayload> sink;

    public PlanningStream(Sinks.Many<ClientPayload.ChatStreamPayload> sink) {
        this.sink = Objects.requireNonNull(sink, "sink is required");
    }

    /** The subscriber-facing stream for the {@code ChatFluxRegistry} entry of the turn. */
    public Flux<ClientPayload.ChatStreamPayload> flux() {
        return sink.asFlux();
    }

    public void emitNext(ClientPayload.ChatStreamPayload payload) {
        Sinks.EmitResult emitResult;
        synchronized (this) {
            emitResult = sink.tryEmitNext(payload);
        }
        if (emitResult.isFailure()) {
            log.warn("Dropped {} for planning stream: {}", payload.getClass().getSimpleName(), emitResult);
        }
    }

    public void emitComplete() {
        Sinks.EmitResult emitResult;
        synchronized (this) {
            emitResult = sink.tryEmitComplete();
        }
        if (emitResult.isFailure()) {
            log.warn("Failed to complete planning stream: {}", emitResult);
        }
    }

    static final String TOOL_CONTEXT_KEY = "stream";

    static PlanningStream from(ToolContext toolContext) {
        return (PlanningStream) toolContext.getContext().get(TOOL_CONTEXT_KEY);
    }
}
