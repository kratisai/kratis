package com.kratisai.controlplane.agentloop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

public final class ReActLoop<T> {

    private static final Logger log = LoggerFactory.getLogger(ReActLoop.class);

    private static final int MAX_TRANSIENT_ATTEMPTS = 4;
    private static final long TRANSIENT_RETRY_INITIAL_BACKOFF_MILLIS = 500;
    private static final long TRANSIENT_RETRY_MAX_BACKOFF_MILLIS = 8000;
    private static final String FINAL_TURN_TOOL_CALL_CORRECTION =
            "\n**IMPORTANT** Tools are disabled on the final turn. Do not request tools. Return your final answer as plain text now.";

    public enum ToolPhase {
        START,
        COMPLETE,
        ERROR
    }

    @FunctionalInterface
    public interface AttemptTextListener {
        void onText(int attempt, String text);
    }

    @FunctionalInterface
    public interface ToolEventListener {
        void onToolEvent(int attempt, String taskId, String toolName, ToolPhase phase, String detail);
    }

    record LlmTurn(AssistantMessage message, String finishReason, int attempt) {}

    private final ChatClient chatClient;
    private final ToolCallback[] tools;
    private final @Nullable BeanOutputConverter<T> converter;
    private final @Nullable Consumer<T> validator;

    // Builder-configured; volatile so a thread invoking run() always observes the configured value.
    private volatile int maxIterations = 25;
    private Executor executor = ForkJoinPool.commonPool();
    private @Nullable AttemptTextListener onThought;
    private @Nullable AttemptTextListener onAnswerChunk;
    private @Nullable ToolEventListener onToolEvent;
    private @Nullable IntConsumer onToolCallCount;
    private @Nullable IntConsumer onAttemptAborted;
    private @Nullable Supplier<String> turnFeedbackSupplier;
    private @Nullable Flux<?> cancelSignal;

    private ReActLoop(
            ChatClient chatClient,
            ToolCallback[] tools,
            @Nullable BeanOutputConverter<T> converter,
            @Nullable Consumer<T> validator) {
        this.chatClient = Objects.requireNonNull(chatClient, "chatClient");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.converter = converter;
        this.validator = validator;
    }

    public static ReActLoop<String> text(ChatClient chatClient, ToolCallback[] tools) {
        return new ReActLoop<>(chatClient, tools, null, null);
    }

    public static <T> ReActLoop<T> structured(
            ChatClient chatClient, ToolCallback[] tools, Class<T> type, Consumer<T> validator) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(validator, "validator");
        return new ReActLoop<>(chatClient, tools, new BeanOutputConverter<>(type), validator);
    }

    public ReActLoop<T> maxIterations(int maxIterations) {
        if (maxIterations < 1) {
            throw new IllegalArgumentException("maxIterations must be >= 1");
        }
        this.maxIterations = maxIterations;
        return this;
    }

    public ReActLoop<T> executor(Executor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
        return this;
    }

    public ReActLoop<T> onThought(AttemptTextListener onThought) {
        this.onThought = onThought;
        return this;
    }

    public ReActLoop<T> onAnswerChunk(AttemptTextListener onAnswerChunk) {
        this.onAnswerChunk = onAnswerChunk;
        return this;
    }

    public ReActLoop<T> onToolEvent(ToolEventListener onToolEvent) {
        this.onToolEvent = onToolEvent;
        return this;
    }

    public ReActLoop<T> onToolCallCount(IntConsumer onToolCallCount) {
        this.onToolCallCount = onToolCallCount;
        return this;
    }

    public ReActLoop<T> onAttemptAborted(IntConsumer onAttemptAborted) {
        this.onAttemptAborted = onAttemptAborted;
        return this;
    }

    public ReActLoop<T> turnFeedbackSupplier(Supplier<String> turnFeedbackSupplier) {
        this.turnFeedbackSupplier = Objects.requireNonNull(turnFeedbackSupplier, "turnFeedbackSupplier");
        return this;
    }

    /**
     * Opt-in hard-cancel hook. Completing the signal aborts an in-flight LLM stream. A tool batch
     * that is already dispatched is not interrupted; cancellation is observed at the next turn
     * boundary.
     */
    public ReActLoop<T> cancelSignal(Flux<?> cancelSignal) {
        this.cancelSignal = Objects.requireNonNull(cancelSignal, "cancelSignal");
        return this;
    }

    public String format() {
        return converter != null ? converter.getFormat() : "";
    }

    public @Nullable T run(List<Message> initialHistory, ToolContext toolContext) {
        Objects.requireNonNull(initialHistory, "initialHistory");
        Objects.requireNonNull(toolContext, "toolContext");

        List<Message> history = new ArrayList<>(initialHistory);
        String baseSystemText = baseSystemText(history);
        String feedback = "";
        String lastValidationError = null;
        ReActToolInvoker toolInvoker = new ReActToolInvoker(tools, onToolEvent);
        AtomicInteger attemptSequence = new AtomicInteger();

        for (int turn = 0; turn <= maxIterations; turn++) {
            if (Thread.currentThread().isInterrupted()) {
                log.info("ReAct loop cancelled by thread interruption.");
                return null;
            }
            boolean finalTurn = turn >= (maxIterations - 1);
            try {
                applyFeedback(
                        history,
                        baseSystemText,
                        feedback + dynamicFeedback() + turnBudgetNotice(maxIterations - turn - 1, finalTurn));
                feedback = "";

                log.trace(
                        "ReAct loop turn {}/{} starting{}",
                        turn + 1,
                        maxIterations,
                        finalTurn ? " (final turn; tools disabled)" : "");

                ToolCallback[] turnTools = finalTurn ? new ToolCallback[0] : tools;
                LlmTurn llmTurn = invokeLlm(history, toolContext, turnTools, attemptSequence);
                if (llmTurn == null) {
                    log.debug(
                            "ReAct loop turn {}/{} produced no assistant message; aborting.", turn + 1, maxIterations);
                    return null;
                }
                AssistantMessage assistantMessage = llmTurn.message();

                if (finalTurn && assistantMessage.hasToolCalls()) {
                    abortAttempt(llmTurn.attempt());
                    feedback = FINAL_TURN_TOOL_CALL_CORRECTION;
                    lastValidationError = "Final turn returned tool calls; a text-only answer was required.";
                    continue;
                }

                history.add(assistantMessage);

                if (!assistantMessage.hasToolCalls()) {
                    logFinalResponse(turn, llmTurn);
                    return parseFinal(assistantMessage);
                }

                List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
                log.debug(
                        "ReAct loop turn {}/{} requested {} tool call(s): {}",
                        turn + 1,
                        maxIterations,
                        toolCalls.size(),
                        toolCalls.stream().map(AssistantMessage.ToolCall::name).toList());
                if (onToolCallCount != null) {
                    onToolCallCount.accept(toolCalls.size());
                }
                history.add(toolInvoker.executeParallel(assistantMessage, toolContext, executor, llmTurn.attempt()));
            } catch (ReActLoopCancelledException cancelled) {
                log.info("ReAct loop cancelled: {}", cancelled.getMessage());
                throw cancelled;
            } catch (ReActLoopPausedException paused) {
                // Do not retry the LLM: the executor cannot accept further tool batches.
                log.info("ReAct loop paused: {}", paused.getMessage());
                throw paused;
            } catch (StructuredOutputValidationException e) {
                lastValidationError = e.getMessage();
                log.debug(
                        "ReAct loop turn {}/{} failed structured output validation: {}",
                        turn + 1,
                        maxIterations,
                        e.getMessage());
                history.add(new UserMessage(e.getMessage()));
            } catch (RuntimeException e) {
                if (Thread.currentThread().isInterrupted() || hasInterruptedException(e)) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                if (e instanceof ReActLoopFatalException fatal) {
                    throw fatal;
                }
                log.debug("ReAct loop turn failed; feeding error back to the model", e);
                feedback = extractGuidance(e);
            }
        }

        log.warn(
                "ReAct loop exhausted after {} iterations without a final response (lastValidationError={})",
                maxIterations,
                lastValidationError);
        throw new ReActLoopExhaustedException(maxIterations, lastValidationError, history);
    }

    private String dynamicFeedback() {
        if (turnFeedbackSupplier == null) {
            return "";
        }
        String supplied;
        try {
            supplied = turnFeedbackSupplier.get();
        } catch (RuntimeException e) {
            // Advisory state only: never let a transient read abort or consume a turn.
            log.warn("Turn feedback supplier failed; continuing without this turn's dynamic state: {}", e.toString());
            return "";
        }
        return supplied == null || supplied.isBlank() ? "" : "\n" + supplied.strip() + "\n";
    }

    private static String turnBudgetNotice(int remainingAfterThisTurn, boolean finalTurn) {
        if (finalTurn) {
            log.warn("ReAct loop final turn");
            return """
                    **IMPORTANT** This is your final turn. Tool calls are disabled for this turn. \
                    You MUST return your final answer now, in the required format, based on the information \
                    you have already gathered. Do not request more turns or tools.""";
        }
        return "\nYou have " + remainingAfterThisTurn + " turn(s) remaining after this one. Use tools judiciously"
                + " and prefer parallel calls so you can synthesize a final answer before your turns run out.";
    }

    private @Nullable LlmTurn invokeLlm(
            List<Message> history, ToolContext toolContext, ToolCallback[] turnTools, AtomicInteger attemptSequence) {
        int retry = 0;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("ReAct loop cancelled by thread interruption");
            }
            int attempt = attemptSequence.incrementAndGet();
            AtomicBoolean cancelled = new AtomicBoolean();
            try {
                Flux<ChatResponse> responseStream = chatClient
                        .prompt()
                        .messages(history)
                        .toolCallbacks(turnTools)
                        .toolContext(toolContext.getContext())
                        .options(DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false))
                        .stream()
                        .chatResponse()
                        .doOnNext(chunk -> handleChunk(attempt, chunk));
                Flux<?> signal = cancelSignal;
                if (signal != null) {
                    responseStream = responseStream.takeUntilOther(
                            signal.doOnNext(ignored -> cancelled.set(true)).doOnComplete(() -> cancelled.set(true)));
                }
                List<ChatResponse> chunks = responseStream.collectList().block();
                if (cancelled.get()) {
                    throw new ReActLoopCancelledException("ReAct loop cancelled");
                }
                return mergeChunks(chunks, attempt);
            } catch (ReActLoopCancelledException e) {
                abortAttempt(attempt);
                throw e;
            } catch (RuntimeException e) {
                abortAttempt(attempt);
                if (Thread.currentThread().isInterrupted() || hasInterruptedException(e)) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("ReAct loop cancelled by thread interruption", e);
                }
                LlmErrorCategory category = LlmExceptionClassifier.classify(e);
                if (category.isFatal()) {
                    throw new ReActLoopFatalException(category, e);
                }
                if (!category.isTransient()) {
                    throw e;
                }
                if (retry >= MAX_TRANSIENT_ATTEMPTS - 1) {
                    throw new ReActLoopFatalException(category, e);
                }
                retry++;
                log.warn(
                        "ReAct loop LLM call failed with {}; retrying (attempt {}/{})",
                        category,
                        retry,
                        MAX_TRANSIENT_ATTEMPTS);
                sleepBeforeRetry(retry);
            }
        }
    }

    private void abortAttempt(int attempt) {
        if (onAttemptAborted != null) {
            onAttemptAborted.accept(attempt);
        }
    }

    private static boolean hasInterruptedException(Throwable t) {
        Throwable curr = t;
        while (curr != null) {
            if (curr instanceof InterruptedException) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }

    private static void sleepBeforeRetry(int attempt) {
        long backoff = Math.min(
                TRANSIENT_RETRY_INITIAL_BACKOFF_MILLIS * (1L << (attempt - 1)), TRANSIENT_RETRY_MAX_BACKOFF_MILLIS);
        try {
            Thread.sleep(backoff);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backing off a transient LLM error", interrupted);
        }
    }

    void handleChunk(int attempt, ChatResponse chunk) {
        for (Generation generation : chunk.getResults()) {
            AssistantMessage output = generation.getOutput();
            String text = output.getText();
            if (text == null || text.isEmpty()) {
                continue;
            }
            if (ChatResponseAssembler.isThought(output)) {
                if (onThought != null) {
                    onThought.onText(attempt, text);
                }
            } else if (onAnswerChunk != null) {
                onAnswerChunk.onText(attempt, text);
            }
        }
    }

    private void logFinalResponse(int turn, LlmTurn llmTurn) {
        AssistantMessage message = llmTurn.message();
        String text = message.getText();
        if (text != null && !text.isBlank()) {
            log.debug("ReAct loop turn {}/{} returned a final response.", turn + 1, maxIterations);
            return;
        }
        log.warn(
                "ReAct loop turn {}/{} returned a blank final response (finishReason={}, no tool calls, metadata={})",
                turn + 1,
                maxIterations,
                llmTurn.finishReason(),
                message.getMetadata().keySet());
    }

    @SuppressWarnings("unchecked")
    private T parseFinal(AssistantMessage message) {
        if (converter == null) {
            return (T) message.getText();
        }
        String text = message.getText() != null ? message.getText() : "";
        try {
            T result = converter.convert(text);
            Objects.requireNonNull(validator).accept(result);
            return result;
        } catch (RuntimeException e) {
            String preview = text != null && text.length() > 500 ? text.substring(0, 500) + "... [truncated]" : text;
            log.debug("Structured output rejected. Raw reply: {}", preview);
            throw new StructuredOutputValidationException(
                    "Your response did not match the required format or is incomplete. Error: Validation failed: "
                            + e.getMessage()
                            + "\nPlease return the result strictly in this format:\n"
                            + converter.getFormat());
        }
    }

    static @Nullable LlmTurn mergeChunks(List<ChatResponse> chunks, int attempt) {
        if (chunks == null || chunks.isEmpty()) {
            return null;
        }

        StringBuilder text = new StringBuilder();
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        Set<String> seenToolCallIds = new HashSet<>();
        Map<String, Object> mergedMetadata = new HashMap<>();
        String finishReason = "";

        for (ChatResponse chunk : chunks) {
            for (Generation gen : chunk.getResults()) {
                AssistantMessage msg = gen.getOutput();
                String t = msg.getText();
                if (t != null && !ChatResponseAssembler.isThought(msg)) {
                    text.append(t);
                }
                for (AssistantMessage.ToolCall tc : msg.getToolCalls()) {
                    // Google GenAI (Gemini) never assigns a per-call id - id() is always ""
                    // Only dedupe when the provider actually supplied a non-blank id
                    if (!tc.id().isBlank() && !seenToolCallIds.add(tc.id())) {
                        continue;
                    }
                    toolCalls.add(tc);
                }
                mergedMetadata.putAll(msg.getMetadata());
                ChatGenerationMetadata genMetadata = gen.getMetadata();
                String reason = genMetadata.getFinishReason();
                if (reason != null && !reason.isBlank()) {
                    finishReason = reason;
                }
            }
        }

        AssistantMessage message = AssistantMessage.builder()
                .content(text.toString())
                .toolCalls(toolCalls)
                .properties(mergedMetadata)
                .build();
        return new LlmTurn(message, finishReason, attempt);
    }

    private static String baseSystemText(List<Message> history) {
        if (history.isEmpty()) {
            return "";
        }
        return history.getFirst() instanceof SystemMessage systemMessage ? systemMessage.getText() : "";
    }

    private static void applyFeedback(List<Message> history, String baseSystemText, String feedback) {
        if (feedback.isEmpty()) {
            return;
        }
        if (!history.isEmpty() && history.getFirst() instanceof SystemMessage) {
            history.set(0, new SystemMessage(baseSystemText + feedback));
        } else {
            history.addFirst(new SystemMessage(feedback));
        }
    }

    static String extractGuidance(Throwable error) {
        Throwable root = error;
        int depth = 0;
        while (root.getCause() != null && root.getCause() != root && depth++ < 10) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null || message.isBlank()) {
            message = root.getClass().getSimpleName();
        }
        return "\n**IMPORTANT** There was an error processing your last response. Please review instructions and tool definitions carefully. "
                + message;
    }
}
