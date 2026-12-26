package com.kratisai.controlplane.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Typed {@link RestClient}-backed implementation of {@link GitHubGraphQlClient}. */
public class RestGitHubGraphQlClient implements GitHubGraphQlClient {

    private static final Logger logger = LoggerFactory.getLogger(RestGitHubGraphQlClient.class);
    private static final String REVIEW_THREADS_QUERY_PATH = "graphql/github-review-threads.graphql";

    private final RestClient restClient;
    private final String reviewThreadsQuery;

    public RestGitHubGraphQlClient(RestClient restClient) {
        this.restClient = Objects.requireNonNull(restClient, "restClient must not be null");
        this.reviewThreadsQuery = loadQuery(REVIEW_THREADS_QUERY_PATH);
    }

    @Override
    public ReviewThreadsPage getReviewThreads(
            String owner, String repo, int pullNumber, String after, String authorization) {
        ReviewThreadsResponse response =
                getGql(authorization, reviewThreadsQuery, new ReviewThreadsVariables(owner, repo, pullNumber, after));
        if (response == null) {
            return ReviewThreadsPage.empty();
        }
        if (response.hasErrors()) {
            logger.warn(
                    "GitHub GraphQL reviewThreads query returned errors for {}/{}#{}: {}",
                    owner,
                    repo,
                    pullNumber,
                    response.errors());
            return ReviewThreadsPage.empty();
        }
        if (response.data() == null) {
            logger.debug("GitHub GraphQL reviewThreads query returned null data for {}/{}#{}", owner, repo, pullNumber);
            return ReviewThreadsPage.empty();
        }
        RepositoryData repository = response.data().repository();
        if (repository == null || repository.pullRequest() == null) {
            return ReviewThreadsPage.empty();
        }
        ReviewThreadsConnection connection = repository.pullRequest().reviewThreads();
        if (connection == null) {
            return ReviewThreadsPage.empty();
        }
        List<ReviewThread> threads = connection.nodes() == null
                ? List.of()
                : connection.nodes().stream()
                        .map(node -> new ReviewThread(node.isResolved(), node.firstCommentDatabaseId()))
                        .toList();
        PageInfo pageInfo = connection.pageInfo();
        boolean hasNextPage = pageInfo != null && pageInfo.hasNextPage();
        String endCursor = pageInfo != null ? pageInfo.endCursor() : null;
        return new ReviewThreadsPage(threads, hasNextPage, endCursor);
    }

    private @Nullable ReviewThreadsResponse getGql(
            String authorization, String query, ReviewThreadsVariables variables) {
        return restClient
                .post()
                .uri("/graphql")
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new GraphQlRequest<>(query, variables))
                .retrieve()
                .body(ReviewThreadsResponse.class);
    }

    private static String loadQuery(String resourcePath) {
        ClassPathResource resource = new ClassPathResource(resourcePath);
        try (InputStream stream = resource.getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load GraphQL query resource: " + resourcePath, e);
        }
    }

    record GraphQlRequest<V>(String query, V variables) {}

    record ReviewThreadsVariables(String owner, String repo, int pullNumber, String after) {}

    record ReviewThreadsResponse(ReviewThreadsData data, List<GraphQlError> errors) {
        boolean hasErrors() {
            return errors != null && !errors.isEmpty();
        }
    }

    record GraphQlError(String message) {}

    record ReviewThreadsData(RepositoryData repository) {}

    record RepositoryData(PullRequestData pullRequest) {}

    record PullRequestData(ReviewThreadsConnection reviewThreads) {}

    record ReviewThreadsConnection(PageInfo pageInfo, List<ReviewThreadNode> nodes) {}

    record PageInfo(boolean hasNextPage, String endCursor) {}

    record ReviewThreadNode(boolean isResolved, CommentsConnection comments) {
        String firstCommentDatabaseId() {
            if (comments == null || comments.nodes() == null || comments.nodes().isEmpty()) {
                return null;
            }
            Long databaseId = comments.nodes().getFirst().databaseId();
            return databaseId != null ? databaseId.toString() : null;
        }
    }

    record CommentsConnection(List<CommentNode> nodes) {}

    record CommentNode(Long databaseId) {}
}
