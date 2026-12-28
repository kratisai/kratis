package com.kratisai.controlplane.planningagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.model.ChatMemoryEntity;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.User;
import com.kratisai.controlplane.repository.AgentChatMemoryRepository;
import com.kratisai.controlplane.repository.ModelProviderRepository;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.ScratchpadService;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.llm.FakeChatModel;
import com.kratisai.controlplane.testsupport.llm.PromptMatcher;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end integration test for the PlanningAgentService's full ReAct loop.
 *
 * <p>Validates the complete PlanningAgent flow: 1. LLM call with tool definitions 2. Tool call
 * detection in AssistantMessage 3. Parallel tool execution via CompletableFuture 4. Tool results
 * returned to LLM 5. Final response streamed to client
 */
@SpringIntegrationTest
class PlanningAgentIntegrationTest extends AgentTestHarness {

    @Autowired
    private PlanningAgentService planningAgentService;

    @Autowired
    private FakeChatModel mockModel;

    @Autowired
    private ScratchpadService scratchpadService;

    @Autowired
    private ChatService chatService;

    @Autowired
    private ModelProviderRepository modelProviderRepo;

    @Autowired
    private AgentChatMemoryRepository chatMemoryRepository;

    private UUID sessionId;
    private UUID teamId;
    private UUID providerId;

    @BeforeEach
    void setUp() throws Exception {
        cleanDatabase();

        // Create a user via the auth API (needed for team creation)
        setupTeamAndLogin();

        // Find the user that was just created
        var users = userRepo.findAll();
        assertThat(users).isNotEmpty();
        User user = users.getFirst();

        Team team = createTeamWithProvider(user.getId());
        teamId = team.getId();
        providerId =
                modelProviderRepo.findFirstByTeamIdAndIsActiveTrue(teamId).get().getId();
        sessionId = UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    @Test
    void shouldStreamResponseWithoutToolCalls() {
        // Simple response with no tool calls - agent should exit after first LLM call
        mockModel.addMatcher(PromptMatcher.builder()
                .response("Hello, I am Kratis, your planning agent.")
                .build());

        var result = started(
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Hello, who are you?"));

        // Collect all chunks and verify the response is present
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r)
                                .content()
                                .contains("Hello, I am Kratis, your planning agent."));

        // Verify the mock was called
        assertThat(mockModel.getInvocations().getLast().prompt()).isNotNull();
        assertThat(mockModel.getInvocations().size()).isEqualTo(1);
        assertThat(mockModel.getInvocations().getLast().modelName()).contains("gpt-4o");
    }

    @Test
    void shouldExecuteSingleToolAndReturnFinalResponse() {
        // Configure multi-turn ReAct loop:
        // Turn 1: LLM decides to call a tool
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Save a fact")
                .response(
                        "Let me save that fact for you.",
                        List.of(new ToolCall(
                                "call-1",
                                "function",
                                "save_to_scratchpad",
                                "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"User likes testing\"}")))
                .maxMatches(1)
                .build());
        // Turn 2: LLM provide final response after seeing tool result
        mockModel.addMatcher(PromptMatcher.builder()
                .hasToolResponse()
                .response("I've saved the fact. Is there anything else?")
                .build());

        var result = started(planningAgentService.submitPrompt(
                teamId, providerId, "gpt-4o", sessionId, "Save a fact that I like testing"));

        // Collect all streamed chunks
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        // Verify tool execution markers were emitted
        assertThat(results)
                .anyMatch(ClientPayload.TelemetryResult.class::isInstance)
                .anyMatch(r -> r instanceof ClientPayload.TelemetryResult
                        && ((ClientPayload.TelemetryResult) r)
                                .event()
                                .toString()
                                .contains("ToolStart"));

        // Verify the tool was actually executed (side effect)
        String facts = scratchpadService.getFactsAsString(sessionId);
        assertThat(facts).contains("User likes testing");

        // Verify final response was streamed
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r).content().contains("I've saved the fact"));

        // Verify two LLM calls were made (tool call + final response)
        assertThat(mockModel.getInvocations().size()).isEqualTo(2);
    }

    @Test
    void shouldExecuteMultipleToolsInParallel() {
        // Configure mock to request 3 tool calls simultaneously
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Save facts A, B, and C")
                .response(
                        "Saving multiple facts...",
                        List.of(
                                new ToolCall(
                                        "call-1",
                                        "function",
                                        "save_to_scratchpad",
                                        "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"Fact A\"}"),
                                new ToolCall(
                                        "call-2",
                                        "function",
                                        "save_to_scratchpad",
                                        "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"Fact B\"}"),
                                new ToolCall(
                                        "call-3",
                                        "function",
                                        "save_to_scratchpad",
                                        "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"Fact C\"}")))
                .maxMatches(1)
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .hasToolResponse()
                .response("All facts have been saved.")
                .build());

        var result = started(
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Save facts A, B, and C"));

        // Collect all streamed chunks - wait for completion
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        // Verify all 3 tool start markers appear
        long toolStartCount = results.stream()
                .filter(ClientPayload.TelemetryResult.class::isInstance)
                .filter(r ->
                        ((ClientPayload.TelemetryResult) r).event().toString().contains("ToolStart"))
                .count();
        assertThat(toolStartCount).isEqualTo(3);

        // Verify all facts were actually saved (side effects from parallel execution)
        String facts = scratchpadService.getFactsAsString(sessionId);
        assertThat(facts).contains("Fact A", "Fact B", "Fact C");

        // Verify final response
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r).content().contains("All facts have been saved"));
    }

    @Test
    void shouldHandleNonExistentToolError() {
        // Configure mock to call a non-existent tool
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Test error handling")
                .response(
                        "Let me try something...",
                        List.of(new ToolCall("call-1", "function", "non_existent_tool", "{\"param\":\"value\"}")))
                .maxMatches(1)
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .hasToolResponse()
                .response("Done with error handling.")
                .build());

        var result = started(
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Test error handling"));

        // Collect all streamed chunks
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        // Verify error marker is emitted
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.TelemetryResult
                        && ((ClientPayload.TelemetryResult) r)
                                .event()
                                .toString()
                                .contains("ToolError"));

        // Agent should continue and produce final response
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r).content().contains("Done with error handling"));
    }

    @Test
    void shouldIncludeScratchpadFactsInSystemPrompt() {
        // Pre-populate scratchpad with facts
        scratchpadService.addFact(sessionId, "User prefers Java over Python");
        scratchpadService.addFact(sessionId, "User likes Spring Boot");

        mockModel.addMatcher(PromptMatcher.builder()
                .response("You prefer Java and Spring Boot.")
                .build());

        var result = started(planningAgentService.submitPrompt(
                teamId, providerId, "gpt-4o", sessionId, "What language do I prefer?"));

        // Collect chunks and verify response
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r)
                                .content()
                                .contains("You prefer Java and Spring Boot."));

        // Verify system prompt contains the scratchpad facts
        var prompt = mockModel.getInvocations().getLast().prompt();
        assertThat(prompt).isNotNull();
        assertThat(prompt.getInstructions()).anyMatch(m -> {
            String text = m.getText();
            return text != null && text.contains("User prefers Java over Python");
        });
        assertThat(prompt.getInstructions()).anyMatch(m -> {
            String text = m.getText();
            return text != null && text.contains("User likes Spring Boot");
        });
    }

    @Test
    void shouldMaintainConversationHistoryAcrossTurns() {
        // First message
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Hello there")
                .response("First response")
                .build());
        var result1 =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Hello there"));
        result1.collectList().block();

        // Second message - should include history from first
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("What did I just say?")
                .response("Second response")
                .build());
        var result2 = started(
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "What did I just say?"));
        result2.collectList().block();

        // Verify the second prompt contains the first message
        var prompt = mockModel.getInvocations().getLast().prompt();
        assertThat(prompt).isNotNull();
        assertThat(prompt.getInstructions()).anyMatch(m -> {
            String text = m.getText();
            return text != null && text.contains("Hello there");
        });
    }

    @Test
    void shouldPauseGracefullyAndPersistInterstitialWhenLoopExhausts() {
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Keep looping")
                .response(
                        "Still working...",
                        List.of(new ToolCall(
                                "call-1",
                                "function",
                                "save_to_scratchpad",
                                "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"looping\"}")))
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("iteration limit")
                .response("Build upon existing findings and complete remaining tasks.")
                .build());

        var result =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Keep looping"));

        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        assertThat(results).noneMatch(ClientPayload.ChatErrorResult.class::isInstance);

        ClientPayload.PlanningStatusResult status = results.stream()
                .filter(ClientPayload.PlanningStatusResult.class::isInstance)
                .map(ClientPayload.PlanningStatusResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(status.status()).isEqualTo("paused");
        assertThat(status.reason()).isEqualTo("max_iterations");

        var persisted = chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(sessionId);
        assertThat(persisted)
                .anyMatch(e -> e.getMessageType() == MessageRole.ASSISTANT && isInterstitialWithStatus(e, "paused"));
        assertThat(chatService.readAndResolveInterstitialPause(sessionId))
                .hasValueSatisfying(
                        pause -> assertThat(pause.nextMaxIterations()).isEqualTo(5));
    }

    @Test
    void shouldContinueAndCompleteTurnAfterExhaustion() {
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Keep looping")
                .response(
                        "Still working...",
                        List.of(new ToolCall(
                                "call-1",
                                "function",
                                "save_to_scratchpad",
                                "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"looping\"}")))
                .maxMatches(4)
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("iteration limit")
                .response("Build upon existing findings and complete remaining tasks.")
                .maxMatches(1)
                .build());

        var result =
                started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Keep looping"));
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();
        assertThat(results).anyMatch(ClientPayload.PlanningStatusResult.class::isInstance);

        // Directive and grown budget were saved into interstitial record
        ChatService.InterstitialPause pause =
                chatService.readAndResolveInterstitialPause(sessionId).orElseThrow();
        assertThat(pause.directive()).isNotBlank();
        assertThat(pause.nextMaxIterations()).isEqualTo(5);

        // Continue planning turn with continuation directive and stored budget
        mockModel.addMatcher(PromptMatcher.builder()
                .response("Planning complete after continuation.")
                .build());

        var continueResult = planningAgentService.continuePlanning(
                teamId, providerId, "gpt-4o", sessionId, pause.directive(), pause.nextMaxIterations());
        List<ClientPayload.ChatStreamPayload> continueResults =
                continueResult.collectList().block();
        assertThat(continueResults).isNotNull();
        assertThat(continueResults)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r)
                                .content()
                                .contains("Planning complete after continuation."));
        assertThat(continueResults).anyMatch(ClientPayload.CompleteResult.class::isInstance);
        assertThat(mockModel.getInvocations().getLast().prompt().getContents())
                .contains("You have 4 turn(s) remaining after this one.");

        // Interstitial is marked resolved and assistant message was saved
        var persisted = chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(sessionId);
        assertThat(persisted)
                .anyMatch(e -> e.getMessageType() == MessageRole.ASSISTANT && isInterstitialWithStatus(e, "resolved"));
        assertThat(persisted)
                .anyMatch(e -> e.getMessageType() == MessageRole.ASSISTANT
                        && "Planning complete after continuation.".equals(e.getMessageText()));
    }

    private static boolean isInterstitialWithStatus(
            com.kratisai.controlplane.model.ChatMemoryEntity entity, String expectedStatus) {
        String metadata = entity.getMetadata();
        if (metadata == null || metadata.isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(metadata);
            return node.path("interstitial").asBoolean(false)
                    && expectedStatus.equals(node.path("status").asText());
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void shouldEmitAuthErrorAndNotRetryOnFatalProviderError() {
        mockModel.addMatcher(PromptMatcher.builder()
                .throwsException(new NonTransientAiException("401 - invalid api key"))
                .build());

        var result = started(planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Hello"));

        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        ClientPayload.ChatErrorResult error = results.stream()
                .filter(ClientPayload.ChatErrorResult.class::isInstance)
                .map(ClientPayload.ChatErrorResult.class::cast)
                .findFirst()
                .orElseThrow();
        assertThat(error.code()).isEqualTo(JsonRpcErrorCodes.LLM_AUTHENTICATION_FAILED);
        assertThat(error.message()).contains("authentication failed");
        assertThat(mockModel.getInvocations().size()).isEqualTo(1);

        var persisted = chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(sessionId);
        assertThat(persisted)
                .anyMatch(e -> e.getMessageType() == MessageRole.ASSISTANT
                        && error.message().equals(e.getMessageText()));
    }

    @Test
    void shouldPersistSteeredUserRowOnceAndSurviveChatMemoryRewrite() {
        AtomicBoolean queued = new AtomicBoolean();
        AtomicReference<String> secondPrompt = new AtomicReference<>();
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Start steering test")
                .response(prompt -> {
                    PlanningAgentService.Submission submission =
                            planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Focus on B");
                    queued.set(submission instanceof PlanningAgentService.Submission.Queued);
                    return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                            .content("Working on it")
                            .toolCalls(List.of(new ToolCall(
                                    "call-steer",
                                    "function",
                                    "save_to_scratchpad",
                                    "{\"sessionId\":\"" + sessionId + "\",\"fact\":\"steered once\"}")))
                            .build())));
                })
                .maxMatches(1)
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Focus on B")
                .response(prompt -> {
                    secondPrompt.set(prompt.getContents());
                    return new ChatResponse(List.of(new Generation(new AssistantMessage("Assistant X"))));
                })
                .maxMatches(1)
                .build());

        List<ClientPayload.ChatStreamPayload> results = started(planningAgentService.submitPrompt(
                        teamId, providerId, "gpt-4o", sessionId, "Start steering test"))
                .collectList()
                .block();

        assertThat(results).isNotNull();
        assertThat(queued).isTrue();
        assertThat(secondPrompt.get()).contains("<user_guidance>", "Focus on B");
        var rows = chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(sessionId);
        assertThat(rows)
                .extracting(ChatMemoryEntity::getMessageType, ChatMemoryEntity::getMessageText)
                .containsExactly(
                        tuple(MessageRole.USER, "Start steering test"),
                        tuple(MessageRole.USER, "Focus on B"),
                        tuple(MessageRole.ASSISTANT, "Assistant X"));
    }

    @Test
    void shouldExecuteWebSearchToolWithMissingApiKey() {
        // Configure mock to call web search (will fail gracefully due to missing API key)
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Search for Spring Boot testing")
                .response(
                        "Let me search for that.",
                        List.of(new ToolCall(
                                "call-1",
                                "function",
                                "web_search",
                                "{\"teamId\":\"" + teamId + "\",\"query\":\"Spring Boot testing\"}")))
                .maxMatches(1)
                .build());
        mockModel.addMatcher(PromptMatcher.builder()
                .hasToolResponse()
                .response("Search completed.")
                .build());

        var result = started(planningAgentService.submitPrompt(
                teamId, providerId, "gpt-4o", sessionId, "Search for Spring Boot testing"));

        // Collect all streamed chunks
        List<ClientPayload.ChatStreamPayload> results = result.collectList().block();
        assertThat(results).isNotNull();

        // Verify tool execution markers
        assertThat(results)
                .anyMatch(ClientPayload.TelemetryResult.class::isInstance)
                .anyMatch(r -> r instanceof ClientPayload.TelemetryResult
                        && ((ClientPayload.TelemetryResult) r)
                                .event()
                                .toString()
                                .contains("ToolStart"));

        // Verify final response
        assertThat(results)
                .anyMatch(r -> r instanceof ClientPayload.MessageChunkResult
                        && ((ClientPayload.MessageChunkResult) r).content().contains("Search completed"));
    }

    @Test
    void shouldCancelExecutionAndNotPersistErrorToDatabaseWhenClientDisconnects() throws Exception {
        java.util.concurrent.CountDownLatch startedLatch = new java.util.concurrent.CountDownLatch(1);
        mockModel.addMatcher(PromptMatcher.builder()
                .contains("Slow long thinking task")
                .response((org.springframework.ai.chat.prompt.Prompt prompt) -> {
                    startedLatch.countDown();
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("interrupted", e);
                    }
                    return org.springframework.ai.chat.model.ChatResponse.builder()
                            .generations(List.of(new org.springframework.ai.chat.model.Generation(
                                    new org.springframework.ai.chat.messages.AssistantMessage("Done"))))
                            .build();
                })
                .build());

        var result = started(
                planningAgentService.submitPrompt(teamId, providerId, "gpt-4o", sessionId, "Slow long thinking task"));

        reactor.core.Disposable subscription = result.subscribe();

        // Wait for LLM invocation to begin
        assertThat(startedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        // Simulate client disconnect / cancellation
        subscription.dispose();

        // Wait a short moment for background thread cleanup
        Thread.sleep(500);

        // Verify database: only user message was saved; no assistant error message was persisted!
        var messages = chatMemoryRepository.findByChatIdOrderByCreatedAtAsc(sessionId);
        assertThat(messages).hasSize(1);
        assertThat(messages.getFirst().getMessageType())
                .isEqualTo(com.kratisai.controlplane.api.wsdto.MessageRole.USER);
    }
}
