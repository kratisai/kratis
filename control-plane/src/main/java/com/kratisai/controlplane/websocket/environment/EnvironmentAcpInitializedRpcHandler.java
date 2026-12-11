package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.event.SandboxExecutionAcpInitializedEvent;
import com.kratisai.controlplane.service.SandboxExecutionService;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

/**
 * Handles {@code env.acp_initialized} JSON-RPC notifications from the sidecar. On the initial
 * launch it records the session metadata and does not dispatch a prompt. With {@code
 * reconnect=true} the sidecar has replayed all state stored during the disconnect, so the
 * environment becomes {@code CONNECTED} and the execution reconcile runs from here on.
 */
@Component
public class EnvironmentAcpInitializedRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.AcpInitialized, EnvironmentResponsePayload> {
    private static final Logger logger = LoggerFactory.getLogger(EnvironmentAcpInitializedRpcHandler.class);

    private final EnvironmentExecutionGuard executionGuard;
    private final SandboxExecutionService sandboxExecutionService;
    private final ApplicationEventPublisher eventPublisher;

    public EnvironmentAcpInitializedRpcHandler(
            EnvironmentExecutionGuard executionGuard,
            SandboxExecutionService sandboxExecutionService,
            ApplicationEventPublisher eventPublisher) {
        this.executionGuard = executionGuard;
        this.sandboxExecutionService = sandboxExecutionService;
        this.eventPublisher = eventPublisher;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.AcpInitialized.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.AcpInitialized> getPayloadType() {
        return EnvironmentRpcPayload.AcpInitialized.class;
    }

    @Override
    @Transactional
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.AcpInitialized params) {
        UUID execId = UUID.fromString(params.executionId());
        SandboxExecution execution = executionGuard.requireExecutionInEnvironment(sessionId, execId);

        String acpSessionId = params.sessionId();
        String agentName = params.agentName();
        String agentVersion = params.agentVersion();

        logger.info(
                "ACP initialized for execution {} (sessionId={}, agentName={}, agentVersion={}, reconnect={})",
                execution.getId(),
                acpSessionId,
                agentName,
                agentVersion,
                params.reconnect());

        eventPublisher.publishEvent(new SandboxExecutionAcpInitializedEvent(
                execution.getChat().getTeam().getId(), execution.getId(), acpSessionId, agentName, agentVersion));

        if (Boolean.TRUE.equals(params.reconnect())) {
            sandboxExecutionService.completeReconnectionBarrier(
                    execution.getEnvironment().getId());
        }

        return Flux.empty();
    }
}
