package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.DiffFileDto;
import com.kratisai.controlplane.api.restdto.DiffSummaryDto;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.GitDiffStatus;
import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.CanvasType;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.Team;
import com.kratisai.controlplane.model.User;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;

@ExtendWith(MockitoExtension.class)
class SandboxExecutionDiffServiceTest {

    @Mock
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Mock
    private ChatRepository chatRepository;

    @Mock
    private EnvironmentRpcClient environmentRpcClient;

    @Mock
    private ExecutionDiffSnapshotRepository diffSnapshotRepository;

    @Mock
    private BlobStorageService blobStorageService;

    @Mock
    private ExecutionEnvironmentService executionEnvironmentService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SandboxExecutionDiffService service;

    private UUID userId;
    private UUID chatId;
    private UUID executionId;
    private UUID envId;
    private SandboxExecution execution;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        chatId = UUID.randomUUID();
        executionId = UUID.randomUUID();
        envId = UUID.randomUUID();

        User user = new User("user@test.com", "User", "hash");
        user.setId(userId);
        Team team = new Team("Team", "desc");
        team.setId(UUID.randomUUID());
        ChatEntity chat = new ChatEntity(team, user, "Session");
        chat.setId(chatId);

        ExecutionEnvironment environment = new ExecutionEnvironment();
        environment.setId(envId);
        environment.setTeam(team);
        environment.setStatus(EnvironmentStatus.CONNECTED);

        Repository repository =
                new Repository("my-repo", "https://github.com/test/repo.git", "main", RepositoryType.GITHUB);
        repository.setTeam(team);

        CanvasEntity canvas = new CanvasEntity(chatId, "diff-spec", "Test Spec", "content");
        canvas.setCanvasType(CanvasType.SPEC);
        canvas.setNewRepoName("Test Repository");
        execution = new SandboxExecution();
        execution.setId(executionId);
        execution.setCanvas(canvas);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        execution.setRepository(repository);

        service = new SandboxExecutionDiffService(
                sandboxExecutionRepository,
                chatRepository,
                environmentRpcClient,
                diffSnapshotRepository,
                blobStorageService,
                objectMapper,
                executionEnvironmentService);

        when(chatRepository.findById(chatId)).thenReturn(Optional.of(chat));
        when(sandboxExecutionRepository.findById(executionId)).thenReturn(Optional.of(execution));
    }

    private static String manifestEntry(String path, int additions, int deletions, String sha) {
        return "{\"path\":\"" + path + "\",\"status\":\"MODIFIED\",\"additions\":" + additions
                + ",\"deletions\":" + deletions + ",\"isCollapsedByDefault\":false,\"sha\":\"" + sha
                + "\",\"size\":10}";
    }

    private static String imageManifestEntry(
            String path, GitDiffStatus status, String sha, String mimeType, String oldImageSha, String newImageSha) {
        return "{\"path\":\"" + path + "\",\"status\":\"" + status + "\",\"additions\":0,\"deletions\":0,"
                + "\"isCollapsedByDefault\":false,\"sha\":\"" + sha + "\",\"size\":10,\"isImage\":true,"
                + "\"mimeType\":" + jsonString(mimeType) + ",\"oldImageSha\":" + jsonString(oldImageSha)
                + ",\"newImageSha\":" + jsonString(newImageSha) + "}";
    }

    private static String jsonString(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static byte[] pngBytes() {
        return new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};
    }

    private ExecutionDiffSnapshot snapshot(String manifestJson) {
        return new ExecutionDiffSnapshot(executionId, "commit-1", "commit-2", 8, 2, manifestJson, "digest-1", true);
    }

    private void storedSection(String sha, String section) {
        when(blobStorageService.getObjectBytes("diffs/" + executionId + "/" + sha))
                .thenReturn(section.getBytes(StandardCharsets.UTF_8));
    }

    private void givenSnapshot(String manifestJson) {
        when(diffSnapshotRepository.findByExecutionId(executionId)).thenReturn(Optional.of(snapshot(manifestJson)));
    }

    @Test
    void getDiffSummary_mapsManifestEntries() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 8, 2, "abc123") + "]");

        DiffSummaryDto result = service.getDiffSummary(userId, chatId, executionId);

        assertThat(result.baseCommit()).isEqualTo("commit-1");
        assertThat(result.headCommit()).isEqualTo("commit-2");
        assertThat(result.totalAdditions()).isEqualTo(8);
        assertThat(result.totalDeletions()).isEqualTo(2);
        assertThat(result.files()).hasSize(1);
        assertThat(result.files().getFirst().path()).isEqualTo("src/App.tsx");
        assertThat(result.files().getFirst().status()).isEqualTo(GitDiffStatus.MODIFIED);
        assertThat(result.files().getFirst().additions()).isEqualTo(8);
    }

    @Test
    void getDiffSummary_withoutSnapshot_returnsEmptySummary() {
        when(diffSnapshotRepository.findByExecutionId(executionId)).thenReturn(Optional.empty());

        DiffSummaryDto result = service.getDiffSummary(userId, chatId, executionId);

        assertThat(result.baseCommit()).isEmpty();
        assertThat(result.headCommit()).isEmpty();
        assertThat(result.totalAdditions()).isZero();
        assertThat(result.totalDeletions()).isZero();
        assertThat(result.files()).isEmpty();
    }

    @Test
    void getDiffSummary_corruptManifest_failsLoudly() {
        givenSnapshot("not-json");

        assertThatThrownBy(() -> service.getDiffSummary(userId, chatId, executionId))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("unreadable");
    }

    @Test
    void getDiffSummary_entryWithoutSha_failsLoudly() {
        givenSnapshot(
                "[{\"path\":\"src/App.tsx\",\"status\":\"MODIFIED\",\"additions\":8,\"deletions\":2,\"isCollapsedByDefault\":false}]");

        assertThatThrownBy(() -> service.getDiffSummary(userId, chatId, executionId))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void getDiffSummary_connectedEnvironment_neverContactsConnector() {
        givenSnapshot("[]");

        service.getDiffSummary(userId, chatId, executionId);

        verifyNoInteractions(environmentRpcClient);
    }

    @Test
    void getFileDiff_returnsStoredSectionWithManifestCounts() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 2, 1, "abc123") + "]");
        storedSection("abc123", "diff --git a/src/App.tsx b/src/App.tsx\n-old\n+new\n+extra\n");

        DiffFileDto fileDiff = service.getFileDiff(userId, chatId, executionId, "src/App.tsx");

        assertThat(fileDiff.path()).isEqualTo("src/App.tsx");
        assertThat(fileDiff.additions()).isEqualTo(2);
        assertThat(fileDiff.deletions()).isEqualTo(1);
        assertThat(fileDiff.patch()).contains("+new");
    }

    @Test
    void getFileDiff_pathNotInManifest_returnsEmptyPatch() {
        givenSnapshot("[" + manifestEntry("src/Other.tsx", 1, 0, "other") + "]");

        DiffFileDto fileDiff = service.getFileDiff(userId, chatId, executionId, "src/App.tsx");

        assertThat(fileDiff.path()).isEqualTo("src/App.tsx");
        assertThat(fileDiff.patch()).isEmpty();
        verify(blobStorageService, never()).getObjectBytes(any());
    }

    @Test
    void getFileDiff_withoutSnapshot_returnsEmptyPatch() {
        when(diffSnapshotRepository.findByExecutionId(executionId)).thenReturn(Optional.empty());

        assertThat(service.getFileDiff(userId, chatId, executionId, "src/App.tsx")
                        .patch())
                .isEmpty();
    }

    @Test
    void getFileDiff_missingSection_failsLoudly() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 1, 0, "gone") + "]");

        assertThatThrownBy(() -> service.getFileDiff(userId, chatId, executionId, "src/App.tsx"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("missing");
    }

    @Test
    void exportPatch_concatenatesSectionsInManifestOrder() {
        givenSnapshot("[" + manifestEntry("a.txt", 1, 0, "sha-a") + "," + manifestEntry("b.txt", 1, 0, "sha-b") + "]");
        storedSection("sha-a", "diff --git a/a.txt b/a.txt\n+a\n");
        storedSection("sha-b", "diff --git a/b.txt b/b.txt\n+b\n");

        assertThat(service.exportPatch(userId, chatId, executionId))
                .isEqualTo("diff --git a/a.txt b/a.txt\n+a\ndiff --git a/b.txt b/b.txt\n+b\n");
    }

    @Test
    void exportPatch_withoutSnapshot_returnsEmptyString() {
        when(diffSnapshotRepository.findByExecutionId(executionId)).thenReturn(Optional.empty());

        assertThat(service.exportPatch(userId, chatId, executionId)).isEmpty();
    }

    @Test
    void getReadFileSlice_requestsLiveSliceFromConnector() throws Exception {
        when(environmentRpcClient.request(
                        eq(envId), any(EnvironmentRpcPayload.ReadFileSlice.class), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(new EnvironmentConnectorResult.ReadFileSlice("src/App.tsx", 1, List.of("line 1")));

        var slice = service.getReadFileSlice(userId, chatId, executionId, "src/App.tsx", 1, 10);

        assertThat(slice.path()).isEqualTo("src/App.tsx");
        assertThat(slice.lines()).containsExactly("line 1");
    }

    @Test
    void getReadFileSlice_noEnvironment_throwsBadRequest() {
        execution.setEnvironment(null);

        assertThatThrownBy(() -> service.getReadFileSlice(userId, chatId, executionId, "src/App.tsx", 1, 10))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("associated environment");
    }

    @Test
    void getDiffSummary_connectedEnvironment_touchesActivity() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 8, 2, "b-sha") + "]");

        service.getDiffSummary(userId, chatId, executionId);

        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void getDiffSummary_sleepingEnvironment_doesNotTouchActivity() {
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        givenSnapshot("[" + manifestEntry("src/App.tsx", 8, 2, "b-sha") + "]");

        service.getDiffSummary(userId, chatId, executionId);

        verify(executionEnvironmentService, never()).touchActiveEnvironment(any());
    }

    @Test
    void getFileDiff_touchesActivityWhenConnected() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 8, 2, "b-sha") + "]");
        storedSection("b-sha", "patch");

        service.getFileDiff(userId, chatId, executionId, "src/App.tsx");

        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void exportPatch_touchesActivityWhenConnected() {
        givenSnapshot("[" + manifestEntry("src/App.tsx", 8, 2, "b-sha") + "]");
        storedSection("b-sha", "patch");

        service.exportPatch(userId, chatId, executionId);

        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void getReadFileSlice_touchesActivityWhenConnected() throws Exception {
        when(environmentRpcClient.request(
                        eq(envId), any(EnvironmentRpcPayload.ReadFileSlice.class), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(new EnvironmentConnectorResult.ReadFileSlice("src/App.tsx", 1, List.of("line 1")));

        service.getReadFileSlice(userId, chatId, executionId, "src/App.tsx", 1, 10);

        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void getReadFileSlice_withoutEnvironment_neverTouchesActivity() {
        execution.setEnvironment(null);

        assertThatThrownBy(() -> service.getReadFileSlice(userId, chatId, executionId, "src/App.tsx", 1, 10))
                .isInstanceOf(ResponseStatusException.class);

        verifyNoInteractions(executionEnvironmentService);
    }

    @Test
    void getDiffSummary_includesImageMetadata() {
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");

        DiffSummaryDto result = service.getDiffSummary(userId, chatId, executionId);

        assertThat(result.files()).hasSize(1);
        assertThat(result.files().getFirst().isImage()).isTrue();
        assertThat(result.files().getFirst().mimeType()).isEqualTo("image/png");
        assertThat(result.files().getFirst().oldImageSha()).isEqualTo("old-1");
        assertThat(result.files().getFirst().newImageSha()).isEqualTo("new-1");
    }

    @Test
    void getDiffImage_servesStoredOldBlobWithContentType() {
        byte[] bytes = pngBytes();
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/old-1"))
                .thenReturn(new ByteArrayInputStream(bytes));

        SandboxExecutionDiffService.DiffImageResult result =
                service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "old");

        assertThat(result.content()).isEqualTo(bytes);
        assertThat(result.mediaType()).isEqualTo(MediaType.IMAGE_PNG);
        verifyNoInteractions(environmentRpcClient);
        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void getDiffImage_servesStoredNewBlobWhileEnvironmentSleeping() {
        byte[] bytes = new byte[] {1, 2, 3, 4};
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(new ByteArrayInputStream(bytes));

        SandboxExecutionDiffService.DiffImageResult result =
                service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new");

        assertThat(result.content()).isEqualTo(bytes);
        assertThat(result.mediaType()).isEqualTo(MediaType.IMAGE_PNG);
        verifyNoInteractions(environmentRpcClient);
        verify(executionEnvironmentService, never()).touchActiveEnvironment(any());
    }

    @Test
    void getDiffImage_fallsBackToLiveWorkspaceReadWhenConnectedAndNewBlobMissing() throws Exception {
        byte[] fallback = pngBytes();
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(null);
        when(environmentRpcClient.<EnvironmentConnectorResult.ReadFileBytes>request(
                        eq(envId),
                        argThat(payload -> payload instanceof EnvironmentRpcPayload.ReadFileBytes read
                                && "assets/logo.png".equals(read.path())
                                && read.maxBytes() == 8L * 1024 * 1024
                                && executionId.toString().equals(read.executionId())
                                && !read.deleteAfterRead()),
                        anyLong(),
                        eq(TimeUnit.SECONDS)))
                .thenReturn(new EnvironmentConnectorResult.ReadFileBytes(
                        "assets/logo.png",
                        fallback.length,
                        "base64",
                        Base64.getEncoder().encodeToString(fallback)));

        SandboxExecutionDiffService.DiffImageResult result =
                service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new");

        assertThat(result.content()).isEqualTo(fallback);
        assertThat(result.mediaType()).isEqualTo(MediaType.IMAGE_PNG);
        verify(executionEnvironmentService).touchActiveEnvironment(envId);
    }

    @Test
    void getDiffImage_missingNewBlobWhenNotConnectedReturnsNotFound() {
        execution.getEnvironment().setStatus(EnvironmentStatus.SLEEPING);
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(null);

        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not available");
        verifyNoInteractions(environmentRpcClient);
    }

    @Test
    void getDiffImage_mapsLiveReadFailuresToBadGateway() throws Exception {
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(null);
        when(environmentRpcClient.request(eq(envId), any(), anyLong(), eq(TimeUnit.SECONDS)))
                .thenThrow(new EnvironmentRpcClient.EnvironmentRpcException(-32000, "boom"));

        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Failed to read image from sandbox");
    }

    @Test
    void getDiffImage_rejectsStoredImageOverSizeCapWithoutLiveFallback() {
        byte[] oversized = new byte[(int) (8L * 1024 * 1024) + 1];
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(new ByteArrayInputStream(oversized));

        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
                    assertThat(e.getReason()).contains("maximum size");
                });
        verifyNoInteractions(environmentRpcClient);
    }

    @Test
    void getDiffImage_rejectsLiveImageOverSizeCap() throws Exception {
        byte[] oversized = new byte[(int) (8L * 1024 * 1024) + 1];
        givenSnapshot("["
                + imageManifestEntry("assets/logo.png", GitDiffStatus.MODIFIED, "sec-1", "image/png", "old-1", "new-1")
                + "]");
        when(blobStorageService.getObject("diffs/" + executionId + "/images/new-1"))
                .thenReturn(null);
        when(environmentRpcClient.<EnvironmentConnectorResult.ReadFileBytes>request(
                        eq(envId), any(EnvironmentRpcPayload.ReadFileBytes.class), anyLong(), eq(TimeUnit.SECONDS)))
                .thenReturn(new EnvironmentConnectorResult.ReadFileBytes(
                        "assets/logo.png",
                        oversized.length,
                        "base64",
                        Base64.getEncoder().encodeToString(oversized)));

        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "new"))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
                    assertThat(e.getReason()).contains("maximum size");
                });
    }

    @Test
    void getDiffImage_rejectsInvalidSideNonImageAndUnavailableSides() {
        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/logo.png", "sideways"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("side must be old or new");

        givenSnapshot("[" + manifestEntry("src/App.tsx", 1, 0, "sha") + "]");
        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "src/App.tsx", "new"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not an image");

        givenSnapshot("["
                + imageManifestEntry("assets/new.png", GitDiffStatus.ADDED, "sec-a", "image/png", null, "new-a") + "]");
        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/new.png", "old"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("No base image");

        givenSnapshot(
                "[" + imageManifestEntry("assets/gone.png", GitDiffStatus.DELETED, "sec-d", "image/png", "old-d", null)
                        + "]");
        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/gone.png", "new"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("No head image");

        assertThatThrownBy(() -> service.getDiffImage(userId, chatId, executionId, "assets/missing.png", "new"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("File not found in diff");
    }

    @Test
    void getDiffImage_resolvesImageMediaTypesByExtensionManifestAndProbe() {
        List<ImageCase> cases = List.of(
                new ImageCase("assets/a.png", null, new byte[] {1}, "image/png"),
                new ImageCase("assets/a.apng", null, new byte[] {1}, "image/apng"),
                new ImageCase("assets/a.jpg", null, new byte[] {1}, "image/jpeg"),
                new ImageCase("assets/a.jpeg", null, new byte[] {1}, "image/jpeg"),
                new ImageCase("assets/a.jpe", null, new byte[] {1}, "image/jpeg"),
                new ImageCase("assets/a.webp", null, new byte[] {1}, "image/webp"),
                new ImageCase("assets/a.svg", null, new byte[] {1}, "image/svg+xml"),
                new ImageCase("assets/a.gif", null, new byte[] {1}, "image/gif"),
                new ImageCase("assets/a.avif", null, new byte[] {1}, "image/avif"),
                new ImageCase("assets/a.ico", null, new byte[] {1}, "image/x-icon"),
                new ImageCase("assets/a.cur", null, new byte[] {1}, "image/x-icon"),
                new ImageCase("assets/a.bmp", null, new byte[] {1}, "image/bmp"),
                new ImageCase("assets/manifest-only.unknown", "image/apng", new byte[] {1}, "image/apng"),
                new ImageCase("assets/probe-png", null, new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47}, "image/png"),
                new ImageCase(
                        "assets/probe-jpeg", null, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}, "image/jpeg"),
                new ImageCase("assets/probe-gif", null, new byte[] {'G', 'I', 'F', '8'}, "image/gif"),
                new ImageCase(
                        "assets/probe-webp",
                        null,
                        new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'},
                        "image/webp"),
                new ImageCase("assets/probe-bmp", null, new byte[] {'B', 'M', 0, 0}, "image/bmp"),
                new ImageCase("assets/probe-ico", null, new byte[] {0, 0, 1, 0}, "image/x-icon"),
                new ImageCase(
                        "assets/probe-svg",
                        null,
                        "<svg viewBox=\"0 0 1 1\"/>".getBytes(StandardCharsets.UTF_8),
                        "image/svg+xml"),
                new ImageCase(
                        "assets/probe-xml-svg",
                        null,
                        "<?xml version=\"1.0\"?><svg><g/></svg>".getBytes(StandardCharsets.UTF_8),
                        "image/svg+xml"),
                new ImageCase(
                        "assets/probe-avif",
                        null,
                        new byte[] {0, 0, 0, 0, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f'},
                        "image/avif"),
                new ImageCase("assets/probe-unknown", null, new byte[] {1, 2, 3, 4}, "application/octet-stream"));

        List<String> manifestEntries = new ArrayList<>();
        Map<String, byte[]> blobs = new LinkedHashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            ImageCase imageCase = cases.get(i);
            String newSha = "probe-new-" + i;
            manifestEntries.add(imageManifestEntry(
                    imageCase.path(), GitDiffStatus.MODIFIED, "probe-sec-" + i, imageCase.mimeType(), null, newSha));
            blobs.put("diffs/" + executionId + "/images/" + newSha, imageCase.bytes());
        }
        givenSnapshot("[" + String.join(",", manifestEntries) + "]");
        for (Map.Entry<String, byte[]> entry : blobs.entrySet()) {
            when(blobStorageService.getObject(entry.getKey())).thenReturn(new ByteArrayInputStream(entry.getValue()));
        }

        for (int i = 0; i < cases.size(); i++) {
            ImageCase imageCase = cases.get(i);
            SandboxExecutionDiffService.DiffImageResult result =
                    service.getDiffImage(userId, chatId, executionId, imageCase.path(), "new");
            assertThat(result.mediaType().toString())
                    .as("media type for %s", imageCase.path())
                    .isEqualTo(imageCase.expectedMime());
        }
    }

    private record ImageCase(String path, String mimeType, byte[] bytes, String expectedMime) {}
}
