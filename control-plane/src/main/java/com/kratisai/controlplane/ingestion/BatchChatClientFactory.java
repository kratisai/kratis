package com.kratisai.controlplane.ingestion;

import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionModelUsage;
import com.kratisai.controlplane.model.ModelKind;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.model.TeamWikiModelUsage;
import com.kratisai.controlplane.service.ChatModelFactory;
import com.kratisai.controlplane.service.LiteLLMProvisioningService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Component;

/**
 * Single construction point for per-batch chat clients and chat models backed by a batch's LiteLLM
 * virtual key, so every ingestion and team-wiki stage records usage against the right batch.
 */
@Component
public class BatchChatClientFactory {
    static final int CHARS_PER_TOKEN = 3;
    static final int MIN_PROMPT_CHARS = 32_000;
    static final int MAX_PROMPT_CHARS_CAP = 600_000;

    private final ChatModelFactory chatModelFactory;
    private final LiteLLMProvisioningService litellmProvisioningService;

    public BatchChatClientFactory(
            ChatModelFactory chatModelFactory, LiteLLMProvisioningService litellmProvisioningService) {
        this.chatModelFactory = chatModelFactory;
        this.litellmProvisioningService = litellmProvisioningService;
    }

    /** Single construction point: alias derivation, virtual key and thinking=false live here only. */
    public ChatModel chatModelFor(ModelProvider modelProvider, String modelName, String virtualKey) {
        String litellmModelName = litellmProvisioningService.buildLiteLLMModelName(modelProvider, modelName);
        return chatModelFactory.createChatModelViaLiteLLM(modelProvider, litellmModelName, virtualKey, false);
    }

    public ChatClient chatClientFor(IngestionBatch batch) {
        return chatClientFor(batch.getRepository().getTeam(), chatVirtualKey(batch));
    }

    public ChatClient chatClientFor(TeamWikiBatch batch) {
        return chatClientFor(batch.getTeam(), chatVirtualKey(batch));
    }

    public String modelRefFor(IngestionBatch batch) {
        return batch.getRepository().getTeam().getIngestionModel();
    }

    public int maxPromptCharsFor(IngestionBatch batch) {
        Team team = batch.getRepository().getTeam();
        long contextWindowTokens = litellmProvisioningService.resolveContextWindowTokens(
                team.getIngestionProvider(), team.getIngestionModel());
        return deriveMaxPromptChars(contextWindowTokens);
    }

    public static int deriveMaxPromptChars(long contextWindowTokens) {
        long usableInputTokens = Math.max(1L, contextWindowTokens) / 2;
        long derivedChars = usableInputTokens * CHARS_PER_TOKEN;
        return (int) Math.clamp(derivedChars, MIN_PROMPT_CHARS, MAX_PROMPT_CHARS_CAP);
    }

    private ChatClient chatClientFor(Team team, String virtualKey) {
        return ChatClient.builder(chatModelFor(team.getIngestionProvider(), team.getIngestionModel(), virtualKey))
                .build();
    }

    private static String chatVirtualKey(IngestionBatch batch) {
        return batch.modelUsageFor(ModelKind.CHAT)
                .map(IngestionModelUsage::getVirtualKey)
                .orElse(null);
    }

    private static String chatVirtualKey(TeamWikiBatch batch) {
        return batch.modelUsageFor(ModelKind.CHAT)
                .map(TeamWikiModelUsage::getVirtualKey)
                .orElse(null);
    }
}
