package com.kratisai.controlplane.git.provider;

import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.model.RepoCredential;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * Provider-specific content and repository-listing access, dispatched by {@link RepositoryType}.
 *
 * <p>Implementations receive an already-resolved {@link GitAuthMaterial} and must stay free of
 * credential-resolution logic. SSH-key and {@code GENERIC} repositories are served by
 * {@link GitProtocolRepoProvider}.
 */
public interface RepoProvider {
    RepositoryType supportedType();

    String readFile(Repository repo, GitAuthMaterial auth, String path, String branch);

    List<RemoteRepositoryDto> listRepositories(RepoCredential credential, GitAuthMaterial auth);

    default boolean supportsPullRequests() {
        return true;
    }

    PullRequestResultDto createPullRequest(Repository repo, GitAuthMaterial auth, CreatePullRequestCommand command);

    default PullRequestSnapshot getPullRequest(Repository repo, GitAuthMaterial auth, long number) {
        throw new UnsupportedOperationException("Pull request status is not supported for " + supportedType());
    }

    default Optional<PullRequestSnapshot> findOpenPullRequestForHead(
            Repository repo, GitAuthMaterial auth, String headBranch) {
        throw new UnsupportedOperationException("Finding open pull requests is not supported for " + supportedType());
    }

    /**
     * Activity feed for the pull request: review threads, discussion comments, reviews, CI checks
     * and commit statuses, as one normalized list. Providers return items in any order; callers
     * sort by {@code updatedAt}. Bodies are included; callers page and truncate for transport.
     *
     * @param checksOnly optimization for CI polling: providers may skip discussion endpoints and
     *     return checks/statuses only. The result must still be a valid subset of the full feed.
     */
    default List<PullRequestActivityItem> listPullRequestActivity(
            Repository repo, GitAuthMaterial auth, long prNumber, String headSha, boolean checksOnly) {
        throw new UnsupportedOperationException("Pull request activity is not supported for " + supportedType());
    }

    /** Location falls back to {@link #listPullRequestActivity}. */
    default PullRequestActivityItem getPullRequestActivityItem(
            Repository repo, GitAuthMaterial auth, long prNumber, String headSha, String itemId) {
        return listPullRequestActivity(repo, auth, prNumber, headSha, false).stream()
                .filter(item -> item.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new ProviderUnavailableException("Pull request activity item not found: " + itemId));
    }

    /** Streams a failed check's full log from the host */
    default InputStream openPullRequestLogStream(
            Repository repo, GitAuthMaterial auth, long prNumber, String headSha, String itemId) {
        return null;
    }

    /** Post a reply to a review thread/comment or a general pull request comment. */
    default PullRequestReplyResult replyToPullRequestComment(
            Repository repo, GitAuthMaterial auth, PostPullRequestReplyCommand command) {
        throw new UnsupportedOperationException(
                "Replying to pull request comments is not supported for " + supportedType());
    }

    /** Repository creation is a host API operation, so SSH/GENERIC transports cannot support it. */
    default boolean supportsRepositoryCreation() {
        return false;
    }

    /**
     * Creates a remote repository for a new-repo execution, or reuses an existing empty one.
     * Implementations must fail when the name already has commits, so a retry cannot push onto
     * unrelated history.
     */
    default RemoteRepositoryDto createRepository(
            RepoCredential credential, GitAuthMaterial auth, CreateRepositoryCommand command) {
        throw new UnsupportedOperationException(
                "Repository creation is not supported for " + supportedType() + " repositories");
    }
}
