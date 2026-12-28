package com.kratisai.controlplane.ingestion.write;

import com.kratisai.controlplane.ingestion.BatchEmbeddingModelFactory;
import com.kratisai.controlplane.model.CtxEmbedding;
import com.kratisai.controlplane.model.CtxWikiPage;
import com.kratisai.controlplane.model.IngestionBatch;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.TeamWikiBatch;
import com.kratisai.controlplane.repository.CtxEmbeddingRepository;
import com.kratisai.controlplane.repository.CtxWikiPageRepository;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SemanticIndexingService {

    private static final Logger log = LoggerFactory.getLogger(SemanticIndexingService.class);

    // Chunk size guidelines: ~500-1000 tokens. TokenTextSplitter defaults to 800
    // chunks.
    private final TokenTextSplitter textSplitter = TokenTextSplitter.builder().build();

    private final CtxWikiPageRepository wikiPageRepository;
    private final CtxEmbeddingRepository embeddingRepository;
    private final BatchEmbeddingModelFactory embeddingModels;

    public SemanticIndexingService(
            CtxWikiPageRepository wikiPageRepository,
            CtxEmbeddingRepository embeddingRepository,
            BatchEmbeddingModelFactory embeddingModels) {
        this.wikiPageRepository = wikiPageRepository;
        this.embeddingRepository = embeddingRepository;
        this.embeddingModels = embeddingModels;
    }

    @Transactional
    public void indexBatch(IngestionBatch batch, Team team) {
        log.info("Starting semantic indexing for batch: {}", batch.getId());
        List<CtxWikiPage> pages = wikiPageRepository.findByBatchId(batch.getId());

        Team batchTeam = batch.getRepository().getTeam();
        ModelProvider provider = batchTeam.getEmbeddingProvider();
        String embeddingModelName = batchTeam.getEmbeddingModel();
        if (provider == null || embeddingModelName == null) {
            throw new IllegalStateException("Embedding models are required for Semantic Indexing.");
        }

        EmbeddingModel embeddingModel = embeddingModels.embeddingModelFor(batch);

        List<CtxEmbedding> embeddingsToSave = new ArrayList<>();

        for (CtxWikiPage page : pages) {
            log.debug("Chunking page: {}", page.getPageSlug());
            List<Document> chunks = textSplitter.apply(List.of(new Document(page.getContent())));

            for (Document docChunk : chunks) {
                String chunk = docChunk.getText();
                float[] vector = embeddingModel.embed(chunk);
                embeddingsToSave.add(new CtxEmbedding(batch, team, page, chunk, vector));
            }
        }

        embeddingRepository.saveAll(embeddingsToSave);
        log.info("Completed semantic indexing for batch: {}. Saved {} chunks.", batch.getId(), embeddingsToSave.size());
    }

    @Transactional
    public void indexTeamWikiBatch(TeamWikiBatch batch, Team team) {
        log.info("Starting semantic indexing for team wiki batch: {}", batch.getId());
        List<CtxWikiPage> pages = wikiPageRepository.findByTeamWikiBatchId(batch.getId());

        Team batchTeam = batch.getTeam();
        ModelProvider provider = batchTeam.getEmbeddingProvider();
        String embeddingModelName = batchTeam.getEmbeddingModel();
        if (provider == null || embeddingModelName == null) {
            throw new IllegalStateException("Embedding models are required for Semantic Indexing.");
        }

        EmbeddingModel embeddingModel = embeddingModels.embeddingModelFor(batch);

        List<CtxEmbedding> embeddingsToSave = new ArrayList<>();
        for (CtxWikiPage page : pages) {
            List<Document> chunks = textSplitter.apply(List.of(new Document(page.getContent())));
            for (Document docChunk : chunks) {
                String chunk = docChunk.getText();
                float[] vector = embeddingModel.embed(chunk);
                embeddingsToSave.add(new CtxEmbedding(batch, team, page, chunk, vector));
            }
        }

        embeddingRepository.saveAll(embeddingsToSave);
        log.info(
                "Completed semantic indexing for team wiki batch: {}. Saved {} chunks.",
                batch.getId(),
                embeddingsToSave.size());
    }
}
