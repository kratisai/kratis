package com.kratisai.controlplane.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.model.AgentHarness;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.testsupport.SlowTest;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.llm.HttpRequestMatcher;
import com.kratisai.controlplane.testsupport.llm.LlmMockScenarios;
import com.kratisai.controlplane.testsupport.llm.LlmResponseBuilders;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.junit.jupiter.api.Test;

@SpringIntegrationTest
@SlowTest(slotGroup = "END_TO_END", maxConcurrency = 4, lane = 1)
class CodexExecutionRealTest extends AbstractAgentExecutionRealTest {

    @Test
    void testCodexInstallationAndExecutionFlow() throws Exception {
        String dockerAccessibleBaseUrl = wireMockLlmServer.getBaseUrl(liteLLMProperties);
        ModelProvider modelProvider = testDataFactory.createModelProviderWithLiteLLM(
                testContext.team(),
                "Test Provider",
                ProviderType.OPENAI,
                "sk-mock-key-123",
                dockerAccessibleBaseUrl,
                List.of("gpt-4o"));
        executeAgentInstallationAndExecutionFlow(modelProvider);
    }

    @Override
    protected AgentHarness getHarness() {
        return AgentHarness.valueOf("CODEX");
    }

    @Override
    protected boolean verifySleepAfterExecution() {
        return true;
    }

    @Override
    protected String getExpectedAgentName() {
        return "@agentclientprotocol/codex-acp";
    }

    @Override
    protected List<ActivityType> getExpectedActivityTypes() {
        return List.of(ActivityType.COMMAND);
    }

    @Override
    protected void configureWireMockScenario() {
        LlmMockScenarios.openAiCompat(wireMockLlmServer);

        wireMockLlmServer.addMatcher(HttpRequestMatcher.builder()
                .contains("\"tools\"")
                .sseResponse(
                        LlmResponseBuilders.responsesSseToolCall(
                                "exec_command",
                                "{\"cmd\":\"echo '#!/bin/bash\\necho \\\"Hello Kratis - what a lovely day\\\"' > /kratis/workspace/kratis_task.sh\"}"))
                .maxMatches(1)
                .build());

        wireMockLlmServer.addMatcher(HttpRequestMatcher.builder()
                .contains("\"function_call_output\"")
                .sseResponse(
                        LlmResponseBuilders.responsesSseToolCall(
                                "exec_command",
                                "{\"cmd\":\"chmod +x /kratis/workspace/kratis_task.sh && bash /kratis/workspace/kratis_task.sh\"}"))
                .maxMatches(1)
                .build());

        wireMockLlmServer.addMatcher(HttpRequestMatcher.builder()
                .condition(body -> countFunctionCallOutputs(body) >= 2)
                .sseResponse(LlmResponseBuilders.responsesSseText("Task complete."))
                .maxMatches(2)
                .build());
    }

    @Override
    protected int getExpectedMinimumLlmRequests() {
        return 2;
    }

    @Override
    protected int getExpectedHitlRequestCount() {
        return 0;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static int countFunctionCallOutputs(String body) {
        try {
            JsonNode input = MAPPER.readTree(body).path("input");
            if (!input.isArray()) {
                return 0;
            }
            int count = 0;
            for (JsonNode item : input) {
                if ("function_call_output".equals(item.path("type").asText())) {
                    count++;
                }
            }
            return count;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    protected List<ExpectedFile> getExpectedFiles() {
        return List.of(
                ExpectedFile.withContent("/kratis/workspace/kratis_task.sh", "Hello Kratis - what a lovely day"));
    }

    @Override
    protected String getExpectedToolOutputSubstring() {
        return "Hello Kratis - what a lovely day";
    }
}
