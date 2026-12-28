package com.kratisai.controlplane.testsupport.llm;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

public final class PromptMatcher {
    private final Predicate<Prompt> condition;
    private final Function<Prompt, List<ChatResponse>> responseSupplier;
    private final @Nullable Function<Prompt, Flux<ChatResponse>> streamSupplier;
    private final int maxMatches;
    private int currentMatches; // default 0

    private PromptMatcher(Builder builder) {
        this.condition = builder.condition;
        this.responseSupplier = builder.responseSupplier;
        this.streamSupplier = builder.streamSupplier;
        this.maxMatches = builder.maxMatches;
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean matches(Prompt prompt) {
        if (isExhausted()) {
            return false;
        }
        return condition.test(prompt);
    }

    public List<ChatResponse> getResponses(Prompt prompt) {
        if (matches(prompt)) {
            currentMatches++;
            return responseSupplier.apply(prompt);
        }
        return null;
    }

    /** Returns a custom stream when configured and matched; otherwise {@code null}. */
    public @Nullable Flux<ChatResponse> getCustomStream(Prompt prompt) {
        if (streamSupplier == null || !matches(prompt)) {
            return null;
        }
        currentMatches++;
        return streamSupplier.apply(prompt);
    }

    public boolean isExhausted() {
        return currentMatches >= maxMatches;
    }

    public void reset() {
        currentMatches = 0;
    }

    public int getMatchCount() {
        return currentMatches;
    }

    public static class Builder {
        private Predicate<Prompt> condition = p -> true;
        private Function<Prompt, List<ChatResponse>> responseSupplier =
                p -> List.of(new ChatResponse(List.of(new Generation(new AssistantMessage("{}")))));
        private @Nullable Function<Prompt, Flux<ChatResponse>> streamSupplier;
        private int maxMatches = Integer.MAX_VALUE;

        public Builder condition(Predicate<Prompt> condition) {
            this.condition = condition;
            return this;
        }

        public Builder contains(String text) {
            this.condition = p -> {
                String contents = p.getContents();
                if (contents != null && contents.toLowerCase().contains(text.toLowerCase())) {
                    return true;
                }
                for (var msg : p.getInstructions()) {
                    if (msg instanceof ToolResponseMessage trm) {
                        for (ToolResponseMessage.ToolResponse res : trm.getResponses()) {
                            if (res.responseData() != null
                                    && res.responseData().toLowerCase().contains(text.toLowerCase())) {
                                return true;
                            }
                        }
                    }
                }
                return false;
            };
            return this;
        }

        public Builder regex(String regex) {
            Pattern pattern = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
            this.condition = p -> {
                String contents = p.getContents();
                return pattern.matcher(contents).find();
            };
            return this;
        }

        public Builder hasToolResponse() {
            this.condition = p -> p.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance);
            return this;
        }

        public Builder response(String text) {
            this.responseSupplier = p -> List.of(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
            return this;
        }

        public Builder response(String text, List<AssistantMessage.ToolCall> toolCalls) {
            this.responseSupplier = p -> List.of(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                    .content(text)
                    .toolCalls(toolCalls)
                    .build()))));
            return this;
        }

        public Builder response(AssistantMessage message) {
            this.responseSupplier = p -> List.of(new ChatResponse(List.of(new Generation(message))));
            return this;
        }

        public Builder response(Function<Prompt, ChatResponse> supplier) {
            this.responseSupplier = p -> List.of(supplier.apply(p));
            return this;
        }

        public Builder responses(Function<Prompt, List<ChatResponse>> supplier) {
            this.responseSupplier = supplier;
            return this;
        }

        public Builder throwsException(RuntimeException ex) {
            this.responseSupplier = p -> {
                throw ex;
            };
            return this;
        }

        public Builder responseStream(Function<Prompt, Flux<ChatResponse>> supplier) {
            this.streamSupplier = supplier;
            return this;
        }

        public Builder responseChunks(List<String> textChunks) {
            this.responseSupplier = p -> textChunks.stream()
                    .map(text -> new ChatResponse(List.of(new Generation(new AssistantMessage(text)))))
                    .toList();
            return this;
        }

        public Builder maxMatches(int maxMatches) {
            this.maxMatches = maxMatches;
            return this;
        }

        public PromptMatcher build() {
            return new PromptMatcher(this);
        }
    }
}
