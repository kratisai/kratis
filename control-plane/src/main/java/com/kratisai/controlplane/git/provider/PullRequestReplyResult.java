package com.kratisai.controlplane.git.provider;

import java.time.Instant;
import java.util.Objects;

/** Result of posting a pull request comment or thread reply upstream. */
public record PullRequestReplyResult(String commentId, String url, Instant createdAt) {

    public PullRequestReplyResult {
        Objects.requireNonNull(commentId, "commentId is required");
    }
}
