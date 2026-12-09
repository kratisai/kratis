package com.kratisai.controlplane.websocket.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResultType;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.service.PullRequestAgentService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class EnvironmentPrRpcHandlersTest {

    private final EnvironmentExecutionGuard executionGuard = mock(EnvironmentExecutionGuard.class);
    private final PullRequestAgentService pullRequestAgentService = mock(PullRequestAgentService.class);
    private final String sessionId = "session-1";
    private final UUID executionId = UUID.randomUUID();

    @Test
    void prActivityHandlerDelegates() {
        when(executionGuard.requireExecutionIdInEnvironment(sessionId, executionId))
                .thenReturn(executionId);
        when(pullRequestAgentService.listActivity(executionId, 5L, "cursor-1", 10, true, false, true))
                .thenReturn(new EnvironmentResponsePayload.PrActivityResult(
                        EnvironmentResultType.ENV_PR_ACTIVITY,
                        5L,
                        "OPEN",
                        "url",
                        "feat",
                        "main",
                        "sha",
                        EnvironmentResponsePayload.ChecksOverallState.FAILED,
                        0,
                        null,
                        List.of()));

        EnvironmentPrActivityRpcHandler handler =
                new EnvironmentPrActivityRpcHandler(executionGuard, pullRequestAgentService);
        Flux<EnvironmentResponsePayload> result = handler.handle(
                sessionId,
                "1",
                new EnvironmentRpcPayload.PrActivity(executionId.toString(), 5L, "cursor-1", 10, true, false, true));

        assertThat(result.blockFirst()).isInstanceOf(EnvironmentResponsePayload.PrActivityResult.class);
        assertThat(handler.getMethodName()).isEqualTo("env.pr_activity");
        assertThat(handler.getPayloadType()).isEqualTo(EnvironmentRpcPayload.PrActivity.class);
    }

    @Test
    void prActivityItemHandlerDelegates() {
        when(executionGuard.requireExecutionIdInEnvironment(sessionId, executionId))
                .thenReturn(executionId);
        EnvironmentResponsePayload.PrActivityItem item = new EnvironmentResponsePayload.PrActivityItem(
                "check:1",
                "ci",
                "2026-12-08T10:15:00Z",
                "2026-12-08T10:10:00Z",
                EnvironmentResponsePayload.ActivityItemState.FAILURE,
                "build",
                "https://ci.example/1",
                null,
                null,
                false,
                null,
                null,
                false,
                0,
                4,
                "boom",
                "boom",
                List.of(),
                "boom",
                List.of());
        when(pullRequestAgentService.getActivityItem(executionId, 5L, "check:1", true))
                .thenReturn(new EnvironmentResponsePayload.PrActivityItemResult(
                        EnvironmentResultType.ENV_PR_ACTIVITY_ITEM, 5L, item));

        EnvironmentPrActivityItemRpcHandler handler =
                new EnvironmentPrActivityItemRpcHandler(executionGuard, pullRequestAgentService);
        Flux<EnvironmentResponsePayload> result = handler.handle(
                sessionId, "1", new EnvironmentRpcPayload.PrActivityItem(executionId.toString(), 5L, "check:1", true));

        assertThat(result.blockFirst()).isInstanceOf(EnvironmentResponsePayload.PrActivityItemResult.class);
        assertThat(handler.getMethodName()).isEqualTo("env.pr_activity_item");
        assertThat(handler.getPayloadType()).isEqualTo(EnvironmentRpcPayload.PrActivityItem.class);
    }
}
