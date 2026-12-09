package com.kratisai.controlplane.git.provider;

import java.util.Objects;

/**
 * Reply target for {@link RepoProvider#replyToPullRequestComment}. Exactly one of
 * {@code threadId}, {@code commentId} or {@code generalComment} selects the target.
 */
public record PostPullRequestReplyCommand(
        long prNumber, String threadId, String commentId, boolean generalComment, String body) {

    public PostPullRequestReplyCommand {
        Objects.requireNonNull(body, "body is required");
        if (body.isBlank()) {
            throw new IllegalArgumentException("reply body must not be blank");
        }
        int targets = (threadId != null && !threadId.isBlank() ? 1 : 0)
                + (commentId != null && !commentId.isBlank() ? 1 : 0)
                + (generalComment ? 1 : 0);
        if (targets != 1) {
            throw new IllegalArgumentException("exactly one reply target is required");
        }
    }
}
