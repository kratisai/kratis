package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.service.PullRequestAgentService;
import java.util.UUID;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** Handles {@code env.pr_activity_item}: full body and check detail for one activity item. */
@Component
public class EnvironmentPrActivityItemRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.PrActivityItem, EnvironmentResponsePayload> {

    private final EnvironmentExecutionGuard executionGuard;
    private final PullRequestAgentService pullRequestAgentService;

    public EnvironmentPrActivityItemRpcHandler(
            EnvironmentExecutionGuard executionGuard, PullRequestAgentService pullRequestAgentService) {
        this.executionGuard = executionGuard;
        this.pullRequestAgentService = pullRequestAgentService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.PrActivityItem.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.PrActivityItem> getPayloadType() {
        return EnvironmentRpcPayload.PrActivityItem.class;
    }

    @Override
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.PrActivityItem params) {
        UUID executionId =
                executionGuard.requireExecutionIdInEnvironment(sessionId, UUID.fromString(params.executionId()));
        return Flux.just(pullRequestAgentService.getActivityItem(
                executionId, params.prNumber(), params.itemId(), Boolean.TRUE.equals(params.includeLogs())));
    }
}
