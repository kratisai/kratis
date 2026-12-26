package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffSectionsResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.DiffSectionsStatus;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.service.BlobStorageService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

@Component
public class EnvironmentDiffSectionsRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.DiffSections, EnvironmentResponsePayload> {

    private static final Logger logger = LoggerFactory.getLogger(EnvironmentDiffSectionsRpcHandler.class);

    private static final int MAX_IMAGE_SECTION_BYTES = 8 * 1024 * 1024;
    private static final int MAX_BASE64_IMAGE_CHARS = ((MAX_IMAGE_SECTION_BYTES + 2) / 3) * 4;
    private static final int MAX_TEXT_SECTION_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SECTION_PARTS = 32;

    private final EnvironmentExecutionGuard executionGuard;
    private final BlobStorageService blobStorageService;

    public EnvironmentDiffSectionsRpcHandler(
            EnvironmentExecutionGuard executionGuard, BlobStorageService blobStorageService) {
        this.executionGuard = executionGuard;
        this.blobStorageService = blobStorageService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.DiffSections.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.DiffSections> getPayloadType() {
        return EnvironmentRpcPayload.DiffSections.class;
    }

    @Override
    @Transactional
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.DiffSections params) {
        UUID execId = UUID.fromString(params.executionId());
        executionGuard.requireExecutionInEnvironment(sessionId, execId);

        Set<String> missing = new LinkedHashSet<>();

        for (EnvironmentConnectorResult.DiffSectionPart part : params.parts()) {
            String sha = part.sha();
            boolean base64 = isBase64Encoding(part.encoding());
            String finalBlobPath = blobPath(execId, sha, base64);
            if (part.partCount() < 1 || part.partCount() > MAX_SECTION_PARTS) {
                throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid diff section part count"));
            }
            if (part.partIndex() < 0 || part.partIndex() >= part.partCount()) {
                throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid diff section part index"));
            }
            if (part.partCount() == 1) {
                long encodedBytes = base64 ? part.data().length() : part.data().getBytes(StandardCharsets.UTF_8).length;
                rejectOversizedEncodedSection(base64, encodedBytes);
                if (blobStorageService.exists(finalBlobPath)) {
                    continue;
                }
                byte[] dataBytes = decodePartData(part.data(), base64);
                rejectOversizedSection(base64, dataBytes.length);
                String computedSha = computeSha256(dataBytes);
                if (!computedSha.equalsIgnoreCase(sha)) {
                    throw new RpcErrorException(JsonRpcError.InvalidParams("SHA mismatch for section " + sha));
                }
                blobStorageService.putObject(
                        finalBlobPath,
                        new ByteArrayInputStream(dataBytes),
                        dataBytes.length,
                        base64 ? "application/octet-stream" : "text/plain");
            } else {
                if (blobStorageService.exists(finalBlobPath)) {
                    continue;
                }
                handleMultipartPart(sha, finalBlobPath, base64, part, missing);
            }
        }

        return Flux.just(new DiffSectionsResult(DiffSectionsStatus.STORED, List.copyOf(missing)));
    }

    private void handleMultipartPart(
            String sha,
            String finalBlobPath,
            boolean base64,
            EnvironmentConnectorResult.DiffSectionPart part,
            Set<String> missing) {
        boolean keepParts = false;
        try {
            byte[] partBytes = part.data().getBytes(StandardCharsets.UTF_8);
            rejectOversizedEncodedSection(base64, partBytes.length);
            if (existingPartEncodedBytes(finalBlobPath, part.partCount(), part.partIndex(), base64) + partBytes.length
                    > maxEncodedSectionBytes(base64)) {
                throw sectionTooLarge(base64);
            }

            String partBlobPath = finalBlobPath + ".part" + part.partIndex();
            blobStorageService.putObject(
                    partBlobPath, new ByteArrayInputStream(partBytes), partBytes.length, "text/plain");

            if (!allPartsPresent(finalBlobPath, part.partCount())) {
                missing.add(sha);
                keepParts = true;
                return;
            }

            StringBuilder assembled = new StringBuilder();
            long encodedBytes = 0;
            for (int i = 0; i < part.partCount(); i++) {
                String pPath = finalBlobPath + ".part" + i;
                try (InputStream is = blobStorageService.getObject(pPath)) {
                    if (is == null) {
                        throw new IOException("Part not found");
                    }
                    String chunk = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    encodedBytes += chunk.getBytes(StandardCharsets.UTF_8).length;
                    rejectOversizedEncodedSection(base64, encodedBytes);
                    assembled.append(chunk);
                } catch (IOException e) {
                    throw new RuntimeException("Failed reading part " + pPath, e);
                }
            }
            byte[] assembledBytes = decodePartData(assembled.toString(), base64);
            rejectOversizedSection(base64, assembledBytes.length);
            String computedSha = computeSha256(assembledBytes);
            if (!computedSha.equalsIgnoreCase(sha)) {
                throw new RpcErrorException(JsonRpcError.InvalidParams("SHA mismatch for assembled section " + sha));
            }
            blobStorageService.putObject(
                    finalBlobPath,
                    new ByteArrayInputStream(assembledBytes),
                    assembledBytes.length,
                    base64 ? "application/octet-stream" : "text/plain");
        } finally {
            if (!keepParts) {
                deletePartBlobs(finalBlobPath, part.partCount());
            }
        }
    }

    private boolean allPartsPresent(String finalBlobPath, int partCount) {
        for (int i = 0; i < partCount; i++) {
            if (!blobStorageService.exists(finalBlobPath + ".part" + i)) {
                return false;
            }
        }
        return true;
    }

    private long existingPartEncodedBytes(String finalBlobPath, int partCount, int excludedPartIndex, boolean base64) {
        long total = 0;
        long limit = maxEncodedSectionBytes(base64);
        byte[] buffer = new byte[8192];
        for (int i = 0; i < partCount; i++) {
            if (i == excludedPartIndex) {
                continue;
            }
            String partPath = finalBlobPath + ".part" + i;
            if (!blobStorageService.exists(partPath)) {
                continue;
            }
            try (InputStream is = blobStorageService.getObject(partPath)) {
                if (is == null) {
                    throw new IOException("Part not found");
                }
                int read;
                while ((read = is.read(buffer)) != -1) {
                    total += read;
                    if (total > limit) {
                        return total;
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("Failed reading part " + partPath, e);
            }
        }
        return total;
    }

    private void deletePartBlobs(String finalBlobPath, int partCount) {
        for (int i = 0; i < partCount; i++) {
            String partPath = finalBlobPath + ".part" + i;
            try {
                blobStorageService.deleteObject(partPath);
            } catch (RuntimeException e) {
                logger.warn("Failed deleting diff section part {}", partPath, e);
            }
        }
    }

    private static String blobPath(UUID execId, String sha, boolean base64) {
        return "diffs/" + execId + (base64 ? "/images/" : "/") + sha;
    }

    private static boolean isBase64Encoding(String encoding) {
        if (encoding == null || encoding.isBlank()) {
            return false;
        }
        if (!"base64".equals(encoding)) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Unsupported section encoding: " + encoding));
        }
        return true;
    }

    private static long maxEncodedSectionBytes(boolean base64) {
        return base64 ? MAX_BASE64_IMAGE_CHARS : MAX_TEXT_SECTION_BYTES;
    }

    private static void rejectOversizedEncodedSection(boolean base64, long encodedBytes) {
        if (encodedBytes > maxEncodedSectionBytes(base64)) {
            throw sectionTooLarge(base64);
        }
    }

    private static void rejectOversizedSection(boolean base64, int decodedBytes) {
        long maxBytes = base64 ? MAX_IMAGE_SECTION_BYTES : MAX_TEXT_SECTION_BYTES;
        if (decodedBytes > maxBytes) {
            throw sectionTooLarge(base64);
        }
    }

    private static RpcErrorException sectionTooLarge(boolean base64) {
        return new RpcErrorException(JsonRpcError.InvalidParams((base64 ? "Image" : "Text") + " section exceeds "
                + (base64 ? MAX_IMAGE_SECTION_BYTES : MAX_TEXT_SECTION_BYTES) + " bytes"));
    }

    private static byte[] decodePartData(String data, boolean base64) {
        if (!base64) {
            return data.getBytes(StandardCharsets.UTF_8);
        }
        try {
            return Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid base64 section data"));
        }
    }

    private static String computeSha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
