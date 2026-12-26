package com.kratisai.controlplane.testsupport;

import com.kratisai.controlplane.client.GitHubApiClient;
import com.kratisai.controlplane.client.GitHubContentDto;
import com.kratisai.controlplane.client.GitHubGraphQlClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;

@TestConfiguration
public class FakeGitHubApiClientConfig {

    public static class FakeGitHubApiClient implements GitHubApiClient {

        private volatile boolean shouldThrow;
        private final AtomicInteger createPullRequestInvocations = new AtomicInteger();
        private final AtomicInteger createRepositoryInvocations = new AtomicInteger();
        private String mockInstallationLogin = "fake-org";
        private String mockAccessToken = "ghs_faketoken";
        private String mockRepositoriesJson =
                "{\"repositories\": [{\"name\": \"repo1\", \"clone_url\": \"https://github.com/fake/repo1.git\", \"default_branch\": \"main\"}]}";
        private String mockUserRepositoriesJson =
                "[{\"name\": \"user-repo1\", \"clone_url\": \"https://github.com/fake/user-repo1.git\", \"default_branch\": \"main\"}]";
        private String mockPullRequestResponse;
        private volatile boolean repositoryExists;
        private volatile boolean repositoryHasCommits;

        public void setShouldThrow(boolean throwError) {
            shouldThrow = throwError;
        }

        public void setPullRequestResponse(String pullRequestResponse) {
            mockPullRequestResponse = pullRequestResponse;
        }

        public int createPullRequestInvocations() {
            return createPullRequestInvocations.get();
        }

        public void reset() {
            shouldThrow = false;
            createPullRequestInvocations.set(0);
            createRepositoryInvocations.set(0);
            repositoryExists = false;
            repositoryHasCommits = false;
            mockInstallationLogin = "fake-org";
            mockAccessToken = "ghs_faketoken";
            mockRepositoriesJson =
                    "{\"repositories\": [{\"name\": \"repo1\", \"clone_url\": \"https://github.com/fake/repo1.git\", \"default_branch\": \"main\"}]}";
            mockUserRepositoriesJson =
                    "[{\"name\": \"user-repo1\", \"clone_url\": \"https://github.com/fake/user-repo1.git\", \"default_branch\": \"main\"}]";
            mockPullRequestResponse = null;
        }

        @Override
        public ResponseEntity<String> getInstallation(String installationId, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "{\"account\": {\"login\": \"" + mockInstallationLogin + "\", \"type\": \"Organization\"}}");
        }

        @Override
        public ResponseEntity<String> createInstallationAccessToken(String installationId, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"token\": \"" + mockAccessToken + "\"}");
        }

        @Override
        public ResponseEntity<String> getInstallationRepositories(int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(mockRepositoriesJson);
        }

        @Override
        public ResponseEntity<String> getUserRepositories(
                int perPage, int page, String sort, String affiliation, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(mockUserRepositoriesJson);
        }

        @Override
        public ResponseEntity<String> getAuthenticatedUser(String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"login\": \"fake-user\", \"type\": \"User\"}");
        }

        @Override
        public ResponseEntity<String> getRepository(String owner, String repo, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            if (!repositoryExists) {
                return ResponseEntity.status(404).body("{\"message\": \"Not Found\"}");
            }
            return ResponseEntity.ok("{\"name\": \"" + repo + "\", \"full_name\": \"" + owner + "/" + repo + "\","
                    + "\"clone_url\": \"https://github.com/" + owner + "/" + repo
                    + ".git\", \"default_branch\": \"main\"}");
        }

        @Override
        public ResponseEntity<String> getBranches(String owner, String repo, int perPage, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(repositoryHasCommits ? "[{\"name\": \"main\"}]" : "[]");
        }

        @Override
        public ResponseEntity<String> createUserRepository(java.util.Map<String, Object> body, String authorization) {
            return createRepositoryResponse("fake-user", body);
        }

        @Override
        public ResponseEntity<String> createOrgRepository(
                String org, java.util.Map<String, Object> body, String authorization) {
            return createRepositoryResponse(org, body);
        }

        private ResponseEntity<String> createRepositoryResponse(String owner, java.util.Map<String, Object> body) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            createRepositoryInvocations.incrementAndGet();
            return ResponseEntity.status(201)
                    .body("{\"name\": \"" + body.get("name") + "\", \"full_name\": \"" + owner + "/" + body.get("name")
                            + "\", \"clone_url\": \"https://github.com/" + owner + "/" + body.get("name")
                            + ".git\", \"default_branch\": \"main\"}");
        }

        @Override
        public GitHubContentDto getFileContents(
                String owner, String repo, String path, String ref, String authorization) {
            if (shouldThrow) {
                throw new IllegalStateException("Simulated GitHub API failure");
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            String body = "mock file content";
            String encoded = Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8));
            return new GitHubContentDto("file", "base64", body.length(), name, path, encoded, null);
        }

        @Override
        public ResponseEntity<String> getPullRequest(String owner, String repo, long pullNumber, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    Objects.requireNonNullElseGet(
                            mockPullRequestResponse,
                            () -> "{\"number\": " + pullNumber + ", \"html_url\": \"https://github.com/" + owner + "/"
                                    + repo
                                    + "/pull/" + pullNumber
                                    + "\", \"head\": {\"ref\": \"feat\", \"sha\": \"sha1\"}, \"base\": {\"ref\": \"main\"}, \"state\": \"open\"}"));
        }

        @Override
        public ResponseEntity<String> listPullRequests(
                String owner, String repo, String head, String state, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "[{\"number\": 42, \"html_url\": \"https://github.com/" + owner + "/" + repo
                            + "/pull/42\", \"head\": {\"ref\": \"feat\", \"sha\": \"sha1\"}, \"base\": {\"ref\": \"main\"}, \"state\": \"open\"}]");
        }

        @Override
        public ResponseEntity<String> listPullRequestReviewComments(
                String owner, String repo, long pullNumber, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("[{\"id\": 1001, \"user\": {\"login\": \"reviewer\"},"
                    + " \"body\": \"Please fix this\", \"path\": \"src/App.java\", \"line\": 12,"
                    + " \"position\": 1, \"commit_id\": \"sha1\", \"created_at\": \"2024-01-01T00:00:00Z\"}]");
        }

        @Override
        public ResponseEntity<String> listPullRequestReviews(
                String owner, String repo, long pullNumber, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("[]");
        }

        @Override
        public ResponseEntity<String> listIssueComments(
                String owner, String repo, long pullNumber, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("[{\"id\": 2001, \"user\": {\"login\": \"author\"},"
                    + " \"body\": \"Looks good overall\", \"created_at\": \"2024-01-01T00:00:00Z\"}]");
        }

        @Override
        public ResponseEntity<String> listCheckRuns(
                String owner, String repo, String ref, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"check_runs\": [{\"id\": 3001, \"name\": \"build\","
                    + " \"status\": \"completed\", \"conclusion\": \"failure\","
                    + " \"details_url\": \"https://ci.example/3001\", \"output\": {\"summary\": \"Failed\"}}]}");
        }

        @Override
        public ResponseEntity<String> getCheckRun(String owner, String repo, long checkRunId, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"id\":" + checkRunId
                    + ",\"name\":\"build\",\"status\":\"completed\",\"conclusion\":\"failure\","
                    + "\"details_url\":\"https://ci.example/3001\","
                    + "\"output\":{\"summary\":\"Failed\","
                    + "\"text\":\"error: boom\",\"annotations_count\":0}}");
        }

        @Override
        public ResponseEntity<String> listCheckRunAnnotations(
                String owner, String repo, long checkRunId, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("[]");
        }

        @Override
        public ResponseEntity<String> getCombinedStatus(
                String owner, String repo, String ref, int perPage, int page, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"statuses\": []}");
        }

        @Override
        public ResponseEntity<String> getActionsJobLogs(String owner, String repo, long jobId, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("Step 1\nerror: simulated actions log failure");
        }

        @Override
        public ResponseEntity<String> replyToReviewComment(
                String owner,
                String repo,
                long pullNumber,
                long commentId,
                java.util.Map<String, Object> body,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.status(201)
                    .body("{\"id\": 4001, \"html_url\": \"https://github.com/" + owner + "/" + repo
                            + "/pull/" + pullNumber + "#discussion_r4001\","
                            + " \"created_at\": \"2024-01-02T00:00:00Z\"}");
        }

        @Override
        public ResponseEntity<String> createIssueComment(
                String owner, String repo, long pullNumber, java.util.Map<String, Object> body, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.status(201)
                    .body("{\"id\": 4002, \"html_url\": \"https://github.com/" + owner + "/" + repo
                            + "/pull/" + pullNumber + "#issuecomment-4002\","
                            + " \"created_at\": \"2024-01-02T00:00:00Z\"}");
        }

        @Override
        public ResponseEntity<String> createPullRequest(
                String owner, String repo, java.util.Map<String, Object> body, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            createPullRequestInvocations.incrementAndGet();
            return ResponseEntity.ok("{\"number\": 42, \"html_url\": \"https://github.com/" + owner + "/" + repo
                    + "/pull/42\", \"head\": {\"ref\": \"" + body.get("head") + "\"}, \"base\": {\"ref\": \""
                    + body.get("base") + "\"}, \"state\": \"open\"}");
        }
    }

    public static class FakeGitHubGraphQlClient implements GitHubGraphQlClient {

        @Override
        public ReviewThreadsPage getReviewThreads(
                String owner, String repo, int pullNumber, String after, String authorization) {
            return ReviewThreadsPage.empty();
        }
    }

    @Bean
    @Primary
    public FakeGitHubApiClient fakeGitHubApiClient() {
        return new FakeGitHubApiClient();
    }

    @Bean
    @Primary
    public FakeGitHubGraphQlClient fakeGitHubGraphQlClient() {
        return new FakeGitHubGraphQlClient();
    }
}
