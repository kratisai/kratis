package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResultType;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PullRequestActivity;
import com.kratisai.controlplane.git.provider.PullRequestActivityItem;
import com.kratisai.controlplane.git.provider.PullRequestSnapshot;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Proxies pull request inspection for a sandboxed agent. Credentials are resolved in the control
 * plane and never enter the sandbox. The activity feed is a single provider-agnostic list ordered by
 * {@code updatedAt} (most recent first) and paginated; bodies travel only on the detail call, so a
 * large review or CI run cannot exhaust the agent's context. Execution state is loaded in a short
 * read-only transaction; provider calls run after that transaction closes.
 */
@Service
public class PullRequestAgentService {

    static final String CI_LOG_PATH = "/ci-logs";

    static final int DEFAULT_PAGE_SIZE = 25;
    static final int MAX_PAGE_SIZE = 100;

    private final RepoProviderRegistry providerRegistry;
    private final GitCredentialResolver credentialResolver;
    private final SandboxExecutionRepository executionRepository;
    private final JwtService jwtService;
    private final TransactionTemplate readOnlyTemplate;

    public PullRequestAgentService(
            RepoProviderRegistry providerRegistry,
            GitCredentialResolver credentialResolver,
            SandboxExecutionRepository executionRepository,
            JwtService jwtService,
            PlatformTransactionManager transactionManager) {
        this.providerRegistry = Objects.requireNonNull(providerRegistry);
        this.credentialResolver = Objects.requireNonNull(credentialResolver);
        this.executionRepository = Objects.requireNonNull(executionRepository);
        this.jwtService = Objects.requireNonNull(jwtService);
        this.readOnlyTemplate = new TransactionTemplate(transactionManager);
        this.readOnlyTemplate.setReadOnly(true);
    }

    public EnvironmentResponsePayload.PrActivityResult listActivity(
            UUID executionId,
            Long requestedPrNumber,
            String cursor,
            Integer limit,
            boolean unresolvedOnly,
            boolean includeOutdated,
            boolean failedOnly) {
        PrInspectionContext context = loadContext(executionId);
        GitAuthMaterial auth = credentialResolver.resolve(context.repository());
        PullRequestSnapshot snapshot = requirePullRequest(context, auth, requestedPrNumber);
        List<PullRequestActivityItem> items = PullRequestActivity.sorted(context.provider()
                .listPullRequestActivity(context.repository(), auth, snapshot.number(), snapshot.headSha(), false));
        EnvironmentResponsePayload.ChecksOverallState checksState =
                toChecksOverallState(PullRequestActivity.checksState(items));
        List<PullRequestActivityItem> filtered = items.stream()
                .filter(item -> includeOutdated || !item.outdated())
                .filter(item -> !unresolvedOnly || item.state() != PullRequestActivityItem.State.RESOLVED)
                .filter(item -> !failedOnly || item.state() == PullRequestActivityItem.State.FAILURE)
                .toList();
        int pageSize = pageSize(limit);
        int offset = decodeCursor(cursor);
        int from = Math.min(offset, filtered.size());
        int to = Math.min(from + pageSize, filtered.size());
        List<EnvironmentResponsePayload.PrActivityItem> page = filtered.subList(from, to).stream()
                .map(PullRequestAgentService::toSummaryItem)
                .toList();
        String nextCursor = to < filtered.size() ? encodeCursor(to) : null;
        return new EnvironmentResponsePayload.PrActivityResult(
                EnvironmentResultType.ENV_PR_ACTIVITY,
                snapshot.number(),
                snapshot.state().name(),
                snapshot.url(),
                snapshot.headBranch(),
                snapshot.baseBranch(),
                snapshot.headSha(),
                checksState,
                filtered.size(),
                nextCursor,
                page);
    }

    public EnvironmentResponsePayload.PrActivityItemResult getActivityItem(
            UUID executionId, Long requestedPrNumber, String itemId, boolean includeLogs) {
        if (itemId == null || itemId.isBlank()) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("itemId is required"));
        }
        PrInspectionContext context = loadContext(executionId);
        GitAuthMaterial auth = credentialResolver.resolve(context.repository());
        PullRequestSnapshot snapshot = requirePullRequest(context, auth, requestedPrNumber);
        PullRequestActivityItem item = context.provider()
                .getPullRequestActivityItem(context.repository(), auth, snapshot.number(), snapshot.headSha(), itemId);
        if (item == null) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Activity item not found: " + itemId));
        }
        EnvironmentResponsePayload.LogDownload logDownload = includeLogs && item.isFailedCheck()
                ? new EnvironmentResponsePayload.LogDownload(
                        CI_LOG_PATH, jwtService.generateCiLogToken(executionId, snapshot.number(), itemId))
                : null;
        return new EnvironmentResponsePayload.PrActivityItemResult(
                EnvironmentResultType.ENV_PR_ACTIVITY_ITEM, snapshot.number(), toItemDto(item), logDownload);
    }

    /** Resolves a short-lived {@code ci_log} download back to the item's upstream byte stream. */
    public InputStream openCheckLogStream(UUID executionId, long prNumber, String itemId) {
        PrInspectionContext context = loadContext(executionId);
        GitAuthMaterial auth = credentialResolver.resolve(context.repository());
        PullRequestSnapshot snapshot = requirePullRequest(context, auth, prNumber);
        return context.provider()
                .openPullRequestLogStream(context.repository(), auth, snapshot.number(), snapshot.headSha(), itemId);
    }

    private static int pageSize(Integer limit) {
        if (limit == null) {
            return DEFAULT_PAGE_SIZE;
        }
        if (limit <= 0) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("limit must be a positive number"));
        }
        return Math.min(limit, MAX_PAGE_SIZE);
    }

    private static String encodeCursor(int offset) {
        return java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("o:" + offset).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            String decoded = new String(
                    java.util.Base64.getUrlDecoder().decode(cursor), java.nio.charset.StandardCharsets.UTF_8);
            if (!decoded.startsWith("o:")) {
                throw new IllegalArgumentException("unexpected cursor payload");
            }
            int offset = Integer.parseInt(decoded.substring(2));
            if (offset < 0) {
                throw new IllegalArgumentException("negative offset");
            }
            return offset;
        } catch (IllegalArgumentException e) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid pagination cursor"));
        }
    }

    private static EnvironmentResponsePayload.ChecksOverallState toChecksOverallState(
            com.kratisai.controlplane.model.PrChecksState state) {
        return switch (state) {
            case PASSED -> EnvironmentResponsePayload.ChecksOverallState.PASSED;
            case FAILED -> EnvironmentResponsePayload.ChecksOverallState.FAILED;
            case PENDING -> EnvironmentResponsePayload.ChecksOverallState.PENDING;
            case NONE -> EnvironmentResponsePayload.ChecksOverallState.NONE;
        };
    }

    private static EnvironmentResponsePayload.PrActivityItem toSummaryItem(PullRequestActivityItem item) {
        EnvironmentResponsePayload.PrActivityItem dto = toItemDto(item);
        return new EnvironmentResponsePayload.PrActivityItem(
                dto.id(),
                dto.author(),
                dto.updatedAt(),
                dto.createdAt(),
                dto.state(),
                dto.title(),
                dto.url(),
                dto.path(),
                dto.line(),
                dto.outdated(),
                dto.replyThreadId(),
                dto.replyCommentId(),
                dto.replyGeneral(),
                dto.replyCount(),
                dto.bodyLength(),
                dto.preview(),
                null,
                List.of(),
                List.of());
    }

    private static EnvironmentResponsePayload.PrActivityItem toItemDto(PullRequestActivityItem item) {
        EnvironmentResponsePayload.ActivityItemState state = item.state() == null
                ? null
                : EnvironmentResponsePayload.ActivityItemState.valueOf(
                        item.state().name());
        PullRequestActivityItem.ReplyTarget replyTarget = item.replyTarget();
        List<EnvironmentResponsePayload.PrActivityReply> replies = item.replies().stream()
                .map(reply -> new EnvironmentResponsePayload.PrActivityReply(
                        reply.author(), instant(reply.createdAt()), reply.body()))
                .toList();
        List<EnvironmentResponsePayload.PrActivityAnnotation> annotations = item.annotations().stream()
                .map(annotation -> new EnvironmentResponsePayload.PrActivityAnnotation(
                        annotation.level(),
                        annotation.path(),
                        annotation.line(),
                        annotation.title(),
                        annotation.message()))
                .toList();
        return new EnvironmentResponsePayload.PrActivityItem(
                item.id(),
                item.author(),
                instant(item.updatedAt()),
                instant(item.createdAt()),
                state,
                item.title(),
                item.url(),
                item.path(),
                item.line(),
                item.outdated(),
                replyTarget != null ? replyTarget.threadId() : null,
                replyTarget != null ? replyTarget.commentId() : null,
                replyTarget != null && replyTarget.general(),
                item.replyCount(),
                item.bodyLength(),
                item.preview(),
                item.body(),
                replies,
                annotations);
    }

    private PrInspectionContext loadContext(UUID executionId) {
        return readOnlyTemplate.execute(status -> {
            SandboxExecution execution = executionRepository
                    .findWithPullRequestGraphById(executionId)
                    .orElseThrow(() ->
                            new RpcErrorException(JsonRpcError.InvalidParams("Execution not found: " + executionId)));
            Repository repository = requireRepository(execution);
            RepoProvider provider = requireProvider(repository);
            ChangeSet latest = execution.getLatestPullRequestChangeSet();
            String headBranch = latest != null ? latest.getBranchName() : execution.getPublishedBranch();
            return new PrInspectionContext(
                    repository, provider, latest != null ? latest.getPrNumber() : null, headBranch);
        });
    }

    private PullRequestSnapshot requirePullRequest(
            PrInspectionContext context, GitAuthMaterial auth, Long requestedPrNumber) {
        if (requestedPrNumber != null) {
            PullRequestSnapshot snapshot =
                    context.provider().getPullRequest(context.repository(), auth, requestedPrNumber);
            if (snapshot == null) {
                throw new RpcErrorException(
                        JsonRpcError.InvalidParams("Pull request " + requestedPrNumber + " was not found"));
            }
            return snapshot;
        }
        if (context.latestPrNumber() != null) {
            PullRequestSnapshot snapshot =
                    context.provider().getPullRequest(context.repository(), auth, context.latestPrNumber());
            if (snapshot != null) {
                return snapshot;
            }
        }
        if (context.headBranch() == null || context.headBranch().isBlank()) {
            throw new RpcErrorException(
                    JsonRpcError.InvalidParams("Execution has no published pull request to inspect"));
        }
        Optional<PullRequestSnapshot> snapshot =
                context.provider().findOpenPullRequestForHead(context.repository(), auth, context.headBranch());
        return snapshot.orElseThrow(() ->
                new RpcErrorException(JsonRpcError.InvalidParams("No open pull request found for the execution")));
    }

    private static Repository requireRepository(SandboxExecution execution) {
        Repository repository = execution.getRepository();
        if (repository == null) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Execution has no repository to inspect"));
        }
        return repository;
    }

    private RepoProvider requireProvider(Repository repository) {
        RepoProvider provider = providerRegistry.getProvider(repository);
        if (!provider.supportsPullRequests()) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Pull request inspection is not supported for "
                    + repository.getRepositoryType() + " repositories"));
        }
        return provider;
    }

    private static String instant(Instant value) {
        return value != null ? value.toString() : null;
    }

    private record PrInspectionContext(
            Repository repository, RepoProvider provider, Long latestPrNumber, String headBranch) {}
}
