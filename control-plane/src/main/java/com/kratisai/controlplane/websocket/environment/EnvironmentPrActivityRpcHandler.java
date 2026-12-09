package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.service.PullRequestAgentService;
import java.util.UUID;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** Handles {@code env.pr_activity}: the control plane proxies the paginated PR activity feed. */
@Component
public class EnvironmentPrActivityRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.PrActivity, EnvironmentResponsePayload> {

    private final EnvironmentExecutionGuard executionGuard;
    private final PullRequestAgentService pullRequestAgentService;

    public EnvironmentPrActivityRpcHandler(
            EnvironmentExecutionGuard executionGuard, PullRequestAgentService pullRequestAgentService) {
        this.executionGuard = executionGuard;
        this.pullRequestAgentService = pullRequestAgentService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.PrActivity.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.PrActivity> getPayloadType() {
        return EnvironmentRpcPayload.PrActivity.class;
    }

    @Override
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.PrActivity params) {
        UUID executionId =
                executionGuard.requireExecutionIdInEnvironment(sessionId, UUID.fromString(params.executionId()));
        return Flux.just(pullRequestAgentService.listActivity(
                executionId,
                params.prNumber(),
                params.cursor(),
                params.limit(),
                Boolean.TRUE.equals(params.unresolvedOnly()),
                Boolean.TRUE.equals(params.includeOutdated()),
                Boolean.TRUE.equals(params.failedOnly())));
    }
}
