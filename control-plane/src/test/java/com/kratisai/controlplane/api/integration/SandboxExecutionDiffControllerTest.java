package com.kratisai.controlplane.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kratisai.controlplane.api.restdto.SteerCommentDto;
import com.kratisai.controlplane.api.restdto.SteerExecutionRequest;
import com.kratisai.controlplane.model.CanvasEntity;
import com.kratisai.controlplane.model.CanvasType;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.ExecutionEnvironmentType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.repository.CanvasRepository;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.service.BlobStorageService;
import com.kratisai.controlplane.service.EnvironmentRpcClient;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.JwtService;
import com.kratisai.controlplane.testsupport.DatabaseCleaner;
import com.kratisai.controlplane.testsupport.SpringIntegrationTest;
import com.kratisai.controlplane.testsupport.TestDataFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

@SpringIntegrationTest
class SandboxExecutionDiffControllerTest {

    private static final byte[] LIVE_IMAGE_BYTES =
            new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 7, 8, 9};

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private DatabaseCleaner databaseCleaner;

    @Autowired
    private TestDataFactory testDataFactory;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ChatRepository chatRepository;

    @Autowired
    private ExecutionEnvironmentRepository executionEnvironmentRepository;

    @Autowired
    private SandboxExecutionRepository sandboxExecutionRepository;

    @Autowired
    private CanvasRepository canvasRepository;

    @Autowired
    private EnvironmentSessionRegistry sessionRegistry;

    @Autowired
    private EnvironmentRpcClient environmentRpcClient;

    @Autowired
    private ExecutionDiffSnapshotRepository executionDiffSnapshotRepository;

    @Autowired
    private BlobStorageService blobStorageService;

    private String authToken;
    private ChatEntity chat;
    private ExecutionEnvironment environment;
    private SandboxExecution execution;

    @BeforeEach
    void setUp() throws Exception {
        databaseCleaner.cleanAll();

        TestDataFactory.TestContext ctx = testDataFactory.createUserAndTeam();
        authToken =
                jwtService.generateAccessToken(ctx.user().getId(), ctx.user().getEmail());
        chat = chatRepository.save(new ChatEntity(ctx.team(), ctx.user(), "Diff Test Chat"));

        environment = new ExecutionEnvironment();
        environment.setTeam(chat.getTeam());
        environment.setName("Diff Test Env");
        environment.setType(ExecutionEnvironmentType.SANDBOX);
        environment.setStatus(EnvironmentStatus.CONNECTED);
        environment = executionEnvironmentRepository.save(environment);

        CanvasEntity canvas = new CanvasEntity(chat.getId(), "diff-spec", "Test Spec", "content");
        canvas.setCanvasType(CanvasType.SPEC);
        canvas.setNewRepoName("Test Repository");
        canvas = canvasRepository.save(canvas);

        execution = new SandboxExecution();
        execution.setCanvas(canvas);
        execution.setChat(chat);
        execution.setEnvironment(environment);
        execution.setStatus(SandboxExecutionStatus.RUNNING);
        execution = sandboxExecutionRepository.save(execution);

        WebSocketSession mockSession = Mockito.mock(WebSocketSession.class);
        Mockito.when(mockSession.getId()).thenReturn("mock-diff-session-" + UUID.randomUUID());
        Mockito.when(mockSession.isOpen()).thenReturn(true);

        Mockito.doAnswer(inv -> {
                    TextMessage msg = inv.getArgument(0);
                    JsonNode envelope = objectMapper.readTree(msg.getPayload());
                    if (envelope.has("method")) {
                        String method = envelope.get("method").asText();
                        ObjectNode response = objectMapper.createObjectNode();
                        response.put("jsonrpc", "2.0");
                        response.set("id", envelope.get("id"));

                        switch (method) {
                            case "env.read_file_slice" -> {
                                ObjectNode result = response.putObject("result");
                                result.put(
                                        "path",
                                        envelope.path("params").path("path").asText("src/Test.java"));
                                result.put(
                                        "startLine",
                                        envelope.path("params")
                                                .path("startLine")
                                                .asInt(1));
                                ArrayNode lines = result.putArray("lines");
                                lines.add("line 1 content");
                                lines.add("line 2 content");
                                environmentRpcClient.completeResponse(response);
                            }
                            case "env.read_file_bytes" -> {
                                ObjectNode result = response.putObject("result");
                                result.put(
                                        "path",
                                        envelope.path("params").path("path").asText("assets/logo.png"));
                                result.put("sizeBytes", LIVE_IMAGE_BYTES.length);
                                result.put("encoding", "base64");
                                result.put("data", Base64.getEncoder().encodeToString(LIVE_IMAGE_BYTES));
                                environmentRpcClient.completeResponse(response);
                            }
                            case "env.acp_prompt" -> {
                                ObjectNode result = response.putObject("result");
                                result.put("status", "completed");
                                environmentRpcClient.completeResponse(response);
                            }
                            case "env.steer" -> {
                                ObjectNode result = response.putObject("result");
                                result.put("status", "accepted");
                                environmentRpcClient.completeResponse(response);
                            }
                            case "env.apply_skills" -> {
                                ObjectNode result = response.putObject("result");
                                result.put("status", "applied");
                                environmentRpcClient.completeResponse(response);
                            }
                            default -> {
                                // Ignore unrecognized methods in mock
                            }
                        }
                    }
                    return null;
                })
                .when(mockSession)
                .sendMessage(Mockito.any(TextMessage.class));

        sessionRegistry.registerEnvironmentSession(mockSession, environment.getId());

        mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private void seedDiffSnapshot(int additions, int deletions, String section) {
        String sha = "sha-" + UUID.randomUUID();
        blobStorageService.putObject(
                "diffs/" + execution.getId() + "/" + sha, section.getBytes(StandardCharsets.UTF_8), "text/plain");
        String manifestJson = "[{\"path\":\"src/Test.java\",\"status\":\"MODIFIED\",\"additions\":" + additions
                + ",\"deletions\":" + deletions + ",\"isCollapsedByDefault\":false,\"sha\":\"" + sha
                + "\",\"size\":" + section.length() + "}]";
        executionDiffSnapshotRepository.save(new ExecutionDiffSnapshot(
                execution.getId(), "1111111", "2222222", additions, deletions, manifestJson, "digest-" + sha, true));
    }

    private void seedImageSnapshot(byte[] oldBytes, byte[] newBytes, boolean storeNewBlob) {
        String oldSha = "old-image-sha";
        String newSha = "new-image-sha";
        String secSha = "section-" + UUID.randomUUID();
        blobStorageService.putObject(
                "diffs/" + execution.getId() + "/" + secSha,
                "Binary files differ".getBytes(StandardCharsets.UTF_8),
                "text/plain");
        if (oldBytes != null) {
            blobStorageService.putObject(
                    "diffs/" + execution.getId() + "/images/" + oldSha, oldBytes, "application/octet-stream");
        }
        if (newBytes != null && storeNewBlob) {
            blobStorageService.putObject(
                    "diffs/" + execution.getId() + "/images/" + newSha, newBytes, "application/octet-stream");
        }
        String manifestJson = "[{\"path\":\"assets/logo.png\",\"status\":\"MODIFIED\",\"additions\":0,"
                + "\"deletions\":0,\"isCollapsedByDefault\":false,\"sha\":\""
                + secSha
                + "\",\"size\":20,\"isImage\":true,\"mimeType\":\"image/png\","
                + "\"oldImageSha\":"
                + (oldBytes == null ? "null" : "\"" + oldSha + "\"")
                + ",\"newImageSha\":"
                + (newBytes == null ? "null" : "\"" + newSha + "\"")
                + "}]";
        executionDiffSnapshotRepository.save(new ExecutionDiffSnapshot(
                execution.getId(), "1111111", "2222222", 0, 0, manifestJson, "digest-image", true));
    }

    @Test
    void getDiffImage_servesStoredBlobWithCacheAndInlineHeadersWhileSleeping() throws Exception {
        byte[] oldBytes = new byte[] {1, 2, 3};
        byte[] newBytes = new byte[] {4, 5, 6, 7};
        seedImageSnapshot(oldBytes, newBytes, true);
        environment.setStatus(EnvironmentStatus.SLEEPING);
        executionEnvironmentRepository.save(environment);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "new")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", "private, max-age=3600"))
                .andExpect(header().string("Content-Disposition", "inline"))
                .andExpect(content().bytes(newBytes));

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "old")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(content().bytes(oldBytes));
    }

    @Test
    void getDiffSummary_includesImageFlags() throws Exception {
        seedImageSnapshot(new byte[] {1}, new byte[] {2}, true);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.files[0].isImage").value(true))
                .andExpect(jsonPath("$.files[0].mimeType").value("image/png"))
                .andExpect(jsonPath("$.files[0].oldImageSha").value("old-image-sha"))
                .andExpect(jsonPath("$.files[0].newImageSha").value("new-image-sha"));
    }

    @Test
    void getDiffImage_fallsBackToLiveWorkspaceReadWhenConnectedAndBlobMissing() throws Exception {
        seedImageSnapshot(new byte[] {1, 2}, new byte[] {9, 9}, false);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "new")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", "private, no-cache"))
                .andExpect(content().bytes(LIVE_IMAGE_BYTES));
    }

    @Test
    void getDiffImage_marksShaLessLiveFallbackAsNoCache() throws Exception {
        seedImageSnapshot(new byte[] {1, 2}, null, false);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "new")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", "private, no-cache"))
                .andExpect(content().bytes(LIVE_IMAGE_BYTES));
    }

    @Test
    void getDiffImage_rejectsInvalidSideAndMissingBlobWhileSleeping() throws Exception {
        seedImageSnapshot(new byte[] {1, 2}, new byte[] {9, 9}, false);
        environment.setStatus(EnvironmentStatus.SLEEPING);
        executionEnvironmentRepository.save(environment);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "bogus")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/image",
                                chat.getId(),
                                execution.getId())
                        .param("path", "assets/logo.png")
                        .param("side", "new")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void getDiffSummary_servesPersistedCopyEvenWhileConnected() throws Exception {
        seedDiffSnapshot(15, 3, "diff --git a/src/Test.java b/src/Test.java\n+new");

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseCommit").value("1111111"))
                .andExpect(jsonPath("$.headCommit").value("2222222"))
                .andExpect(jsonPath("$.totalAdditions").value(15))
                .andExpect(jsonPath("$.totalDeletions").value(3))
                .andExpect(jsonPath("$.files[0].path").value("src/Test.java"))
                .andExpect(jsonPath("$.files[0].status").value("MODIFIED"));
    }

    @Test
    void getDiffSummary_whenEnvironmentConnected_touchesLastActivityAt() throws Exception {
        seedDiffSnapshot(15, 3, "diff --git a/src/Test.java b/src/Test.java\n+new");
        Instant stale = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(300);
        environment.setLastActivityAt(stale);
        executionEnvironmentRepository.save(environment);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk());

        assertThat(executionEnvironmentRepository
                        .findById(environment.getId())
                        .orElseThrow()
                        .getLastActivityAt())
                .isAfter(stale);
    }

    @Test
    void getDiffSummary_whenEnvironmentSleeping_doesNotTouchLastActivityAt() throws Exception {
        seedDiffSnapshot(15, 3, "diff --git a/src/Test.java b/src/Test.java\n+new");
        Instant stale = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(300);
        environment.setLastActivityAt(stale);
        environment.setStatus(EnvironmentStatus.SLEEPING);
        executionEnvironmentRepository.save(environment);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk());

        assertThat(executionEnvironmentRepository
                        .findById(environment.getId())
                        .orElseThrow()
                        .getLastActivityAt())
                .isEqualTo(stale);
    }

    @Test
    void getDiffSummary_whenEnvironmentSleeping_servesPersistedCopy() throws Exception {
        seedDiffSnapshot(15, 3, "diff --git a/src/Test.java b/src/Test.java\n+new");
        environment.setStatus(EnvironmentStatus.SLEEPING);
        executionEnvironmentRepository.save(environment);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseCommit").value("1111111"))
                .andExpect(jsonPath("$.files[0].path").value("src/Test.java"));
    }

    @Test
    void getDiffSummary_withoutPersistedCopy_returnsEmptySummary() throws Exception {
        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseCommit").value(""))
                .andExpect(jsonPath("$.totalAdditions").value(0))
                .andExpect(jsonPath("$.files.length()").value(0));
    }

    @Test
    void getFileDiff_returnsStoredSection() throws Exception {
        seedDiffSnapshot(2, 1, """
                        diff --git a/src/Test.java b/src/Test.java
                        --- a/src/Test.java
                        +++ b/src/Test.java
                        @@ -1,3 +1,5 @@
                        -old line
                        +line1
                        +line2
                        """);

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/file",
                                chat.getId(),
                                execution.getId())
                        .param("path", "src/Test.java")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value("src/Test.java"))
                .andExpect(jsonPath("$.additions").value(2))
                .andExpect(jsonPath("$.deletions").value(1))
                .andExpect(jsonPath("$.patch").isNotEmpty());
    }

    @Test
    void getReadFileSlice_returnsLines() throws Exception {
        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/context",
                                chat.getId(),
                                execution.getId())
                        .param("path", "src/Test.java")
                        .param("startLine", "1")
                        .param("endLine", "2")
                        .header("Authorization", "Bearer " + authToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.path").value("src/Test.java"))
                .andExpect(jsonPath("$.startLine").value(1))
                .andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.lines[0]").value("line 1 content"));
    }

    @Test
    void steerExecution_dispatchesSteeringPrompt() throws Exception {
        SteerExecutionRequest request = new SteerExecutionRequest(
                "Please fix the null check in parseToken",
                List.of(new SteerCommentDto("src/Test.java", 42, "token.trim()", "Check for null before trimming")));

        mockMvc.perform(post("/api/v1/chats/{chatId}/executions/{executionId}/steer", chat.getId(), execution.getId())
                        .header("Authorization", "Bearer " + authToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isAccepted());
    }

    @Test
    void steerExecution_whenExecutionCompleted_returnsBadRequest() throws Exception {
        execution.setStatus(SandboxExecutionStatus.COMPLETED);
        sandboxExecutionRepository.save(execution);

        SteerExecutionRequest request = new SteerExecutionRequest("Fix this", List.of());

        mockMvc.perform(post("/api/v1/chats/{chatId}/executions/{executionId}/steer", chat.getId(), execution.getId())
                        .header("Authorization", "Bearer " + authToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void getDiffSummary_unauthorized_returnsForbidden() throws Exception {
        TestDataFactory.TestContext otherCtx = testDataFactory.createUserAndTeam();
        String otherAuthToken = jwtService.generateAccessToken(
                otherCtx.user().getId(), otherCtx.user().getEmail());

        mockMvc.perform(get(
                                "/api/v1/chats/{chatId}/executions/{executionId}/diff/summary",
                                chat.getId(),
                                execution.getId())
                        .header("Authorization", "Bearer " + otherAuthToken))
                .andExpect(status().isForbidden());
    }
}
