package com.kratisai.controlplane.websocket.environment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffManifestResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffManifestStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.event.SandboxExecutionDiffChangedEvent;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.service.BlobStorageService;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

@Component
public class EnvironmentDiffManifestRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.DiffManifest, EnvironmentResponsePayload> {

    private final EnvironmentExecutionGuard executionGuard;
    private final ExecutionDiffSnapshotRepository diffSnapshotRepository;
    private final ChatRepository chatRepository;
    private final BlobStorageService blobStorageService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    public EnvironmentDiffManifestRpcHandler(
            EnvironmentExecutionGuard executionGuard,
            ExecutionDiffSnapshotRepository diffSnapshotRepository,
            ChatRepository chatRepository,
            BlobStorageService blobStorageService,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper) {
        this.executionGuard = executionGuard;
        this.diffSnapshotRepository = diffSnapshotRepository;
        this.chatRepository = chatRepository;
        this.blobStorageService = blobStorageService;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.DiffManifest.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.DiffManifest> getPayloadType() {
        return EnvironmentRpcPayload.DiffManifest.class;
    }

    @Override
    @Transactional
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.DiffManifest params) {
        UUID execId = UUID.fromString(params.executionId());
        SandboxExecution execution = executionGuard.requireExecutionInEnvironment(sessionId, execId);

        Optional<ExecutionDiffSnapshot> existing = diffSnapshotRepository.findByExecutionId(execId);
        if (existing.isPresent()
                && params.manifestDigest().equals(existing.get().getManifestDigest())) {
            ExecutionDiffSnapshot current = existing.get();
            boolean metadataChanged = !Objects.equals(params.headCommit(), current.getHeadCommit())
                    || params.hasUnpushedChanges() != current.isHasUnpushedChanges()
                    || (params.baseCommit() != null
                            && !params.baseCommit().isBlank()
                            && !params.baseCommit().equals(current.getBaseCommit()));
            if (!metadataChanged) {
                return Flux.just(new DiffManifestResult(DiffManifestStatus.COMMITTED, List.of()));
            }
            if (params.baseCommit() != null && !params.baseCommit().isBlank()) {
                current.setBaseCommit(params.baseCommit());
                execution.setBaseCommitSha(params.baseCommit());
            }
            current.setHeadCommit(params.headCommit());
            current.setHasUnpushedChanges(params.hasUnpushedChanges());
            diffSnapshotRepository.save(current);
            chatRepository.touchUpdatedAt(execution.getChat().getId(), Instant.now());
            eventPublisher.publishEvent(new SandboxExecutionDiffChangedEvent(
                    execution.getChat().getTeam().getId(), execution.getChat().getId(), execId));
            return Flux.just(new DiffManifestResult(DiffManifestStatus.COMMITTED, List.of()));
        }

        Set<String> missing = new LinkedHashSet<>();
        for (EnvironmentConnectorResult.GitDiffManifestFile file : params.files()) {
            String sectionPath = "diffs/" + execId + "/" + file.sha();
            if (!blobStorageService.exists(sectionPath)) {
                missing.add(file.sha());
            }
            if (file.isImage()) {
                addMissingImageBlob(missing, execId, file.oldImageSha());
                addMissingImageBlob(missing, execId, file.newImageSha());
            }
        }

        if (!missing.isEmpty()) {
            return Flux.just(new DiffManifestResult(DiffManifestStatus.INCOMPLETE, List.copyOf(missing)));
        }

        String summaryJson;
        try {
            summaryJson = objectMapper.writeValueAsString(params.files());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize diff manifest for execution " + execId, e);
        }

        ExecutionDiffSnapshot snapshot = existing.orElseGet(() -> new ExecutionDiffSnapshot(
                execId,
                params.baseCommit(),
                params.headCommit(),
                params.totalAdditions(),
                params.totalDeletions(),
                summaryJson,
                params.manifestDigest(),
                params.hasUnpushedChanges()));

        snapshot.setBaseCommit(params.baseCommit());
        snapshot.setHeadCommit(params.headCommit());
        snapshot.setTotalAdditions(params.totalAdditions());
        snapshot.setTotalDeletions(params.totalDeletions());
        snapshot.setSummaryJson(summaryJson);
        snapshot.setManifestDigest(params.manifestDigest());
        snapshot.setHasUnpushedChanges(params.hasUnpushedChanges());
        if (params.baseCommit() != null && !params.baseCommit().isBlank()) {
            execution.setBaseCommitSha(params.baseCommit());
        }
        diffSnapshotRepository.save(snapshot);
        chatRepository.touchUpdatedAt(execution.getChat().getId(), Instant.now());

        UUID teamId = execution.getChat().getTeam().getId();
        UUID chatId = execution.getChat().getId();
        eventPublisher.publishEvent(new SandboxExecutionDiffChangedEvent(teamId, chatId, execId));

        return Flux.just(new DiffManifestResult(DiffManifestStatus.COMMITTED, List.of()));
    }

    private void addMissingImageBlob(Set<String> missing, UUID execId, String sha) {
        if (sha == null || sha.isBlank()) {
            return;
        }
        String blobPath = "diffs/" + execId + "/images/" + sha;
        if (!blobStorageService.exists(blobPath)) {
            missing.add(sha);
        }
    }
}
