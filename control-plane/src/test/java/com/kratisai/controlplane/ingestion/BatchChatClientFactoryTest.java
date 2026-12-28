package com.kratisai.controlplane.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.client.litellm.LiteLLMClient;
import com.kratisai.controlplane.client.litellm.LiteLLMDto.ModelCostEntry;
import com.kratisai.controlplane.config.LiteLLMProperties;
import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionModelUsage;
import com.kratisai.controlplane.model.ModelKind;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderModel;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.model.TeamWikiModelUsage;
import com.kratisai.controlplane.repository.ModelProviderRepository;
import com.kratisai.controlplane.repository.TeamRepository;
import com.kratisai.controlplane.service.ChatModelFactory;
import com.kratisai.controlplane.service.LiteLLMProvisioningService;
import com.kratisai.controlplane.service.ProviderPricing;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.test.util.ReflectionTestUtils;

class BatchChatClientFactoryTest {

    @Test
    void derivesPromptCharacterBudgetFromDiscoveredContextWindowOrLiteLLMCostMap() {
        LiteLLMClient liteLLMClient = mock(LiteLLMClient.class);
        LiteLLMProvisioningService provisioningService = provisioningService(liteLLMClient);
        BatchChatClientFactory factory = new BatchChatClientFactory(mock(ChatModelFactory.class), provisioningService);

        // 1) ProviderModel has an explicit discovered contextWindowTokens -> zero LiteLLM HTTP calls.
        ModelProvider anthropic = new ModelProvider();
        ReflectionTestUtils.setField(anthropic, "id", UUID.randomUUID());
        anthropic.setProviderType(ProviderType.ANTHROPIC);
        anthropic.setModels(List.of(new ProviderModel("claude-sonnet-5-5", null, ModelKind.CHAT, 1_000_000L)));
        assertThat(factory.maxPromptCharsFor(batchFor(anthropic, "claude-sonnet-5-5")))
                .isEqualTo(600_000);

        // 2) ProviderModel contextWindowTokens is null (e.g. Bedrock minimax) -> resolves via LiteLLM cost map &
        // caches.
        ModelProvider bedrock = new ModelProvider();
        ReflectionTestUtils.setField(bedrock, "id", UUID.randomUUID());
        bedrock.setProviderType(ProviderType.BEDROCK);
        bedrock.setBaseUrl("https://bedrock-runtime.eu-west-2.amazonaws.com");
        bedrock.setModels(List.of(new ProviderModel("minimax.minimax-m2.5", null, ModelKind.CHAT, null)));
        when(liteLLMClient.modelCostMap())
                .thenReturn(Map.of("minimax.minimax-m2.5", new ModelCostEntry(3e-7, 1.2e-6, 196_000L, null)));

        IngestionBatch bedrockBatch = batchFor(bedrock, "minimax.minimax-m2.5");
        assertThat(factory.maxPromptCharsFor(bedrockBatch)).isEqualTo(294_000);
        assertThat(factory.maxPromptCharsFor(bedrockBatch)).isEqualTo(294_000);
        verify(liteLLMClient, times(1)).modelCostMap();

        // 3) Small 32k context model scales down proportionally; unknown self-hosted model falls back to 128k default.
        assertThat(BatchChatClientFactory.deriveMaxPromptChars(32_000L)).isEqualTo(48_000);
        assertThat(BatchChatClientFactory.deriveMaxPromptChars(8_000L)).isEqualTo(32_000);
        ModelProvider unknown = new ModelProvider();
        ReflectionTestUtils.setField(unknown, "id", UUID.randomUUID());
        unknown.setProviderType(ProviderType.OTHER);
        unknown.setModels(List.of(new ProviderModel("local-llama", "llama-custom", ModelKind.CHAT, null)));
        assertThat(factory.maxPromptCharsFor(batchFor(unknown, "local-llama"))).isEqualTo(192_000);
    }

    @Test
    void chatClientForIngestionBatchUsesTeamProviderAliasChatKeyAndThinkingDisabled() {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), anyBoolean()))
                .thenReturn(chatModel);
        LiteLLMProvisioningService provisioningService = provisioningService(mock(LiteLLMClient.class));
        BatchChatClientFactory factory = new BatchChatClientFactory(chatModelFactory, provisioningService);

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider provider = new ModelProvider("OpenAI", ProviderType.OPENAI, "api-key", null);
        provider.setTeam(team);
        team.setIngestionProvider(provider);
        team.setIngestionModel("gpt-4o");
        Repository repository =
                new Repository("repo", "https://example.invalid/repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        IngestionBatch batch = new IngestionBatch(repository);
        IngestionModelUsage chatUsage = new IngestionModelUsage(batch, ModelKind.CHAT, "gpt-4o", null);
        chatUsage.setVirtualKey("sk-chat");
        IngestionModelUsage embeddingUsage = new IngestionModelUsage(batch, ModelKind.EMBEDDING, "embed", null);
        embeddingUsage.setVirtualKey("sk-embed");
        batch.setModelUsage(List.of(embeddingUsage, chatUsage));

        ChatClient client = factory.chatClientFor(batch);

        assertThat(client).isNotNull();
        ArgumentCaptor<ModelProvider> providerCaptor = ArgumentCaptor.forClass(ModelProvider.class);
        ArgumentCaptor<String> aliasCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> thinkingCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(chatModelFactory)
                .createChatModelViaLiteLLM(
                        providerCaptor.capture(), aliasCaptor.capture(), keyCaptor.capture(), thinkingCaptor.capture());
        assertThat(providerCaptor.getValue()).isSameAs(provider);
        assertThat(aliasCaptor.getValue()).isEqualTo(provisioningService.buildLiteLLMModelName(provider, "gpt-4o"));
        assertThat(keyCaptor.getValue()).isEqualTo("sk-chat");
        assertThat(thinkingCaptor.getValue()).isFalse();
    }

    @Test
    void chatClientForTeamWikiBatchUsesTeamProviderAliasChatKeyAndThinkingDisabled() {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), anyBoolean()))
                .thenReturn(chatModel);
        LiteLLMProvisioningService provisioningService = provisioningService(mock(LiteLLMClient.class));
        BatchChatClientFactory factory = new BatchChatClientFactory(chatModelFactory, provisioningService);

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider provider = new ModelProvider("OpenAI", ProviderType.OPENAI, "api-key", null);
        provider.setTeam(team);
        team.setIngestionProvider(provider);
        team.setIngestionModel("gpt-4o");
        TeamWikiBatch batch = new TeamWikiBatch();
        batch.setId(UUID.randomUUID());
        batch.setTeam(team);
        TeamWikiModelUsage chatUsage = new TeamWikiModelUsage(batch, ModelKind.CHAT, "gpt-4o", null);
        chatUsage.setVirtualKey("sk-wiki-chat");
        TeamWikiModelUsage embeddingUsage = new TeamWikiModelUsage(batch, ModelKind.EMBEDDING, "embed", null);
        embeddingUsage.setVirtualKey("sk-wiki-embed");
        batch.setModelUsage(List.of(embeddingUsage, chatUsage));

        ChatClient client = factory.chatClientFor(batch);

        assertThat(client).isNotNull();
        ArgumentCaptor<ModelProvider> providerCaptor = ArgumentCaptor.forClass(ModelProvider.class);
        ArgumentCaptor<String> aliasCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> thinkingCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(chatModelFactory)
                .createChatModelViaLiteLLM(
                        providerCaptor.capture(), aliasCaptor.capture(), keyCaptor.capture(), thinkingCaptor.capture());
        assertThat(providerCaptor.getValue()).isSameAs(provider);
        assertThat(aliasCaptor.getValue()).isEqualTo(provisioningService.buildLiteLLMModelName(provider, "gpt-4o"));
        assertThat(keyCaptor.getValue()).isEqualTo("sk-wiki-chat");
        assertThat(thinkingCaptor.getValue()).isFalse();
    }

    @Test
    void batchesWithoutChatUsagePassNullVirtualKey() {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), anyBoolean()))
                .thenReturn(mock(ChatModel.class));
        BatchChatClientFactory factory =
                new BatchChatClientFactory(chatModelFactory, provisioningService(mock(LiteLLMClient.class)));

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider provider = new ModelProvider("OpenAI", ProviderType.OPENAI, "api-key", null);
        provider.setTeam(team);
        team.setIngestionProvider(provider);
        team.setIngestionModel("gpt-4o");
        Repository repository =
                new Repository("repo", "https://example.invalid/repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        IngestionBatch ingestionBatch = new IngestionBatch(repository);
        TeamWikiBatch teamWikiBatch = new TeamWikiBatch();
        teamWikiBatch.setId(UUID.randomUUID());
        teamWikiBatch.setTeam(team);

        factory.chatClientFor(ingestionBatch);
        factory.chatClientFor(teamWikiBatch);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(chatModelFactory, times(2)).createChatModelViaLiteLLM(any(), any(), keyCaptor.capture(), anyBoolean());
        assertThat(keyCaptor.getAllValues()).hasSize(2).containsOnlyNulls();
    }

    @Test
    void chatModelForReturnsInnerFactoryModel() {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModelFactory.createChatModelViaLiteLLM(any(), any(), any(), anyBoolean()))
                .thenReturn(chatModel);
        LiteLLMProvisioningService provisioningService = provisioningService(mock(LiteLLMClient.class));
        BatchChatClientFactory factory = new BatchChatClientFactory(chatModelFactory, provisioningService);

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider provider = new ModelProvider("OpenAI", ProviderType.OPENAI, "api-key", null);
        provider.setTeam(team);

        ChatModel result = factory.chatModelFor(provider, "gpt-4o", "sk-direct");

        assertThat(result).isSameAs(chatModel);
        ArgumentCaptor<ModelProvider> providerCaptor = ArgumentCaptor.forClass(ModelProvider.class);
        ArgumentCaptor<String> aliasCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Boolean> thinkingCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(chatModelFactory)
                .createChatModelViaLiteLLM(
                        providerCaptor.capture(), aliasCaptor.capture(), keyCaptor.capture(), thinkingCaptor.capture());
        assertThat(providerCaptor.getValue()).isSameAs(provider);
        assertThat(aliasCaptor.getValue()).isEqualTo(provisioningService.buildLiteLLMModelName(provider, "gpt-4o"));
        assertThat(keyCaptor.getValue()).isEqualTo("sk-direct");
        assertThat(thinkingCaptor.getValue()).isFalse();
    }

    private static LiteLLMProvisioningService provisioningService(LiteLLMClient liteLLMClient) {
        LiteLLMProperties properties = new LiteLLMProperties();
        properties.getReconciliation().setEnabled(false);
        return new LiteLLMProvisioningService(
                liteLLMClient,
                mock(ModelProviderRepository.class),
                mock(TeamRepository.class),
                properties,
                mock(ProviderPricing.class));
    }

    private static IngestionBatch batchFor(ModelProvider provider, String modelName) {
        Team team = new Team("team", "team-slug");
        team.setIngestionProvider(provider);
        team.setIngestionModel(modelName);
        Repository repository =
                new Repository("repo", "https://example.invalid/repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        return new IngestionBatch(repository);
    }
}
