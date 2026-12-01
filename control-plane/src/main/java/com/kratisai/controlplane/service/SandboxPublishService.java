package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityDetail.ActivityAttachment;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.AttachmentKind;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.AttachmentResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.PreviewResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload.Attachment;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload.Preview;
import com.kratisai.controlplane.config.SandboxProperties;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.event.SandboxExecutionActivityEvent;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes sandbox results to the user.
 *
 * <p>Two publication kinds ride the existing environment WebSocket as {@code env.preview} and {@code
 * env.attachment} requests. The control plane owns the address translation: the sidecar reports a
 * sandbox-local port or a file, and this service computes a control-plane-origin URL the user can
 * open, records it in the task activity log, and broadcasts it to the web client.
 *
 * <ul>
 *   <li>Preview: the user-facing URL is the control plane's own {@code /preview/<envId>/<port>}
 *       path; the control plane proxies it to the sandbox-local port. The sandbox address never
 *       reaches the user.
 *   <li>Attachment: the file bytes are stored in blob storage under an unguessable id and served
 *       inline; the activity log carries the metadata the web UI renders as an expandable
 *       thumbnail.
 * </ul>
 */
@Service
public class SandboxPublishService {

    private static final Logger logger = LoggerFactory.getLogger(SandboxPublishService.class);

    /** Decoded attachment size cap, matching the sidecar's outbound guard (6 MB decodes to ~8 MB base64). */
    public static final long MAX_ATTACHMENT_BYTES = 6L * 1024 * 1024;

    private static final List<String> IMAGE_CONTENT_TYPES =
            List.of("image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif", "image/svg+xml");
    private static final String MARKDOWN_CONTENT_TYPE = "text/markdown";

    private static final Pattern ATTACHMENT_ID_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    /**
     * How a published app expects its URL to reach it. A base-aware app (Vite/Next/etc. built with
     * the preview path as its base) expects the {@code /preview/<env>/<port>} prefix intact; a
     * root-mounted app expects the prefix stripped. The proxy detects the mode from the first
     * served HTML document and caches it per environment/port.
     */
    public enum PreviewPathMode {
        UNKNOWN,
        STRIPPED,
        PREFIXED
    }

    /** A preview's cached path mode and the publication generation it belongs to. */
    public record PreviewSnapshot(PreviewPathMode mode, long generation) {}

    /** Detected modes are a cache; sweep them well after any preview is likely to still be open. */
    private static final Duration PREVIEW_MODE_TTL = Duration.ofHours(12);

    private record PreviewKey(UUID environmentId, int port) {}

    private record PreviewEntry(PreviewPathMode mode, long generation, Instant recordedAt) {
        boolean expired(Instant now) {
            return recordedAt.plus(PREVIEW_MODE_TTL).isBefore(now);
        }
    }

    // Per-instance: Kratis runs one control-plane node (docs/internal/GAPS.md), like the other
    // WebSocket/session registries. Horizontal scaling would need shared state for all of them.
    private final ConcurrentMap<PreviewKey, PreviewEntry> previewStates = new ConcurrentHashMap<>();

    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final BlobStorageService blobStorageService;
    private final SandboxPreviewReachability reachability;
    private final ApplicationEventPublisher eventPublisher;
    private final ExecutionEnvironmentRepository environmentRepository;
    private final Duration previewIdleTimeout;

    public SandboxPublishService(
            ExecutionActivityPersistenceService activityPersistenceService,
            BlobStorageService blobStorageService,
            SandboxPreviewReachability reachability,
            ApplicationEventPublisher eventPublisher,
            ExecutionEnvironmentRepository environmentRepository,
            SandboxProperties sandboxProperties) {
        this.activityPersistenceService = activityPersistenceService;
        this.blobStorageService = blobStorageService;
        this.reachability = reachability;
        this.eventPublisher = eventPublisher;
        this.environmentRepository = environmentRepository;
        this.previewIdleTimeout = sandboxProperties.getLifecycle().getPreviewIdleTimeout();
    }

    /**
     * Publish a sandbox application preview.
     *
     * @param execution the execution the sidecar attributes the preview to (already authorized
     *     against the session's environment by the handler)
     * @param params the preview request from the sidecar
     * @return the control-plane-origin URL the user opens
     */
    @Transactional
    public PreviewResult publishPreview(SandboxExecution execution, Preview params) {
        UUID environmentId = execution.getEnvironment().getId();
        UUID teamId = execution.getChat().getTeam().getId();

        // A republish can point the same port at a rebuilt app with a different base mode. Bump
        // the generation so a detection already in flight cannot re-plant the old mode.
        invalidatePreviewState(environmentId, params.port());

        Instant now = Instant.now();
        Instant activeUntil = now.plus(previewIdleTimeout);
        String previewUrl = previewUrl(environmentId, params.port(), params.path());
        ActivityDetail detail = ActivityDetail.forPreview(previewUrl, params.label(), activeUntil);
        if (environmentRepository.recordPreviewPublication(environmentId, now, activeUntil) == 0) {
            throw new IllegalStateException("Preview can only be published for a connected environment");
        }

        SandboxExecutionActivity row = activityPersistenceService.recordActivity(
                execution.getId(),
                ActivityType.PREVIEW,
                describePreview(params),
                "preview:" + params.port(),
                ActivityStatus.COMPLETED,
                detail);
        publishActivity(teamId, row);

        logger.info(
                "Published preview for environment {} execution {}: {} -> {}",
                environmentId,
                execution.getId(),
                params.label(),
                previewUrl);
        return new PreviewResult(previewUrl);
    }

    /**
     * Publish an image or markdown attachment.
     *
     * @param execution the execution the sidecar attributes the attachment to (already authorized
     *     against the session's environment by the handler)
     * @param params the attachment request from the sidecar
     * @return the attachment id and its inline view URL
     */
    @Transactional
    public AttachmentResult publishAttachment(SandboxExecution execution, Attachment params) {
        UUID environmentId = execution.getEnvironment().getId();
        UUID teamId = execution.getChat().getTeam().getId();

        byte[] content = decodeContent(params.contentBase64());
        validateAttachment(params.kind(), params.contentType(), content.length);
        validateAttachmentId(params.attachmentId());

        String blobPath = "attachments/" + environmentId + "/" + params.attachmentId();
        blobStorageService.putObject(blobPath, content, params.contentType());
        blobStorageService.putText(blobPath + ".content-type", params.contentType());
        String viewUrl = attachmentViewUrl(environmentId, params.attachmentId());

        ActivityAttachment attachment = new ActivityAttachment(
                params.attachmentId(), params.kind(), params.title(), params.contentType(), viewUrl);
        ActivityDetail detail = ActivityDetail.forAttachment(attachment);

        SandboxExecutionActivity row = activityPersistenceService.recordActivity(
                execution.getId(),
                ActivityType.ATTACHMENT,
                describeAttachment(params),
                "attachment:" + params.attachmentId(),
                ActivityStatus.COMPLETED,
                detail);
        publishActivity(teamId, row);

        logger.info(
                "Published attachment {} ({} bytes, {}) for environment {} execution {}",
                params.attachmentId(),
                content.length,
                params.contentType(),
                environmentId,
                execution.getId());
        return new AttachmentResult(params.attachmentId(), viewUrl);
    }

    /**
     * The path mode detected for a live preview and the generation it was detected for, or {@link
     * PreviewPathMode#UNKNOWN} when the proxy has not served a document for it yet.
     */
    public PreviewSnapshot previewSnapshot(UUID environmentId, int port) {
        PreviewKey key = new PreviewKey(environmentId, port);
        Instant now = Instant.now();
        PreviewEntry entry = previewStates.computeIfPresent(
                key,
                (ignored, current) -> current.expired(now)
                        ? new PreviewEntry(PreviewPathMode.UNKNOWN, current.generation(), now)
                        : current);
        return entry == null
                ? new PreviewSnapshot(PreviewPathMode.UNKNOWN, 0L)
                : new PreviewSnapshot(entry.mode(), entry.generation());
    }

    /**
     * Remember the path mode the preview proxy detected. A republish between the snapshot and this
     * write bumps the generation, in which case the stale detection is discarded.
     */
    public void recordPreviewPathMode(UUID environmentId, int port, long expectedGeneration, PreviewPathMode mode) {
        PreviewKey key = new PreviewKey(environmentId, port);
        previewStates.compute(key, (ignored, current) -> {
            long generation = current == null ? 0L : current.generation();
            if (generation != expectedGeneration) {
                return current;
            }
            return new PreviewEntry(mode, generation, Instant.now());
        });
    }

    /** Invalidate a preview's detected mode when the same port is republished. */
    void invalidatePreviewState(UUID environmentId, int port) {
        PreviewKey key = new PreviewKey(environmentId, port);
        previewStates.compute(
                key,
                (ignored, current) -> new PreviewEntry(
                        PreviewPathMode.UNKNOWN, current == null ? 1L : current.generation() + 1, Instant.now()));
    }

    @Scheduled(fixedDelayString = "${kratis.preview.mode-sweep-interval:300000}")
    void evictExpiredPreviewModes() {
        evictExpiredPreviewModes(Instant.now());
    }

    void evictExpiredPreviewModes(Instant now) {
        previewStates.entrySet().removeIf(entry -> entry.getValue().expired(now));
    }

    public Optional<String> previewUpstream(UUID environmentId, int port) {
        try {
            return Optional.of(reachability.resolveUpstream(environmentId, port));
        } catch (SandboxPreviewReachability.PreviewUnreachableException e) {
            logger.warn(
                    "Preview upstream unreachable for environment {} port {}: {}", environmentId, port, e.getMessage());
            return Optional.empty();
        }
    }

    /** The control-plane-origin preview URL. Kept relative so the web UI opens it on its own origin. */
    String previewUrl(UUID environmentId, int port, String path) {
        String suffix = (path == null || path.isBlank()) ? "" : normalizePath(path);
        return "/preview/" + environmentId + "/" + port + suffix;
    }

    /** The public inline view URL for a stored attachment. */
    String attachmentViewUrl(UUID environmentId, String attachmentId) {
        return "/attachments/" + environmentId + "/" + attachmentId;
    }

    /** A stored attachment's bytes and stored content type, or null when the blob is absent. */
    public record AttachmentContent(byte[] bytes, String contentType) {}

    /**
     * Load a stored attachment for the public inline view. The URL is a capability: it embeds the
     * unguessable environment id and attachment id, so the endpoint can be permitAll for {@code <img
     * src>} while remaining unlinkable.
     */
    public AttachmentContent loadAttachment(UUID environmentId, String attachmentId) {
        if (!isValidAttachmentId(attachmentId)) {
            return null;
        }
        String blobPath = "attachments/" + environmentId + "/" + attachmentId;
        byte[] bytes = blobStorageService.getObjectBytes(blobPath);
        if (bytes == null) {
            return null;
        }
        byte[] typeBytes = blobStorageService.getObjectBytes(blobPath + ".content-type");
        String contentType = typeBytes != null
                ? new String(typeBytes, java.nio.charset.StandardCharsets.UTF_8).strip()
                : "application/octet-stream";
        return new AttachmentContent(bytes, contentType);
    }

    private String describePreview(Preview params) {
        String base = "Published preview '" + params.label() + "' on sandbox port " + params.port();
        return params.description() == null || params.description().isBlank()
                ? base
                : base + " — " + params.description();
    }

    private String describeAttachment(Attachment params) {
        return "Published " + params.kind().getValue() + " attachment '" + params.title() + "'";
    }

    private String normalizePath(String path) {
        String trimmed = path.strip();
        if (!trimmed.startsWith("/")) {
            trimmed = "/" + trimmed;
        }
        return trimmed;
    }

    private byte[] decodeContent(String contentBase64) {
        try {
            return Base64.getDecoder().decode(contentBase64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("contentBase64 is not valid base64");
        }
    }

    private void validateAttachment(AttachmentKind kind, String contentType, int length) {
        if (length > MAX_ATTACHMENT_BYTES) {
            throw new IllegalArgumentException("Attachment exceeds the " + MAX_ATTACHMENT_BYTES + " byte cap");
        }
        if (kind == AttachmentKind.IMAGE) {
            if (!IMAGE_CONTENT_TYPES.contains(contentType.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Unsupported image content type: " + contentType);
            }
        } else if (kind == AttachmentKind.MARKDOWN) {
            if (!MARKDOWN_CONTENT_TYPE.equals(contentType.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Unsupported markdown content type: " + contentType);
            }
        } else {
            throw new IllegalArgumentException("Unsupported attachment kind: " + kind);
        }
    }

    private boolean isValidAttachmentId(String attachmentId) {
        return attachmentId != null
                && !attachmentId.isEmpty()
                && !".".equals(attachmentId)
                && !"..".equals(attachmentId)
                && ATTACHMENT_ID_PATTERN.matcher(attachmentId).matches();
    }

    private void validateAttachmentId(String attachmentId) {
        if (!isValidAttachmentId(attachmentId)) {
            throw new IllegalArgumentException(
                    "Invalid attachmentId: must start with a letter or digit and contain only [A-Za-z0-9._-] (max 128)");
        }
    }

    private void publishActivity(UUID teamId, SandboxExecutionActivity row) {
        eventPublisher.publishEvent(new SandboxExecutionActivityEvent(
                teamId,
                row.getExecutionId(),
                row.getActivityType(),
                row.getDescription(),
                row.getActionId(),
                row.getStatus(),
                activityPersistenceService.detailOf(row),
                row.getCreatedAt()));
    }
}
