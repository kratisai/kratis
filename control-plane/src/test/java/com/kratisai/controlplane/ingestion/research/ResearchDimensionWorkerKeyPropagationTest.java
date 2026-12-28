package com.kratisai.controlplane.ingestion.research;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.config.IngestionProperties;
import com.kratisai.controlplane.ingestion.BatchChatClientFactory;
import com.kratisai.controlplane.ingestion.IngestionBatchLogService;
import com.kratisai.controlplane.ingestion.ReadFileTool;
import com.kratisai.controlplane.model.CtxDimension;
import com.kratisai.controlplane.model.DimensionCategory;
import com.kratisai.controlplane.model.ModelProvider;
import com.kratisai.controlplane.repository.CtxNodeDimensionRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

@ExtendWith(MockitoExtension.class)
class ResearchDimensionWorkerKeyPropagationTest {

    @Mock
    private BatchChatClientFactory chatClients;

    @Mock
    private ReadFileTool readFileTool;

    @Mock
    private CtxNodeDimensionRepository ctxNodeDimensionRepository;

    @Mock
    private ModelProvider provider;

    @Mock
    private CtxDimension dimension;

    @Mock
    private ChatModel chatModel;

    @Test
    void researchForwardsProviderModelNameAndVirtualKeyFromTask() {
        IngestionProperties ingestionProperties = new IngestionProperties();
        ResearchDimensionWorker worker =
                new ResearchDimensionWorker(chatClients, readFileTool, ctxNodeDimensionRepository, ingestionProperties);

        when(dimension.getId()).thenReturn(UUID.randomUUID());
        when(dimension.getCategory()).thenReturn(DimensionCategory.ARCHETYPE);
        when(dimension.getName()).thenReturn("TestDimension");
        when(dimension.getGlobPatterns()).thenReturn(List.of("*.java"));
        when(ctxNodeDimensionRepository.findByDimensionIdWithNode(dimension.getId()))
                .thenReturn(List.of());
        when(chatClients.chatModelFor(provider, "gpt-4o", "sk-task-key")).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(
                        List.of(new Generation(new AssistantMessage("{\"synopsis\":\"Worker synopsis.\"}")))));

        UUID batchId = UUID.randomUUID();
        IngestionBatchLogService.BatchLogger batchLogger = new IngestionBatchLogService.BatchLogger(
                batchId, UUID.randomUUID(), mock(IngestionBatchLogService.class));
        ResearchDimensionTask task = new ResearchDimensionTask(batchId, provider, "gpt-4o", "sk-task-key", dimension);

        DimensionSynopsisResult result = worker.research(task, batchLogger, batchId);

        verify(chatClients).chatModelFor(provider, "gpt-4o", "sk-task-key");
        assertThat(result.synopsis()).isEqualTo("Worker synopsis.");
    }
}
