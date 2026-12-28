package com.kratisai.controlplane.ingestion;

import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.IngestionModelUsage;
import com.kratisai.controlplane.model.ModelKind;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.model.TeamWikiModelUsage;
import com.kratisai.controlplane.service.EmbeddingModelFactory;
import com.kratisai.controlplane.service.LiteLLMProvisioningService;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

/**
 * Single construction point for per-batch embedding models backed by a batch's LiteLLM virtual
 * key, so semantic indexing records usage against the right batch.
 */
@Component
public class BatchEmbeddingModelFactory {

    private final EmbeddingModelFactory embeddingModelFactory;
    private final LiteLLMProvisioningService litellmProvisioningService;

    public BatchEmbeddingModelFactory(
            EmbeddingModelFactory embeddingModelFactory, LiteLLMProvisioningService litellmProvisioningService) {
        this.embeddingModelFactory = embeddingModelFactory;
        this.litellmProvisioningService = litellmProvisioningService;
    }

    public EmbeddingModel embeddingModelFor(IngestionBatch batch) {
        return embeddingModelFor(batch.getRepository().getTeam(), embeddingVirtualKey(batch));
    }

    public EmbeddingModel embeddingModelFor(TeamWikiBatch batch) {
        return embeddingModelFor(batch.getTeam(), embeddingVirtualKey(batch));
    }

    private EmbeddingModel embeddingModelFor(Team team, String virtualKey) {
        ModelProvider provider = team.getEmbeddingProvider();
        String embeddingModelName = team.getEmbeddingModel();
        String litellmModelName = litellmProvisioningService.buildLiteLLMModelName(provider, embeddingModelName);
        return embeddingModelFactory.createEmbeddingModelViaLiteLLM(provider, litellmModelName, virtualKey);
    }

    private static String embeddingVirtualKey(IngestionBatch batch) {
        return batch.modelUsageFor(ModelKind.EMBEDDING)
                .map(IngestionModelUsage::getVirtualKey)
                .orElse(null);
    }

    private static String embeddingVirtualKey(TeamWikiBatch batch) {
        return batch.modelUsageFor(ModelKind.EMBEDDING)
                .map(TeamWikiModelUsage::getVirtualKey)
                .orElse(null);
    }
}
