package com.kratisai.controlplane.git.provider;

import java.time.Instant;
import java.util.List;

/**
 * One normalized entry in a pull request's activity feed, regardless of whether it originated as a
 * review thread, a top-level discussion comment, a review, a CI check run, or a commit status.
 */
public record PullRequestActivityItem(
        String id,
        String author,
        Instant updatedAt,
        Instant createdAt,
        State state,
        String title,
        String url,
        String path,
        Integer line,
        boolean outdated,
        ReplyTarget replyTarget,
        int replyCount,
        int bodyLength,
        String preview,
        String body,
        List<Reply> replies,
        List<Annotation> annotations) {

    public PullRequestActivityItem {
        replies = replies == null ? List.of() : List.copyOf(replies);
        annotations = annotations == null ? List.of() : List.copyOf(annotations);
    }

    public boolean isFailedCheck() {
        return state == State.FAILURE && id.startsWith("check:");
    }

    /** Reply routing for the agent's reply action. Null for items that cannot be replied to. */
    public record ReplyTarget(String threadId, String commentId, boolean general) {}

    /** One reply inside a discussion thread. */
    public record Reply(String author, Instant createdAt, String body) {}

    /** A finding attached to a CI check. */
    public record Annotation(String level, String path, Integer line, String title, String message) {}

    /**
     * Provider-normalized item state. SUCCESS/FAILURE/PENDING/SKIPPED describe the execution
     * outcome of a CI check or commit status; SUCCESS means the job completed successfully, not that
     * its subject (e.g. a code review) was approved. RESOLVED describes a discussion thread.
     */
    public enum State {
        SUCCESS,
        FAILURE,
        PENDING,
        SKIPPED,
        RESOLVED
    }
}
