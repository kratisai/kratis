package com.kratisai.controlplane.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.client.litellm.LiteLLMClient;
import com.kratisai.controlplane.config.LiteLLMProperties;
import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionModelUsage;
import com.kratisai.controlplane.model.ModelKind;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.ProviderType;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.model.TeamWikiModelUsage;
import com.kratisai.controlplane.repository.ModelProviderRepository;
import com.kratisai.controlplane.repository.TeamRepository;
import com.kratisai.controlplane.service.EmbeddingModelFactory;
import com.kratisai.controlplane.service.LiteLLMProvisioningService;
import com.kratisai.controlplane.service.ProviderPricing;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.EmbeddingModel;

class BatchEmbeddingModelFactoryTest {

    @Test
    void embeddingModelForIngestionBatchUsesEmbeddingProviderAliasAndEmbeddingKey() {
        EmbeddingModelFactory embeddingModelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModelFactory.createEmbeddingModelViaLiteLLM(any(), any(), any()))
                .thenReturn(embeddingModel);
        LiteLLMProvisioningService provisioningService = provisioningService();
        BatchEmbeddingModelFactory factory = new BatchEmbeddingModelFactory(embeddingModelFactory, provisioningService);

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider ingestionProvider = new ModelProvider("Ingestion", ProviderType.ANTHROPIC, "ing-key", null);
        ModelProvider embeddingProvider = new ModelProvider("Embed", ProviderType.OPENAI, "emb-key", null);
        embeddingProvider.setTeam(team);
        team.setIngestionProvider(ingestionProvider);
        team.setIngestionModel("claude-sonnet");
        team.setEmbeddingProvider(embeddingProvider);
        team.setEmbeddingModel("text-embedding-3-small");
        Repository repository =
                new Repository("repo", "https://example.invalid/repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        IngestionBatch batch = new IngestionBatch(repository);
        IngestionModelUsage chatUsage = new IngestionModelUsage(batch, ModelKind.CHAT, "claude-sonnet", null);
        chatUsage.setVirtualKey("sk-chat");
        IngestionModelUsage embeddingUsage =
                new IngestionModelUsage(batch, ModelKind.EMBEDDING, "text-embedding-3-small", null);
        embeddingUsage.setVirtualKey("sk-embed");
        batch.setModelUsage(List.of(chatUsage, embeddingUsage));

        EmbeddingModel result = factory.embeddingModelFor(batch);

        assertThat(result).isSameAs(embeddingModel);
        ArgumentCaptor<ModelProvider> providerCaptor = ArgumentCaptor.forClass(ModelProvider.class);
        ArgumentCaptor<String> aliasCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(embeddingModelFactory)
                .createEmbeddingModelViaLiteLLM(providerCaptor.capture(), aliasCaptor.capture(), keyCaptor.capture());
        assertThat(providerCaptor.getValue()).isSameAs(embeddingProvider);
        assertThat(aliasCaptor.getValue())
                .isEqualTo(provisioningService.buildLiteLLMModelName(embeddingProvider, "text-embedding-3-small"));
        assertThat(keyCaptor.getValue()).isEqualTo("sk-embed");
    }

    @Test
    void embeddingModelForTeamWikiBatchUsesEmbeddingProviderAliasAndEmbeddingKey() {
        EmbeddingModelFactory embeddingModelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModelFactory.createEmbeddingModelViaLiteLLM(any(), any(), any()))
                .thenReturn(embeddingModel);
        LiteLLMProvisioningService provisioningService = provisioningService();
        BatchEmbeddingModelFactory factory = new BatchEmbeddingModelFactory(embeddingModelFactory, provisioningService);

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider ingestionProvider = new ModelProvider("Ingestion", ProviderType.ANTHROPIC, "ing-key", null);
        ModelProvider embeddingProvider = new ModelProvider("Embed", ProviderType.OPENAI, "emb-key", null);
        embeddingProvider.setTeam(team);
        team.setIngestionProvider(ingestionProvider);
        team.setIngestionModel("claude-sonnet");
        team.setEmbeddingProvider(embeddingProvider);
        team.setEmbeddingModel("text-embedding-3-small");
        TeamWikiBatch batch = new TeamWikiBatch();
        batch.setId(UUID.randomUUID());
        batch.setTeam(team);
        TeamWikiModelUsage chatUsage = new TeamWikiModelUsage(batch, ModelKind.CHAT, "claude-sonnet", null);
        chatUsage.setVirtualKey("sk-wiki-chat");
        TeamWikiModelUsage embeddingUsage =
                new TeamWikiModelUsage(batch, ModelKind.EMBEDDING, "text-embedding-3-small", null);
        embeddingUsage.setVirtualKey("sk-wiki-embed");
        batch.setModelUsage(List.of(chatUsage, embeddingUsage));

        EmbeddingModel result = factory.embeddingModelFor(batch);

        assertThat(result).isSameAs(embeddingModel);
        ArgumentCaptor<ModelProvider> providerCaptor = ArgumentCaptor.forClass(ModelProvider.class);
        ArgumentCaptor<String> aliasCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(embeddingModelFactory)
                .createEmbeddingModelViaLiteLLM(providerCaptor.capture(), aliasCaptor.capture(), keyCaptor.capture());
        assertThat(providerCaptor.getValue()).isSameAs(embeddingProvider);
        assertThat(aliasCaptor.getValue())
                .isEqualTo(provisioningService.buildLiteLLMModelName(embeddingProvider, "text-embedding-3-small"));
        assertThat(keyCaptor.getValue()).isEqualTo("sk-wiki-embed");
    }

    @Test
    void batchesWithoutEmbeddingUsagePassNullVirtualKey() {
        EmbeddingModelFactory embeddingModelFactory = mock(EmbeddingModelFactory.class);
        when(embeddingModelFactory.createEmbeddingModelViaLiteLLM(any(), any(), any()))
                .thenReturn(mock(EmbeddingModel.class));
        BatchEmbeddingModelFactory factory =
                new BatchEmbeddingModelFactory(embeddingModelFactory, provisioningService());

        Team team = new Team("team", "team-slug");
        team.setId(UUID.randomUUID());
        ModelProvider embeddingProvider = new ModelProvider("Embed", ProviderType.OPENAI, "emb-key", null);
        embeddingProvider.setTeam(team);
        team.setEmbeddingProvider(embeddingProvider);
        team.setEmbeddingModel("text-embedding-3-small");
        Repository repository =
                new Repository("repo", "https://example.invalid/repo.git", "main", RepositoryType.GENERIC);
        repository.setTeam(team);
        IngestionBatch ingestionBatch = new IngestionBatch(repository);
        TeamWikiBatch teamWikiBatch = new TeamWikiBatch();
        teamWikiBatch.setId(UUID.randomUUID());
        teamWikiBatch.setTeam(team);

        factory.embeddingModelFor(ingestionBatch);
        factory.embeddingModelFor(teamWikiBatch);

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(embeddingModelFactory, times(2)).createEmbeddingModelViaLiteLLM(any(), any(), keyCaptor.capture());
        assertThat(keyCaptor.getAllValues()).hasSize(2).containsOnlyNulls();
    }

    private static LiteLLMProvisioningService provisioningService() {
        LiteLLMProperties properties = new LiteLLMProperties();
        properties.getReconciliation().setEnabled(false);
        return new LiteLLMProvisioningService(
                mock(LiteLLMClient.class),
                mock(ModelProviderRepository.class),
                mock(TeamRepository.class),
                properties,
                mock(ProviderPricing.class));
    }
}
