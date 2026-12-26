package com.kratisai.controlplane.client;

import java.util.List;

/** Semantic client for GitHub GraphQL queries that are unavailable in the REST API. */
public interface GitHubGraphQlClient {

    ReviewThreadsPage getReviewThreads(String owner, String repo, int pullNumber, String after, String authorization);

    record ReviewThreadsPage(List<ReviewThread> threads, boolean hasNextPage, String endCursor) {
        public ReviewThreadsPage {
            threads = threads == null ? List.of() : List.copyOf(threads);
        }

        public static ReviewThreadsPage empty() {
            return new ReviewThreadsPage(List.of(), false, null);
        }
    }

    record ReviewThread(boolean isResolved, String rootCommentDatabaseId) {}
}
