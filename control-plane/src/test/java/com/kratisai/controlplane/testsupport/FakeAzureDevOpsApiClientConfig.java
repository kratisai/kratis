package com.kratisai.controlplane.testsupport;

import com.kratisai.controlplane.client.AzureDevOpsApiClient;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseEntity;
import org.springframework.web.util.UriBuilderFactory;

@TestConfiguration
public class FakeAzureDevOpsApiClientConfig {

    public static class FakeAzureDevOpsApiClient implements AzureDevOpsApiClient {

        private static boolean shouldThrow;
        private static boolean repositoryExists;
        private static boolean repositoryHasCommits;
        private static String mockRepositoriesJson = "{\"value\": [{\"name\": \"azure-core\", \"id\": \"repo-1\","
                + "\"remoteUrl\": \"https://dev.azure.com/kratisai/project/_git/azure-core\","
                + "\"sshUrl\": \"git@ssh.dev.azure.com:v3/kratisai/project/azure-core\","
                + "\"defaultBranch\": \"refs/heads/main\","
                + "\"project\": {\"name\": \"project\"}}]}";
        private static String mockItemContent = "mock azure file content";

        public static void reset() {
            shouldThrow = false;
            repositoryExists = false;
            repositoryHasCommits = false;
            mockRepositoriesJson = "{\"value\": [{\"name\": \"azure-core\", \"id\": \"repo-1\","
                    + "\"remoteUrl\": \"https://dev.azure.com/kratisai/project/_git/azure-core\","
                    + "\"sshUrl\": \"git@ssh.dev.azure.com:v3/kratisai/project/azure-core\","
                    + "\"defaultBranch\": \"refs/heads/main\","
                    + "\"project\": {\"name\": \"project\"}}]}";
            mockItemContent = "mock azure file content";
        }

        @Override
        public ResponseEntity<String> getOrganizationRepositories(
                UriBuilderFactory baseUri, String apiVersion, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(mockRepositoriesJson);
        }

        @Override
        public ResponseEntity<String> getProjectRepositories(
                UriBuilderFactory baseUri, String project, String apiVersion, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(mockRepositoriesJson);
        }

        @Override
        public ResponseEntity<String> getRepository(
                UriBuilderFactory baseUri, String project, String repository, String apiVersion, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            if (!repositoryExists) {
                return ResponseEntity.status(404).body("{\"message\": \"Not Found\"}");
            }
            return ResponseEntity.ok(repositoryJson(repository));
        }

        @Override
        public ResponseEntity<String> getCommits(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                int top,
                String apiVersion,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"count\": " + (repositoryHasCommits ? 1 : 0) + ", \"value\": []}");
        }

        @Override
        public ResponseEntity<String> getItem(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                String path,
                String version,
                boolean includeContent,
                String apiVersion,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(mockItemContent);
        }

        @Override
        public ResponseEntity<String> createRepository(
                UriBuilderFactory baseUri,
                String project,
                String apiVersion,
                java.util.Map<String, Object> body,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.status(201).body(repositoryJson(String.valueOf(body.get("name"))));
        }

        @Override
        public ResponseEntity<String> getPullRequest(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                long pullRequestId,
                String apiVersion,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "{\"pullRequestId\": " + pullRequestId + ", \"url\": \"https://dev.azure.com/kratisai/project/_git/"
                            + repository + "/pullrequest/" + pullRequestId
                            + "\", \"sourceRefName\": \"refs/heads/feat\", \"targetRefName\": \"refs/heads/main\", \"status\": \"active\", \"lastMergeSourceCommit\": {\"commitId\": \"sha1\"}}");
        }

        @Override
        public ResponseEntity<String> listPullRequests(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                String sourceRefName,
                String status,
                String apiVersion,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "{\"value\": [{\"pullRequestId\": 99, \"url\": \"https://dev.azure.com/kratisai/project/_git/"
                            + repository + "/pullrequest/99\", \"sourceRefName\": \"" + sourceRefName
                            + "\", \"targetRefName\": \"refs/heads/main\", \"status\": \"active\", \"lastMergeSourceCommit\": {\"commitId\": \"sha1\"}}]}");
        }

        @Override
        public ResponseEntity<String> getPullRequestThreads(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                long pullRequestId,
                String apiVersion,
                String continuationToken,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"value\": [{\"id\": 1, \"status\": \"active\","
                    + " \"threadContext\": {\"filePath\": \"/src/App.java\", \"rightFileStart\": {\"line\": 3}},"
                    + " \"comments\": [{\"id\": 1, \"author\": {\"displayName\": \"reviewer\"},"
                    + " \"content\": \"Fix this\", \"publishedDate\": \"2024-01-01T00:00:00Z\"}]}]}");
        }

        @Override
        public ResponseEntity<String> getPullRequestStatuses(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                long pullRequestId,
                String apiVersion,
                String continuationToken,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"value\": [{\"id\": 1, \"state\": \"failed\","
                    + " \"description\": \"Failed\", \"targetUrl\": \"https://ci.example/1\","
                    + " \"context\": {\"name\": \"build\"}}]}");
        }

        @Override
        public ResponseEntity<String> replyToThread(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                long pullRequestId,
                long threadId,
                String apiVersion,
                java.util.Map<String, Object> body,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"id\": 2, \"publishedDate\": \"2024-01-02T00:00:00Z\"}");
        }

        @Override
        public ResponseEntity<String> createThread(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                long pullRequestId,
                String apiVersion,
                java.util.Map<String, Object> body,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "{\"id\": 3, \"comments\": [{\"id\": 4," + " \"publishedDate\": \"2024-01-02T00:00:00Z\"}]}");
        }

        @Override
        public ResponseEntity<String> createPullRequest(
                UriBuilderFactory baseUri,
                String project,
                String repository,
                String apiVersion,
                java.util.Map<String, Object> body,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok(
                    "{\"pullRequestId\": 99, \"url\": \"https://dev.azure.com/kratisai/project/_git/azure-core/pullrequest/99\", \"sourceRefName\": \""
                            + body.get("sourceRefName") + "\", \"targetRefName\": \"" + body.get("targetRefName")
                            + "\", \"status\": \"active\"}");
        }

        @Override
        public ResponseEntity<String> listBuilds(
                UriBuilderFactory baseUri,
                String project,
                String repositoryId,
                String sourceBranch,
                String apiVersion,
                String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"count\": 0, \"value\": []}");
        }

        @Override
        public ResponseEntity<String> getBuildTimeline(
                UriBuilderFactory baseUri, String project, long buildId, String apiVersion, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"records\": []}");
        }

        @Override
        public ResponseEntity<String> listBuildLogs(
                UriBuilderFactory baseUri, String project, long buildId, String apiVersion, String authorization) {
            if (shouldThrow) {
                return ResponseEntity.internalServerError().build();
            }
            return ResponseEntity.ok("{\"count\": 0, \"value\": []}");
        }

        private static String repositoryJson(String name) {
            return "{\"name\": \"" + name + "\", \"remoteUrl\": \"https://dev.azure.com/kratisai/project/_git/" + name
                    + "\", \"defaultBranch\": \"refs/heads/main\", \"project\": {\"name\": \"project\"}}";
        }
    }

    @Bean
    @Primary
    public AzureDevOpsApiClient fakeAzureDevOpsApiClient() {
        return new FakeAzureDevOpsApiClient();
    }
}
