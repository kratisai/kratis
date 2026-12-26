package com.kratisai.controlplane.git.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.kratisai.controlplane.model.PrChecksState;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;

/** Shared helpers for {@link PullRequestActivityItem} lists. */
public final class PullRequestActivity {

    public static final int PREVIEW_CHARS = 600;

    private PullRequestActivity() {}

    /** Orders the feed by most recently updated first, breaking ties by id for stable pages. */
    public static List<PullRequestActivityItem> sorted(List<PullRequestActivityItem> items) {
        return items.stream()
                .sorted(Comparator.comparing(PullRequestActivity::sortKey, Comparator.reverseOrder())
                        .thenComparing(PullRequestActivityItem::id))
                .toList();
    }

    private static Instant sortKey(PullRequestActivityItem item) {
        if (item.updatedAt() != null) {
            return item.updatedAt();
        }
        return item.createdAt() != null ? item.createdAt() : Instant.EPOCH;
    }

    /**
     * Aggregates CI-relevant check states into a gate state. Threads (RESOLVED) and skipped checks
     * are ignored; SUCCESS/FAILURE are job-execution outcomes. This is the aggregate "checks" state,
     * not a review verdict.
     */
    public static PrChecksState checksState(List<PullRequestActivityItem> items) {
        boolean anyPending = false;
        boolean anyFailed = false;
        boolean anyPassed = false;
        for (PullRequestActivityItem item : items) {
            if (item.state() == null) {
                continue;
            }
            switch (item.state()) {
                case PENDING -> anyPending = true;
                case FAILURE -> anyFailed = true;
                case SUCCESS -> anyPassed = true;
                case RESOLVED -> {}
            }
        }
        if (anyPending) {
            return PrChecksState.PENDING;
        }
        if (anyFailed) {
            return PrChecksState.FAILED;
        }
        return anyPassed ? PrChecksState.PASSED : PrChecksState.NONE;
    }

    /**
     * Returns unresolved, non-outdated, replyable review threads from the activity feed. Check runs,
     * commit statuses, resolved threads, and top-level discussion/bot comments are excluded.
     */
    public static List<PullRequestActivityItem> actionableThreads(List<PullRequestActivityItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        return items.stream()
                .filter(item -> item.state() == null
                        && !item.outdated()
                        && item.replyTarget() != null
                        && item.id() != null
                        && item.id().startsWith("thread:"))
                .toList();
    }

    public static String previewOf(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= PREVIEW_CHARS ? body : body.substring(0, PREVIEW_CHARS) + "…";
    }

    public static PullRequestActivityItem item(
            String id,
            String author,
            Instant created,
            Instant updated,
            PullRequestActivityItem.State state,
            String title,
            String url,
            String path,
            Integer line,
            boolean outdated,
            PullRequestActivityItem.ReplyTarget replyTarget,
            int replyCount,
            String body,
            List<PullRequestActivityItem.Reply> replies,
            List<PullRequestActivityItem.Annotation> annotations) {
        String safeBody = body == null ? "" : body;
        return new PullRequestActivityItem(
                id,
                author,
                updated != null ? updated : created,
                created,
                state,
                title,
                url,
                path,
                line,
                outdated,
                replyTarget,
                replyCount,
                safeBody.length(),
                previewOf(safeBody),
                safeBody,
                replies,
                annotations);
    }

    public static Instant firstNonNull(Instant a, Instant b, Instant c) {
        if (a != null) {
            return a;
        }
        return b != null ? b : c;
    }

    public static Instant parseInstant(JsonNode node, String field) {
        String value = node.path(field).asText("");
        return value.isBlank() ? null : OffsetDateTime.parse(value).toInstant();
    }
}
