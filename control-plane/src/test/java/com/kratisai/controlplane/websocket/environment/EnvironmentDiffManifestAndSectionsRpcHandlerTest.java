package com.kratisai.controlplane.websocket.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffManifestResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffManifestStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffSectionsResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffSectionsStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.GitDiffStatus;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.service.BlobStorageService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import reactor.test.StepVerifier;

class EnvironmentDiffManifestAndSectionsRpcHandlerTest {

    private ExecutionDiffSnapshotRepository diffSnapshotRepository;
    private BlobStorageService blobStorageService;
    private ChatRepository chatRepository;
    private SandboxExecution execution;
    private ChatEntity chat;

    private EnvironmentDiffManifestRpcHandler manifestHandler;
    private EnvironmentDiffSectionsRpcHandler sectionsHandler;

    private final UUID execId = UUID.randomUUID();
    private final String sessionId = "session-123";

    @BeforeEach
    void setUp() {
        EnvironmentExecutionGuard executionGuard = mock(EnvironmentExecutionGuard.class);
        diffSnapshotRepository = mock(ExecutionDiffSnapshotRepository.class);
        chatRepository = mock(ChatRepository.class);
        blobStorageService = mock(BlobStorageService.class);
        ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
        ObjectMapper objectMapper = new ObjectMapper();

        manifestHandler = new EnvironmentDiffManifestRpcHandler(
                executionGuard,
                diffSnapshotRepository,
                chatRepository,
                blobStorageService,
                eventPublisher,
                objectMapper);
        sectionsHandler = new EnvironmentDiffSectionsRpcHandler(executionGuard, blobStorageService);

        execution = mock(SandboxExecution.class);
        when(execution.getId()).thenReturn(execId);
        chat = mock(ChatEntity.class);
        Team team = mock(Team.class);
        when(execution.getChat()).thenReturn(chat);
        when(execution.getBaseCommitSha()).thenReturn("base");
        when(chat.getTeam()).thenReturn(team);
        when(chat.getId()).thenReturn(UUID.randomUUID());
        when(team.getId()).thenReturn(UUID.randomUUID());
        when(executionGuard.requireExecutionInEnvironment(eq(sessionId), eq(execId)))
                .thenReturn(execution);
    }

    @Test
    void manifestHandler_returnsCommitted_whenAlreadyCommittedWithSameDigest() {
        ExecutionDiffSnapshot existing = new ExecutionDiffSnapshot();
        existing.setBaseCommit("base");
        existing.setHeadCommit("head");
        existing.setManifestDigest("digest-123");
        existing.setHasUnpushedChanges(true);
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.of(existing));

        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base", "head", 1, 0, "digest-123", true, List.of());

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    assertThat(res).isInstanceOf(DiffManifestResult.class);
                    DiffManifestResult r = (DiffManifestResult) res;
                    assertThat(r.status()).isEqualTo(DiffManifestStatus.COMMITTED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();
        verify(diffSnapshotRepository, never()).save(any());
    }

    @Test
    void manifestHandler_updatesHeadAndUnpushedFlagWithoutReuploadingBlobs_whenOnlyMetadataChanges() {
        ExecutionDiffSnapshot existing = new ExecutionDiffSnapshot();
        existing.setBaseCommit("base");
        existing.setHeadCommit("head-old");
        existing.setManifestDigest("digest-123");
        existing.setHasUnpushedChanges(true);
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.of(existing));

        EnvironmentConnectorResult.GitDiffManifestFile file = new EnvironmentConnectorResult.GitDiffManifestFile(
                "file.txt", GitDiffStatus.MODIFIED, 1, 0, false, "sha1", 10, false, null, null, null);
        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base", "head-new", 1, 0, "digest-123", false, List.of(file));

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    assertThat(res).isInstanceOf(DiffManifestResult.class);
                    DiffManifestResult r = (DiffManifestResult) res;
                    assertThat(r.status()).isEqualTo(DiffManifestStatus.COMMITTED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();

        assertThat(existing.getHeadCommit()).isEqualTo("head-new");
        assertThat(existing.isHasUnpushedChanges()).isFalse();
        verify(blobStorageService, never()).exists(any());
        verify(diffSnapshotRepository).save(existing);
        verify(chatRepository).touchUpdatedAt(eq(chat.getId()), any());
    }

    @Test
    void manifestHandler_persistsNewBaseShaAndTouchesChat_whenDigestChanges() {
        ExecutionDiffSnapshot existing = new ExecutionDiffSnapshot();
        existing.setBaseCommit("base-old");
        existing.setManifestDigest("digest-old");
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.of(existing));

        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base-new", "head", 2, 1, "digest-new", true, List.of());

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .expectNextCount(1)
                .verifyComplete();

        assertThat(existing.getBaseCommit()).isEqualTo("base-new");
        assertThat(existing.getManifestDigest()).isEqualTo("digest-new");
        assertThat(existing.isHasUnpushedChanges()).isTrue();
        verify(execution).setBaseCommitSha("base-new");
        verify(chatRepository).touchUpdatedAt(eq(chat.getId()), any());
    }

    @Test
    void manifestHandler_keepsStoredBaseSha_whenSidecarSendsBlankBase() {
        ExecutionDiffSnapshot existing = new ExecutionDiffSnapshot();
        existing.setBaseCommit("base-old");
        existing.setManifestDigest("digest-old");
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.of(existing));

        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "", "head", 1, 0, "digest-new", true, List.of());

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .expectNextCount(1)
                .verifyComplete();

        verify(execution, never()).setBaseCommitSha(any());
    }

    @Test
    void manifestHandler_returnsIncomplete_whenBlobsMissing() {
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.empty());
        when(blobStorageService.exists("diffs/" + execId + "/sha1")).thenReturn(false);

        EnvironmentConnectorResult.GitDiffManifestFile file = new EnvironmentConnectorResult.GitDiffManifestFile(
                "file.txt", GitDiffStatus.MODIFIED, 1, 0, false, "sha1", 10, false, null, null, null);
        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base", "head", 1, 0, "digest-new", true, List.of(file));

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    assertThat(res).isInstanceOf(DiffManifestResult.class);
                    DiffManifestResult r = (DiffManifestResult) res;
                    assertThat(r.status()).isEqualTo(DiffManifestStatus.INCOMPLETE);
                    assertThat(r.missing()).containsExactly("sha1");
                })
                .verifyComplete();
    }

    @Test
    void sectionsHandler_storesSinglePartSection_andValidatesSha() {
        String data = "diff --git a/file b/file\n";
        String sha = sha256(data.getBytes(StandardCharsets.UTF_8));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 1, data, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    assertThat(res).isInstanceOf(DiffSectionsResult.class);
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();

        verify(blobStorageService)
                .putObject(eq("diffs/" + execId + "/" + sha), any(), eq((long) data.length()), eq("text/plain"));
    }

    @Test
    void sectionsHandler_throwsShaMismatch_onCorruptData() {
        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart("badsha", 0, 1, "data", null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class);
    }

    @Test
    void sectionsHandler_exposesMethodNameAndPayloadType() {
        assertThat(sectionsHandler.getMethodName()).isEqualTo(EnvironmentRpcPayload.DiffSections.METHOD);
        assertThat(sectionsHandler.getPayloadType()).isEqualTo(EnvironmentRpcPayload.DiffSections.class);
    }

    @Test
    void sectionsHandler_skipsAlreadyStoredSection() {
        String data = "diff --git a/file b/file\n";
        String sha = sha256(data.getBytes(StandardCharsets.UTF_8));
        when(blobStorageService.exists("diffs/" + execId + "/" + sha)).thenReturn(true);

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 1, data, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    assertThat(res).isInstanceOf(DiffSectionsResult.class);
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();

        verify(blobStorageService, never()).putObject(any(), any(InputStream.class), anyLong(), any());
        verify(blobStorageService, never()).deleteObject(any());
    }

    @Test
    void sectionsHandler_returnsEmptyStored_whenNoParts() {
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of());

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();

        verifyNoInteractions(blobStorageService);
    }

    @Test
    void sectionsHandler_reportsMissing_whenMultipartIncomplete() {
        String full = "diff --git a/big b/big\nline1\nline2\nline3\n";
        String sha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk0 = full.substring(0, full.length() / 2);
        String part0Path = "diffs/" + execId + "/" + sha + ".part0";
        String part1Path = "diffs/" + execId + "/" + sha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(false);

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 2, chunk0, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).containsExactly(sha);
                })
                .verifyComplete();

        verify(blobStorageService)
                .putObject(eq(part0Path), any(InputStream.class), eq((long) chunk0.length()), eq("text/plain"));
        verify(blobStorageService, never()).deleteObject(any());
        verify(blobStorageService, never())
                .putObject(eq("diffs/" + execId + "/" + sha), any(InputStream.class), anyLong(), any());
    }

    @Test
    void sectionsHandler_assemblesMultipart_whenFinalPartArrives() {
        String full = "diff --git a/big b/big\nassembled-content\n";
        String sha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk0 = full.substring(0, full.length() / 2);
        String chunk1 = full.substring(full.length() / 2);
        String finalPath = "diffs/" + execId + "/" + sha;
        String part0Path = finalPath + ".part0";
        String part1Path = finalPath + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk0.getBytes(StandardCharsets.UTF_8)));
        when(blobStorageService.getObject(part1Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk1, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).isEmpty();
                })
                .verifyComplete();

        byte[] fullBytes = full.getBytes(StandardCharsets.UTF_8);
        verify(blobStorageService)
                .putObject(eq(finalPath), any(InputStream.class), eq((long) fullBytes.length), eq("text/plain"));
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_throwsShaMismatch_whenAssembledMultipartCorrupt() {
        String real = "real diff content";
        String claimedSha = sha256("something else".getBytes(StandardCharsets.UTF_8));
        String chunk0 = real.substring(0, real.length() / 2);
        String chunk1 = real.substring(real.length() / 2);
        String part0Path = "diffs/" + execId + "/" + claimedSha + ".part0";
        String part1Path = "diffs/" + execId + "/" + claimedSha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path))
                .thenReturn(new ByteArrayInputStream(chunk0.getBytes(StandardCharsets.UTF_8)));
        when(blobStorageService.getObject(part1Path))
                .thenReturn(new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(claimedSha, 1, 2, chunk1, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("SHA mismatch for assembled section"));
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
        verify(blobStorageService, never())
                .putObject(eq("diffs/" + execId + "/" + claimedSha), any(InputStream.class), anyLong(), any());
    }

    @Test
    void sectionsHandler_wrapsIOException_whenPartReadFails() {
        String full = "diff content that fails to read";
        String sha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk = full.substring(full.length() / 2);
        String part0Path = "diffs/" + execId + "/" + sha + ".part0";
        String part1Path = "diffs/" + execId + "/" + sha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path)).thenReturn(failingStream());
        when(blobStorageService.getObject(part1Path))
                .thenReturn(new ByteArrayInputStream(chunk.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed reading part " + part0Path);
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
        verify(blobStorageService, never())
                .putObject(eq("diffs/" + execId + "/" + sha), any(InputStream.class), anyLong(), any());
    }

    @Test
    void sectionsHandler_handlesMixedBatch_skippedStoredAndIncomplete() {
        String storedData = "already stored";
        String storedSha = sha256(storedData.getBytes(StandardCharsets.UTF_8));
        when(blobStorageService.exists("diffs/" + execId + "/" + storedSha)).thenReturn(true);

        String singleData = "fresh single part";
        String singleSha = sha256(singleData.getBytes(StandardCharsets.UTF_8));

        String full = "multipart full content for mixed batch";
        String multiSha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk0 = full.substring(0, full.length() / 2);
        String multiPart0Path = "diffs/" + execId + "/" + multiSha + ".part0";
        String multiPart1Path = "diffs/" + execId + "/" + multiSha + ".part1";
        when(blobStorageService.exists(multiPart0Path)).thenReturn(true);
        when(blobStorageService.exists(multiPart1Path)).thenReturn(false);

        EnvironmentRpcPayload.DiffSections params = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-1",
                List.of(
                        new EnvironmentConnectorResult.DiffSectionPart(storedSha, 0, 1, storedData, null),
                        new EnvironmentConnectorResult.DiffSectionPart(singleSha, 0, 1, singleData, null),
                        new EnvironmentConnectorResult.DiffSectionPart(multiSha, 0, 2, chunk0, null)));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                    assertThat(r.missing()).containsExactly(multiSha);
                })
                .verifyComplete();

        verify(blobStorageService, never())
                .putObject(eq("diffs/" + execId + "/" + storedSha), any(InputStream.class), anyLong(), any());
        verify(blobStorageService)
                .putObject(
                        eq("diffs/" + execId + "/" + singleSha),
                        any(InputStream.class),
                        eq((long) singleData.length()),
                        eq("text/plain"));
    }

    private static InputStream failingStream() {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("boom");
            }
        };
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void manifestHandler_returnsIncomplete_whenImageBlobMissingAndDedupesSharedSha() {
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.empty());
        when(blobStorageService.exists("diffs/" + execId + "/sha-img")).thenReturn(true);
        when(blobStorageService.exists("diffs/" + execId + "/images/old-img")).thenReturn(true);
        when(blobStorageService.exists("diffs/" + execId + "/images/new-img")).thenReturn(false);

        EnvironmentConnectorResult.GitDiffManifestFile first = new EnvironmentConnectorResult.GitDiffManifestFile(
                "a.png", GitDiffStatus.MODIFIED, 0, 0, false, "sha-img", 10, true, "image/png", "old-img", "new-img");
        EnvironmentConnectorResult.GitDiffManifestFile second = new EnvironmentConnectorResult.GitDiffManifestFile(
                "b.png", GitDiffStatus.MODIFIED, 0, 0, false, "sha-img", 10, true, "image/png", "old-img", "new-img");
        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base", "head", 0, 0, "digest-image", true, List.of(first, second));

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffManifestResult r = (DiffManifestResult) res;
                    assertThat(r.status()).isEqualTo(DiffManifestStatus.INCOMPLETE);
                    assertThat(r.missing()).containsExactly("new-img");
                })
                .verifyComplete();
    }

    @Test
    void manifestHandler_persistsImageMetadataWhenBlobsExist() {
        when(diffSnapshotRepository.findByExecutionId(execId)).thenReturn(Optional.empty());
        when(blobStorageService.exists(any())).thenReturn(true);

        EnvironmentConnectorResult.GitDiffManifestFile file = new EnvironmentConnectorResult.GitDiffManifestFile(
                "assets/logo.png",
                GitDiffStatus.MODIFIED,
                0,
                0,
                true,
                "sec-img",
                12,
                true,
                "image/png",
                "old-img",
                "new-img");
        EnvironmentRpcPayload.DiffManifest params = new EnvironmentRpcPayload.DiffManifest(
                execId.toString(), "base", "head", 0, 0, "digest-image", true, List.of(file));

        StepVerifier.create(manifestHandler.handle(sessionId, 1, params))
                .assertNext(
                        res -> assertThat(((DiffManifestResult) res).status()).isEqualTo(DiffManifestStatus.COMMITTED))
                .verifyComplete();

        ArgumentCaptor<ExecutionDiffSnapshot> snapshotCaptor = ArgumentCaptor.forClass(ExecutionDiffSnapshot.class);
        verify(diffSnapshotRepository).save(snapshotCaptor.capture());
        String summaryJson = snapshotCaptor.getValue().getSummaryJson();
        assertThat(summaryJson)
                .contains("\"isImage\":true")
                .contains("\"mimeType\":\"image/png\"")
                .contains("\"oldImageSha\":\"old-img\"")
                .contains("\"newImageSha\":\"new-img\"");
    }

    @Test
    void sectionsHandler_storesBase64ImageSectionUnderImagesPath() throws Exception {
        byte[] raw = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};
        String encoded = Base64.getEncoder().encodeToString(raw);
        String sha = sha256(raw);
        String expectedPath = "diffs/" + execId + "/images/" + sha;
        when(blobStorageService.exists(expectedPath)).thenReturn(false);

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 1, encoded, "base64");
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-image", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(
                        res -> assertThat(((DiffSectionsResult) res).status()).isEqualTo(DiffSectionsStatus.STORED))
                .verifyComplete();

        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(blobStorageService)
                .putObject(
                        eq(expectedPath),
                        streamCaptor.capture(),
                        eq((long) raw.length),
                        eq("application/octet-stream"));
        assertThat(streamCaptor.getValue().readAllBytes()).isEqualTo(raw);
    }

    @Test
    void sectionsHandler_assemblesMultipartBase64Image() throws Exception {
        byte[] raw = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8};
        String encoded = Base64.getEncoder().encodeToString(raw);
        String chunk0 = encoded.substring(0, encoded.length() / 2);
        String chunk1 = encoded.substring(encoded.length() / 2);
        String sha = sha256(raw);
        String finalPath = "diffs/" + execId + "/images/" + sha;
        String part0Path = finalPath + ".part0";
        String part1Path = finalPath + ".part1";
        when(blobStorageService.exists(finalPath)).thenReturn(false);
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk0.getBytes(StandardCharsets.UTF_8)));
        when(blobStorageService.getObject(part1Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk1, "base64");
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-image", List.of(part));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.missing()).isEmpty();
                    assertThat(r.status()).isEqualTo(DiffSectionsStatus.STORED);
                })
                .verifyComplete();

        ArgumentCaptor<InputStream> streamCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(blobStorageService)
                .putObject(
                        eq(finalPath), streamCaptor.capture(), eq((long) raw.length), eq("application/octet-stream"));
        assertThat(streamCaptor.getValue().readAllBytes()).isEqualTo(raw);
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_rejectsOversizedImageSection() {
        byte[] raw = new byte[8 * 1024 * 1024 + 1];
        String encoded = Base64.getEncoder().encodeToString(raw);
        String sha = "oversized-image";
        when(blobStorageService.exists("diffs/" + execId + "/images/" + sha)).thenReturn(false);
        EnvironmentRpcPayload.DiffSections params = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 1, encoded, "base64")));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("exceeds"));
        verify(blobStorageService, never()).putObject(any(), any(InputStream.class), anyLong(), any());
    }

    @Test
    void sectionsHandler_rejectsOversizedMultipartImageBeforePersistingPartAndDeletesStoredParts() {
        int maxBase64Chars = ((8 * 1024 * 1024 + 2) / 3) * 4;
        String nextPart = "AAAA";
        String existingPart = "A".repeat(maxBase64Chars - nextPart.length() + 1);
        String sha = "oversized-multipart-image";
        String finalPath = "diffs/" + execId + "/images/" + sha;
        String part0Path = finalPath + ".part0";
        String part1Path = finalPath + ".part1";
        when(blobStorageService.exists(finalPath)).thenReturn(false);
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(false);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(existingPart.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, nextPart, "base64");
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-image", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("exceeds"));
        verify(blobStorageService, never()).putObject(eq(part1Path), any(InputStream.class), anyLong(), any());
        verify(blobStorageService, never()).putObject(eq(finalPath), any(InputStream.class), anyLong(), any());
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_deletesMultipartPartsWhenDecodedImageExceedsCap() {
        byte[] raw = new byte[8 * 1024 * 1024 + 1];
        String encoded = Base64.getEncoder().encodeToString(raw);
        int midpoint = encoded.length() / 2;
        String chunk0 = encoded.substring(0, midpoint);
        String chunk1 = encoded.substring(midpoint);
        String sha = sha256(raw);
        String finalPath = "diffs/" + execId + "/images/" + sha;
        String part0Path = finalPath + ".part0";
        String part1Path = finalPath + ".part1";
        when(blobStorageService.exists(finalPath)).thenReturn(false);
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk0.getBytes(StandardCharsets.UTF_8)));
        when(blobStorageService.getObject(part1Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk1, "base64");
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-image", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("exceeds"));
        verify(blobStorageService, never()).putObject(eq(finalPath), any(InputStream.class), anyLong(), any());
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_rejectsInvalidPartIndexAndCount() {
        EnvironmentRpcPayload.DiffSections invalidIndex = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("sha", 2, 2, "data", null)));
        assertThatThrownBy(
                        () -> sectionsHandler.handle(sessionId, 1, invalidIndex).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Invalid diff section part index"));

        EnvironmentRpcPayload.DiffSections zeroCount = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("sha", 0, 0, "data", null)));
        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, zeroCount).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Invalid diff section part count"));

        EnvironmentRpcPayload.DiffSections tooManyParts = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("sha", 0, 33, "data", null)));
        assertThatThrownBy(
                        () -> sectionsHandler.handle(sessionId, 1, tooManyParts).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Invalid diff section part count"));
        verifyNoInteractions(blobStorageService);
    }

    @Test
    void sectionsHandler_rejectsOversizedTextSectionBeforePersisting() {
        int maxTextBytes = 16 * 1024 * 1024;
        String data = "a".repeat(maxTextBytes + 1);
        EnvironmentRpcPayload.DiffSections params = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-text",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("oversized-text", 0, 1, data, null)));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Text section exceeds"));
        verifyNoInteractions(blobStorageService);
    }

    @Test
    void sectionsHandler_rejectsOversizedMultipartTextBeforePersistingAndDeletesStoredParts() {
        int maxTextBytes = 16 * 1024 * 1024;
        String nextPart = "next";
        String existingPart = "a".repeat(maxTextBytes - nextPart.length() + 1);
        String sha = "oversized-multipart-text";
        String finalPath = "diffs/" + execId + "/" + sha;
        String part0Path = finalPath + ".part0";
        String part1Path = finalPath + ".part1";
        when(blobStorageService.exists(finalPath)).thenReturn(false);
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(false);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(existingPart.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, nextPart, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-text", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Text section exceeds"));
        verify(blobStorageService, never()).putObject(eq(part1Path), any(InputStream.class), anyLong(), any());
        verify(blobStorageService, never()).putObject(eq(finalPath), any(InputStream.class), anyLong(), any());
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_continuesCleanupAndPreservesOriginalErrorWhenDeleteFails() {
        String real = "real diff content";
        String claimedSha = sha256("something else".getBytes(StandardCharsets.UTF_8));
        String chunk0 = real.substring(0, real.length() / 2);
        String chunk1 = real.substring(real.length() / 2);
        String part0Path = "diffs/" + execId + "/" + claimedSha + ".part0";
        String part1Path = "diffs/" + execId + "/" + claimedSha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk0.getBytes(StandardCharsets.UTF_8)));
        when(blobStorageService.getObject(part1Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));
        doThrow(new RuntimeException("disk failure")).when(blobStorageService).deleteObject(part0Path);

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(claimedSha, 1, 2, chunk1, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("SHA mismatch for assembled section"));
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_failsReadWhenStoredPartDisappearsDuringAssembly() {
        String full = "diff content";
        String sha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk1 = full.substring(full.length() / 2);
        String part0Path = "diffs/" + execId + "/" + sha + ".part0";
        String part1Path = "diffs/" + execId + "/" + sha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(true);
        when(blobStorageService.exists(part1Path)).thenReturn(true);
        when(blobStorageService.getObject(part0Path)).thenReturn(null);
        when(blobStorageService.getObject(part1Path))
                .thenAnswer(invocation -> new ByteArrayInputStream(chunk1.getBytes(StandardCharsets.UTF_8)));

        EnvironmentConnectorResult.DiffSectionPart part =
                new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk1, null);
        EnvironmentRpcPayload.DiffSections params =
                new EnvironmentRpcPayload.DiffSections(execId.toString(), "digest-1", List.of(part));

        assertThatThrownBy(() -> sectionsHandler.handle(sessionId, 1, params).blockFirst())
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Failed reading part " + part0Path);
        verify(blobStorageService).deleteObject(part0Path);
        verify(blobStorageService).deleteObject(part1Path);
    }

    @Test
    void sectionsHandler_dedupesMissingShasWithinMultipartBatch() {
        String full = "diff --git a/dup b/dup\n";
        String sha = sha256(full.getBytes(StandardCharsets.UTF_8));
        String chunk0 = full.substring(0, full.length() / 2);
        String chunk1 = full.substring(full.length() / 2);
        String part0Path = "diffs/" + execId + "/" + sha + ".part0";
        String part1Path = "diffs/" + execId + "/" + sha + ".part1";
        when(blobStorageService.exists(part0Path)).thenReturn(false);
        when(blobStorageService.exists(part1Path)).thenReturn(false);

        EnvironmentRpcPayload.DiffSections params = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-1",
                List.of(
                        new EnvironmentConnectorResult.DiffSectionPart(sha, 0, 2, chunk0, null),
                        new EnvironmentConnectorResult.DiffSectionPart(sha, 1, 2, chunk1, null)));

        StepVerifier.create(sectionsHandler.handle(sessionId, 1, params))
                .assertNext(res -> {
                    DiffSectionsResult r = (DiffSectionsResult) res;
                    assertThat(r.missing()).containsExactly(sha);
                })
                .verifyComplete();
    }

    @Test
    void sectionsHandler_rejectsInvalidBase64AndUnsupportedEncoding() {
        EnvironmentRpcPayload.DiffSections invalidBase64 = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("sha", 0, 1, "%%%not-base64%%%", "base64")));
        assertThatThrownBy(() ->
                        sectionsHandler.handle(sessionId, 1, invalidBase64).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Invalid base64 section data"));

        EnvironmentRpcPayload.DiffSections unsupported = new EnvironmentRpcPayload.DiffSections(
                execId.toString(),
                "digest-image",
                List.of(new EnvironmentConnectorResult.DiffSectionPart("sha", 0, 1, "data", "gzip")));
        assertThatThrownBy(
                        () -> sectionsHandler.handle(sessionId, 1, unsupported).blockFirst())
                .isInstanceOf(RpcErrorException.class)
                .satisfies(
                        e -> assertThat(((RpcErrorException) e).error().data().toString())
                                .contains("Unsupported section encoding"));
    }
}
