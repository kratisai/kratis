package com.kratisai.controlplane.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.DiffFileDto;
import com.kratisai.controlplane.api.restdto.DiffSummaryDto;
import com.kratisai.controlplane.api.restdto.ReadFileSliceDto;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.GitDiffStatus;
import com.kratisai.controlplane.model.ChatEntity;
import com.kratisai.controlplane.model.EnvironmentStatus;
import com.kratisai.controlplane.model.ExecutionDiffSnapshot;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.repository.ChatRepository;
import com.kratisai.controlplane.repository.ExecutionDiffSnapshotRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Serves every diff review read from the control-plane copy.
 */
@Service
public class SandboxExecutionDiffService {

    private static final Logger logger = LoggerFactory.getLogger(SandboxExecutionDiffService.class);

    private static final long SLICE_TIMEOUT_SECONDS = 30;

    private static final long MAX_IMAGE_BYTES = 8L * 1024 * 1024;

    private static final Map<String, String> IMAGE_MIME_TYPES = imageMimeTypes();

    private final SandboxExecutionRepository sandboxExecutionRepository;
    private final ChatRepository chatRepository;
    private final EnvironmentRpcClient environmentRpcClient;
    private final ExecutionDiffSnapshotRepository diffSnapshotRepository;
    private final BlobStorageService blobStorageService;
    private final ObjectMapper objectMapper;
    private final ExecutionEnvironmentService executionEnvironmentService;

    public SandboxExecutionDiffService(
            SandboxExecutionRepository sandboxExecutionRepository,
            ChatRepository chatRepository,
            EnvironmentRpcClient environmentRpcClient,
            ExecutionDiffSnapshotRepository diffSnapshotRepository,
            BlobStorageService blobStorageService,
            ObjectMapper objectMapper,
            ExecutionEnvironmentService executionEnvironmentService) {
        this.sandboxExecutionRepository = sandboxExecutionRepository;
        this.chatRepository = chatRepository;
        this.environmentRpcClient = environmentRpcClient;
        this.diffSnapshotRepository = diffSnapshotRepository;
        this.blobStorageService = blobStorageService;
        this.objectMapper = objectMapper;
        this.executionEnvironmentService = executionEnvironmentService;
    }

    public record DiffImageResult(byte[] content, MediaType mediaType, boolean cacheable) {}

    @Transactional(readOnly = true)
    public DiffSummaryDto getDiffSummary(UUID userId, UUID chatId, UUID executionId) {
        SandboxExecution execution = validateAndGetExecution(userId, chatId, executionId);
        touchIfConnected(execution);
        return getDiffSummaryFromSnapshot(executionId);
    }

    @Transactional(readOnly = true)
    public DiffFileDto getFileDiff(UUID userId, UUID chatId, UUID executionId, String path) {
        Objects.requireNonNull(path, "path is required");
        SandboxExecution execution = validateAndGetExecution(userId, chatId, executionId);
        touchIfConnected(execution);
        return getFileDiffFromSnapshot(executionId, path);
    }

    /** Live-only: reads the current workspace file content from the sandbox for hunk expansion. */
    @Transactional(readOnly = true)
    public ReadFileSliceDto getReadFileSlice(
            UUID userId, UUID chatId, UUID executionId, String path, int startLine, int endLine) {
        Objects.requireNonNull(path, "path is required");
        SandboxExecution execution = validateAndGetExecution(userId, chatId, executionId);
        touchIfConnected(execution);
        var env = execution.getEnvironment();
        if (env == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Execution has no associated environment");
        }

        try {
            EnvironmentConnectorResult.ReadFileSlice result = environmentRpcClient.request(
                    env.getId(),
                    new EnvironmentRpcPayload.ReadFileSlice(path, startLine, endLine, executionId.toString()),
                    SLICE_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);

            if (result == null) {
                return new ReadFileSliceDto(path, startLine, List.of());
            }

            return new ReadFileSliceDto(result.path(), result.startLine(), result.lines());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "File slice request interrupted", e);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(
                    HttpStatus.GATEWAY_TIMEOUT, "Timed out fetching file slice from sandbox", e);
        } catch (EnvironmentRpcClient.EnvironmentRpcException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Failed to read file slice: " + e.getMessage(), e);
        }
    }

    @Transactional(readOnly = true)
    public DiffImageResult getDiffImage(UUID userId, UUID chatId, UUID executionId, String path, String side) {
        Objects.requireNonNull(path, "path is required");
        if (!"old".equals(side) && !"new".equals(side)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "side must be old or new");
        }
        SandboxExecution execution = validateAndGetExecution(userId, chatId, executionId);
        touchIfConnected(execution);

        EnvironmentConnectorResult.GitDiffManifestFile file = manifestFiles(executionId).stream()
                .filter(candidate -> candidate.path().equals(path))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "File not found in diff"));
        if (!file.isImage() && !isImagePath(path)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File is not an image");
        }
        if ("old".equals(side) && file.status() == GitDiffStatus.ADDED) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No base image for added file");
        }
        if ("new".equals(side) && file.status() == GitDiffStatus.DELETED) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No head image for deleted file");
        }

        String sha = "old".equals(side) ? file.oldImageSha() : file.newImageSha();
        byte[] bytes = null;
        boolean cacheable = false;
        if (sha != null && !sha.isBlank()) {
            bytes = readStoredImage("diffs/" + executionId + "/images/" + sha);
            cacheable = bytes != null;
        }
        if (bytes == null && "new".equals(side)) {
            bytes = readLiveWorkspaceImage(execution, executionId, path);
        }
        if (bytes == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Image content not available for " + side + " revision");
        }
        MediaType mediaType = resolveImageMediaType(path, file.mimeType(), bytes);
        return new DiffImageResult(bytes, mediaType, cacheable);
    }

    private byte[] readStoredImage(String blobPath) {
        InputStream stream = blobStorageService.getObject(blobPath);
        if (stream == null) {
            return null;
        }
        try (stream) {
            byte[] bytes = stream.readNBytes((int) MAX_IMAGE_BYTES + 1);
            if (bytes.length > MAX_IMAGE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Stored image exceeds maximum size");
            }
            return bytes;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to read stored image", e);
        }
    }

    private byte[] readLiveWorkspaceImage(SandboxExecution execution, UUID executionId, String path) {
        ExecutionEnvironment env = execution.getEnvironment();
        if (env == null || env.getStatus() != EnvironmentStatus.CONNECTED) {
            return null;
        }
        try {
            EnvironmentConnectorResult.ReadFileBytes result = environmentRpcClient.request(
                    env.getId(),
                    new EnvironmentRpcPayload.ReadFileBytes(path, MAX_IMAGE_BYTES, executionId.toString(), false),
                    SLICE_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
            if (result == null) {
                return null;
            }
            byte[] bytes = Base64.getDecoder().decode(result.data());
            if (bytes.length > MAX_IMAGE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Live image exceeds maximum size");
            }
            return bytes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Image request interrupted", e);
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Timed out fetching image from sandbox", e);
        } catch (EnvironmentRpcClient.EnvironmentRpcException e) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "Failed to read image from sandbox: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Sandbox returned invalid image data", e);
        }
    }

    private static boolean isImagePath(String path) {
        String lower = path.toLowerCase();
        int dot = lower.lastIndexOf('.');
        return dot >= 0 && IMAGE_MIME_TYPES.containsKey(lower.substring(dot));
    }

    private static MediaType resolveImageMediaType(String path, String manifestMimeType, byte[] bytes) {
        String lower = path.toLowerCase();
        int dot = lower.lastIndexOf('.');
        if (dot >= 0) {
            String mime = IMAGE_MIME_TYPES.get(lower.substring(dot));
            if (mime != null) {
                return MediaType.parseMediaType(mime);
            }
        }
        if (manifestMimeType != null && !manifestMimeType.isBlank() && manifestMimeType.startsWith("image/")) {
            try {
                return MediaType.parseMediaType(manifestMimeType);
            } catch (InvalidMediaTypeException ignored) {
                // Fall through to content probing when the manifest declares a malformed type.
            }
        }
        String probed = probeImageMediaType(bytes);
        return probed != null ? MediaType.parseMediaType(probed) : MediaType.APPLICATION_OCTET_STREAM;
    }

    private static String probeImageMediaType(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return null;
        }
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "image/png";
        }
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "image/gif";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R'
                && bytes[1] == 'I'
                && bytes[2] == 'F'
                && bytes[3] == 'F'
                && bytes[8] == 'W'
                && bytes[9] == 'E'
                && bytes[10] == 'B'
                && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes[0] == 'B' && bytes[1] == 'M') {
            return "image/bmp";
        }
        if (bytes[0] == 0 && bytes[1] == 0 && (bytes[2] == 1 || bytes[2] == 2) && bytes[3] == 0) {
            return "image/x-icon";
        }
        String head = new String(bytes, 0, Math.min(bytes.length, 256), StandardCharsets.UTF_8)
                .trim()
                .toLowerCase();
        if (head.startsWith("<svg") || (head.startsWith("<?xml") && head.contains("<svg"))) {
            return "image/svg+xml";
        }
        if (bytes.length >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            String brand = new String(bytes, 8, 4, StandardCharsets.US_ASCII);
            if ("avif".equals(brand) || "avis".equals(brand)) {
                return "image/avif";
            }
        }
        return null;
    }

    private static Map<String, String> imageMimeTypes() {
        Map<String, String> types = new LinkedHashMap<>();
        types.put(".png", "image/png");
        types.put(".apng", "image/apng");
        types.put(".jpg", "image/jpeg");
        types.put(".jpeg", "image/jpeg");
        types.put(".jpe", "image/jpeg");
        types.put(".webp", "image/webp");
        types.put(".svg", "image/svg+xml");
        types.put(".gif", "image/gif");
        types.put(".avif", "image/avif");
        types.put(".ico", "image/x-icon");
        types.put(".cur", "image/x-icon");
        types.put(".bmp", "image/bmp");
        return Map.copyOf(types);
    }

    @Transactional(readOnly = true)
    public String exportPatch(UUID userId, UUID chatId, UUID executionId) {
        SandboxExecution execution = validateAndGetExecution(userId, chatId, executionId);
        touchIfConnected(execution);
        StringBuilder fullPatch = new StringBuilder();
        for (EnvironmentConnectorResult.GitDiffManifestFile file : manifestFiles(executionId)) {
            fullPatch.append(readSection(executionId, file));
        }
        return fullPatch.toString();
    }

    private void touchIfConnected(SandboxExecution execution) {
        ExecutionEnvironment env = execution.getEnvironment();
        if (env == null || env.getStatus() != EnvironmentStatus.CONNECTED) {
            return;
        }
        try {
            executionEnvironmentService.touchActiveEnvironment(env.getId());
        } catch (Exception e) {
            // Best-effort: a failed liveness stamp must never fail the read it accompanies.
            logger.warn("Failed to record user activity on environment {}: {}", env.getId(), e.getMessage());
        }
    }

    private DiffSummaryDto getDiffSummaryFromSnapshot(UUID executionId) {
        return diffSnapshotRepository
                .findByExecutionId(executionId)
                .map(snapshot -> new DiffSummaryDto(
                        snapshot.getBaseCommit() != null ? snapshot.getBaseCommit() : "",
                        snapshot.getHeadCommit() != null ? snapshot.getHeadCommit() : "",
                        snapshot.getTotalAdditions(),
                        snapshot.getTotalDeletions(),
                        readManifest(snapshot).stream()
                                .map(f -> new DiffSummaryDto.DiffSummaryFileDto(
                                        f.path(),
                                        f.status(),
                                        f.additions(),
                                        f.deletions(),
                                        f.isCollapsedByDefault(),
                                        f.isImage(),
                                        f.mimeType(),
                                        f.oldImageSha(),
                                        f.newImageSha()))
                                .toList()))
                .orElse(new DiffSummaryDto("", "", 0, 0, List.of()));
    }

    private DiffFileDto getFileDiffFromSnapshot(UUID executionId, String path) {
        return manifestFiles(executionId).stream()
                .filter(file -> file.path().equals(path))
                .findFirst()
                .map(file -> new DiffFileDto(
                        path,
                        readSection(executionId, file),
                        file.additions(),
                        file.deletions(),
                        file.additions() + file.deletions()))
                .orElse(new DiffFileDto(path, "", 0, 0, 0));
    }

    private List<EnvironmentConnectorResult.GitDiffManifestFile> manifestFiles(UUID executionId) {
        return diffSnapshotRepository
                .findByExecutionId(executionId)
                .map(this::readManifest)
                .orElse(List.of());
    }

    /** The snapshot's JSON column is the committed manifest; a malformed value is a server fault. */
    private List<EnvironmentConnectorResult.GitDiffManifestFile> readManifest(ExecutionDiffSnapshot snapshot) {
        try {
            return objectMapper.readValue(
                    snapshot.getSummaryJson(),
                    new TypeReference<List<EnvironmentConnectorResult.GitDiffManifestFile>>() {});
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Stored diff manifest is unreadable", e);
        }
    }

    private String readSection(UUID executionId, EnvironmentConnectorResult.GitDiffManifestFile file) {
        byte[] bytes = blobStorageService.getObjectBytes("diffs/" + executionId + "/" + file.sha());
        if (bytes == null) {
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "Stored diff section is missing: " + file.path());
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private SandboxExecution validateAndGetExecution(UUID userId, UUID chatId, UUID executionId) {
        ChatEntity chat = chatRepository
                .findById(chatId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Chat not found"));

        if (!chat.getUser().getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied to chat");
        }

        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));

        if (!execution.getChat().getId().equals(chatId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Execution does not belong to chat");
        }

        return execution;
    }
}
