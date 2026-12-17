package com.kratisai.controlplane.git.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.AzureDevOpsApiClient;
import com.kratisai.controlplane.model.RepositoryVisibility;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.util.UriBuilderFactory;

@ExtendWith(MockitoExtension.class)
class AzureDevOpsApiServiceTest {

    private static final AzureDevOpsApiService.Coordinates COORDS =
            new AzureDevOpsApiService.Coordinates("https://dev.azure.com/myorg", "myorg", "proj", "repo");

    @Mock
    private AzureDevOpsApiClient azureDevOpsApiClient;

    private AzureDevOpsApiService service;

    @BeforeEach
    void setUp() {
        service = new AzureDevOpsApiService(azureDevOpsApiClient);
    }

    private static String basicAuthHeader() {
        return "Basic " + Base64.getEncoder().encodeToString(":tok".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void listRepositories_parsesValueArray() {
        String json = "{\"value\": [{\"name\": \"azure-core\", \"id\": \"repo-1\","
                + "\"remoteUrl\": \"https://dev.azure.com/myorg/proj/_git/azure-core\","
                + "\"sshUrl\": \"git@ssh.dev.azure.com:v3/myorg/proj/azure-core\","
                + "\"defaultBranch\": \"refs/heads/main\","
                + "\"project\": {\"name\": \"proj\"}}]}";
        when(azureDevOpsApiClient.getProjectRepositories(
                        any(UriBuilderFactory.class), eq("proj"), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(json));

        List<RemoteRepositoryDto> result = service.listRepositories("https://dev.azure.com/myorg", "proj", "tok");

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().name()).isEqualTo("proj/azure-core");
        assertThat(result.getFirst().cloneUrl()).isEqualTo("https://dev.azure.com/myorg/proj/_git/azure-core");
        assertThat(result.getFirst().sshUrl()).isEqualTo("git@ssh.dev.azure.com:v3/myorg/proj/azure-core");
        assertThat(result.getFirst().defaultBranch()).isEqualTo("main");
    }

    @Test
    void listRepositories_withoutProject_listsWholeOrg() {
        String json = "{\"value\": [{\"name\": \"core\"}]}";
        when(azureDevOpsApiClient.getOrganizationRepositories(
                        any(UriBuilderFactory.class), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(json));

        service.listRepositories("https://dev.azure.com/myorg", null, "tok");

        org.mockito.Mockito.verify(azureDevOpsApiClient)
                .getOrganizationRepositories(any(UriBuilderFactory.class), eq("7.1"), eq(basicAuthHeader()));
        org.mockito.Mockito.verify(azureDevOpsApiClient, org.mockito.Mockito.never())
                .getProjectRepositories(any(UriBuilderFactory.class), any(), any(), any());
    }

    @Test
    void listRepositories_emptyToken_throws() {
        assertThatThrownBy(() -> service.listRepositories("https://dev.azure.com/myorg", null, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void listRepositories_blankBaseUrl_throws() {
        assertThatThrownBy(() -> service.listRepositories("  ", null, "tok"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("base URL");
    }

    @Test
    void listRepositories_apiError_throws() {
        when(azureDevOpsApiClient.getOrganizationRepositories(
                        any(UriBuilderFactory.class), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.internalServerError().build());

        assertThatThrownBy(() -> service.listRepositories("https://dev.azure.com/myorg", null, "tok"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Azure DevOps");
    }

    @Test
    void readFile_returnsRawBody() {
        when(azureDevOpsApiClient.getItem(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq("src/a.txt"),
                        eq("main"),
                        eq(true),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("raw content"));

        AzureDevOpsApiService.Coordinates coords =
                new AzureDevOpsApiService.Coordinates("https://dev.azure.com/myorg", "myorg", "proj", "repo");

        String result = service.readFile(coords, "src/a.txt", "main", "tok");

        assertThat(result).isEqualTo("raw content");
    }

    @Test
    void readFile_emptyToken_throws() {
        AzureDevOpsApiService.Coordinates coords =
                new AzureDevOpsApiService.Coordinates("https://dev.azure.com/myorg", "myorg", "proj", "repo");

        assertThatThrownBy(() -> service.readFile(coords, "a.txt", "main", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void readFile_emptyResponse_throws() {
        when(azureDevOpsApiClient.getItem(
                        any(UriBuilderFactory.class), any(), any(), any(), any(), eq(true), any(), any()))
                .thenReturn(ResponseEntity.ok(null));

        AzureDevOpsApiService.Coordinates coords =
                new AzureDevOpsApiService.Coordinates("https://dev.azure.com/myorg", "myorg", "proj", "repo");

        assertThatThrownBy(() -> service.readFile(coords, "a.txt", "main", "tok"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Empty response");
    }

    @Test
    void parse_devAzureComUrl() {
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://dev.azure.com/myorg/myproject/_git/repo");

        assertThat(coords.organization()).isEqualTo("myorg");
        assertThat(coords.project()).isEqualTo("myproject");
        assertThat(coords.repository()).isEqualTo("repo");
        assertThat(coords.apiBaseUrl()).isEqualTo("https://dev.azure.com/myorg");
    }

    @Test
    void parse_visualStudioComUrl() {
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://myorg.visualstudio.com/myproject/_git/repo");

        assertThat(coords.organization()).isEqualTo("myorg");
        assertThat(coords.project()).isEqualTo("myproject");
        assertThat(coords.repository()).isEqualTo("repo");
        assertThat(coords.apiBaseUrl()).isEqualTo("https://myorg.visualstudio.com");
    }

    @Test
    void parse_sshUrl() {
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("git@ssh.dev.azure.com:v3/myorg/myproject/repo");

        assertThat(coords.organization()).isEqualTo("myorg");
        assertThat(coords.project()).isEqualTo("myproject");
        assertThat(coords.repository()).isEqualTo("repo");
        assertThat(coords.apiBaseUrl()).isEqualTo("https://dev.azure.com/myorg");
    }

    @Test
    void parse_selfHostedServerUrl() {
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://azure.mycompany.com/tfs/DefaultCollection/myproject/_git/repo");

        assertThat(coords.organization()).isEqualTo("DefaultCollection");
        assertThat(coords.project()).isEqualTo("myproject");
        assertThat(coords.repository()).isEqualTo("repo");
        assertThat(coords.apiBaseUrl()).isEqualTo("https://azure.mycompany.com/tfs/DefaultCollection");
    }

    @Test
    void parse_selfHostedServerUrl_withoutVirtualDirectory() {
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://azure.mycompany.com/DefaultCollection/myproject/_git/repo");

        assertThat(coords.organization()).isEqualTo("DefaultCollection");
        assertThat(coords.project()).isEqualTo("myproject");
        assertThat(coords.apiBaseUrl()).isEqualTo("https://azure.mycompany.com/DefaultCollection");
    }

    @Test
    void parse_invalidUrl_throws() {
        assertThatThrownBy(() -> AzureDevOpsApiService.parse("not-a-url"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to parse");
    }

    @Test
    void findRepository_returnsEmptyOn404() {
        when(azureDevOpsApiClient.getRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("repo"), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.status(404).body("{}"));

        assertThat(service.findRepository("https://dev.azure.com/myorg", "proj", "repo", "tok"))
                .isEmpty();
    }

    @Test
    void findRepository_thrownNotFound_returnsEmpty() {
        when(azureDevOpsApiClient.getRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("repo"), eq("7.1"), eq(basicAuthHeader())))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null));

        assertThat(service.findRepository("https://dev.azure.com/myorg", "proj", "repo", "tok"))
                .isEmpty();
    }

    @Test
    void findRepository_thrownForbidden_propagates() {
        when(azureDevOpsApiClient.getRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("repo"), eq("7.1"), eq(basicAuthHeader())))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, new byte[0], null));

        assertThatThrownBy(() -> service.findRepository("https://dev.azure.com/myorg", "proj", "repo", "tok"))
                .isInstanceOf(HttpClientErrorException.Forbidden.class);
    }

    @Test
    void findRepository_returnsRepository() {
        when(azureDevOpsApiClient.getRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("repo"), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(
                        "{\"name\": \"repo\", \"remoteUrl\": \"https://dev.azure.com/myorg/proj/_git/repo\","
                                + "\"defaultBranch\": \"refs/heads/main\", \"project\": {\"name\": \"proj\"}}"));

        RemoteRepositoryDto result = service.findRepository("https://dev.azure.com/myorg", "proj", "repo", "tok")
                .orElseThrow();

        assertThat(result.name()).isEqualTo("proj/repo");
        assertThat(result.defaultBranch()).isEqualTo("main");
    }

    @Test
    void repositoryHasCommits_reflectsCount() {
        when(azureDevOpsApiClient.getCommits(
                        any(UriBuilderFactory.class), eq("proj"), eq("repo"), eq(1), eq("7.1"), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("{\"count\": 1, \"value\": []}"))
                .thenReturn(ResponseEntity.ok("{\"count\": 0, \"value\": []}"));

        assertThat(service.repositoryHasCommits("https://dev.azure.com/myorg", "proj", "repo", "tok"))
                .isTrue();
        assertThat(service.repositoryHasCommits("https://dev.azure.com/myorg", "proj", "repo", "tok"))
                .isFalse();
    }

    @Test
    void createRepository_postsAndParsesResult() {
        when(azureDevOpsApiClient.createRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("7.1"), any(), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.status(201)
                        .body("{\"name\": \"repo\", \"remoteUrl\": \"https://dev.azure.com/myorg/proj/_git/repo\","
                                + "\"defaultBranch\": \"refs/heads/main\", \"project\": {\"name\": \"proj\"}}"));

        RemoteRepositoryDto result = service.createRepository(
                "https://dev.azure.com/myorg",
                "proj",
                new CreateRepositoryCommand("repo", RepositoryVisibility.PRIVATE, "main"),
                "tok");

        assertThat(result.cloneUrl()).isEqualTo("https://dev.azure.com/myorg/proj/_git/repo");
    }

    @Test
    void getPullRequest_readsMergedClosedDate() {
        String json = "{\"pullRequestId\":42,\"status\":\"completed\","
                + "\"closedDate\":\"2026-05-01T12:05:00Z\","
                + "\"sourceRefName\":\"refs/heads/feature\",\"targetRefName\":\"refs/heads/main\","
                + "\"lastMergeSourceCommit\":{\"commitId\":\"head-sha\"}}";
        when(azureDevOpsApiClient.getPullRequest(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(json));

        PullRequestSnapshot snapshot = service.getPullRequest(
                new AzureDevOpsApiService.Coordinates("https://dev.azure.com/myorg", "myorg", "proj", "repo"),
                42L,
                "tok");

        assertThat(snapshot.state()).isEqualTo(PullRequestSnapshot.PullRequestState.MERGED);
        assertThat(snapshot.mergedAt()).isEqualTo(Instant.parse("2026-05-01T12:05:00Z"));
    }

    @Test
    void createRepository_errorStatus_throws() {
        when(azureDevOpsApiClient.createRepository(
                        any(UriBuilderFactory.class), eq("proj"), eq("7.1"), any(), eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.status(400).body("{}"));

        CreateRepositoryCommand command = new CreateRepositoryCommand("repo", RepositoryVisibility.PRIVATE, "main");
        assertThatThrownBy(() -> service.createRepository("https://dev.azure.com/myorg", "proj", command, "tok"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("creation failed");
    }

    @Test
    void listPullRequestActivity_includesPipelinesBuildsWithStateMapping() {
        stubFeedWithBuild("{\"value\": ["
                + buildJson(123, "completed", "failed", "20261210.1") + ", "
                + buildJson(124, "completed", "succeeded", "20261210.2") + ", "
                + buildJson(125, "notStarted", null, "20261210.3") + ", "
                + buildJson(126, "completed", null, "20261210.4")
                + "]}");

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", false);

        assertThat(itemId(items, "check:build:123")).isPresent();
        assertThat(stateOf(items, "check:build:123")).isEqualTo(PullRequestActivityItem.State.FAILURE);
        assertThat(stateOf(items, "check:build:124")).isEqualTo(PullRequestActivityItem.State.SUCCESS);
        assertThat(stateOf(items, "check:build:125")).isEqualTo(PullRequestActivityItem.State.PENDING);
        assertThat(stateOf(items, "check:build:126")).isEqualTo(PullRequestActivityItem.State.FAILURE);
    }

    @Test
    void listPullRequestActivity_exposesBuildMetadata() {
        stubFeedWithBuild("{\"value\": [" + buildJson(123, "completed", "failed", "20261210.5") + "]}");

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", false);
        PullRequestActivityItem build = itemId(items, "check:build:123").orElseThrow();

        assertThat(build.id()).isEqualTo("check:build:123");
        assertThat(build.author()).isEqualTo("pipeline-bot");
        assertThat(build.title()).isEqualTo("CI #20261210.5");
        assertThat(build.url()).isEqualTo("https://dev.azure.com/myorg/proj/_build/results?buildId=123");
        assertThat(build.createdAt()).isEqualTo(Instant.parse("2026-12-10T08:00:00Z"));
        assertThat(build.updatedAt()).isEqualTo(Instant.parse("2026-12-10T08:05:00Z"));
    }

    @Test
    void listPullRequestActivity_checksOnlyStillIncludesBuilds() {
        stubFeedWithBuild("{\"value\": [" + buildJson(123, "completed", "succeeded", "20261210.6") + "]}", false);

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", true);

        assertThat(itemId(items, "check:build:123")).isPresent();
        verify(azureDevOpsApiClient, never())
                .getPullRequestThreads(
                        any(UriBuilderFactory.class), any(), any(), any(Long.class), any(), any(), any());
        verify(azureDevOpsApiClient)
                .listBuilds(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq("refs/heads/feature"),
                        eq("7.1"),
                        eq(basicAuthHeader()));
    }

    @Test
    void listPullRequestActivity_canceledAndPartialBuildsFail() {
        stubFeedWithBuild("{\"value\": ["
                + buildJson(127, "completed", "canceled", "20261210.7") + ", "
                + buildJson(128, "completed", "partiallySucceeded", "20261210.8") + "]}");

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", false);

        assertThat(stateOf(items, "check:build:127")).isEqualTo(PullRequestActivityItem.State.FAILURE);
        assertThat(stateOf(items, "check:build:128")).isEqualTo(PullRequestActivityItem.State.FAILURE);
    }

    @Test
    void listPullRequestActivity_buildDiscoveryFailure_leavesFeedIntact() {
        when(azureDevOpsApiClient.getPullRequestThreads(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(null),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(THREAD_JSON));
        when(azureDevOpsApiClient.getPullRequestStatuses(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(null),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("{\"value\": []}"));
        when(azureDevOpsApiClient.getPullRequest(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"pullRequestId\":42,\"status\":\"active\",\"sourceRefName\":\"refs/heads/feature\","
                                        + "\"targetRefName\":\"refs/heads/main\",\"lastMergeSourceCommit\":{\"commitId\":\"sha\"}}"));
        when(azureDevOpsApiClient.listBuilds(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq("refs/heads/feature"),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, new byte[0], null));

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", false);

        assertThat(itemId(items, "thread:1")).isPresent();
        assertThat(items).noneMatch(item -> item.id().startsWith("check:build:"));
    }

    @Test
    void listPullRequestActivity_missingPullRequest_returnsNoBuildItems() {
        when(azureDevOpsApiClient.getPullRequestThreads(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(null),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("{\"value\": []}"));
        when(azureDevOpsApiClient.getPullRequestStatuses(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(null),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("{\"value\": []}"));
        when(azureDevOpsApiClient.getPullRequest(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null));

        List<PullRequestActivityItem> items = service.listPullRequestActivity(COORDS, 42L, "tok", false);

        assertThat(items).isEmpty();
        verify(azureDevOpsApiClient, never()).listBuilds(any(), any(), any(), any(), any(), any());
    }

    @Test
    void getPullRequestActivityItem_returnsMetadata() {
        stubFeedWithBuild("{\"count\": 1, \"value\": [" + buildJson(123, "completed", "failed", "1234") + "]}");

        PullRequestActivityItem item = service.getPullRequestActivityItem(COORDS, 42L, "check:build:123", "tok");

        assertThat(item.title()).isNotBlank();
    }

    @Test
    void openBuildLogStreamsFromTheUpstreamEndpoint() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/project/_apis/build/builds/123/logs/2", exchange -> {
            byte[] payload = "BUILD LOG BODY\nSTEP FAILED".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (var os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        upstream.start();
        try {
            AzureDevOpsApiService.Coordinates localCoords = new AzureDevOpsApiService.Coordinates(
                    "http://127.0.0.1:" + upstream.getAddress().getPort(), "org", "project", "repo");
            when(azureDevOpsApiClient.listBuildLogs(any(), anyString(), eq(123L), anyString(), any()))
                    .thenReturn(ResponseEntity.ok("{\"value\":[{\"id\":1},{\"id\":2}]}"));
            when(azureDevOpsApiClient.getBuildTimeline(any(), anyString(), eq(123L), any(), any()))
                    .thenReturn(ResponseEntity.ok("{\"records\":[]}"));

            try (InputStream log = service.openBuildLogStream(localCoords, "check:build:123", "tok")) {
                assertThat(new String(log.readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("BUILD LOG BODY\nSTEP FAILED");
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void openBuildLogStream_emptyTimelineWithEmptyLogList_returnsNull() {
        when(azureDevOpsApiClient.getBuildTimeline(any(), anyString(), eq(123L), anyString(), any()))
                .thenReturn(ResponseEntity.ok("{\"records\":[]}"));
        when(azureDevOpsApiClient.listBuildLogs(any(), anyString(), eq(123L), anyString(), any()))
                .thenReturn(ResponseEntity.ok("{\"value\":[]}"));

        assertThat(service.openBuildLogStream(COORDS, "check:build:123", "tok")).isNull();
    }

    @Test
    void openBuildLogStream_streamsFailedTimelineRecordLog() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/proj/_apis/build/builds/123/logs/3", exchange -> {
            byte[] payload = "LOG".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (var os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        upstream.start();
        try {
            AzureDevOpsApiService.Coordinates localCoords = new AzureDevOpsApiService.Coordinates(
                    "http://127.0.0.1:" + upstream.getAddress().getPort(), "org", "proj", "repo");
            when(azureDevOpsApiClient.getBuildTimeline(any(), eq("proj"), eq(123L), anyString(), any()))
                    .thenReturn(ResponseEntity.ok("{\"records\":[{\"result\":\"failed\",\"log\":{\"id\":3}}]}"));

            try (InputStream log = service.openBuildLogStream(localCoords, "check:build:123", "tok")) {
                assertThat(new String(log.readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("LOG");
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void openBuildLogStream_timelineForbiddenEntity_returnsNull() {
        when(azureDevOpsApiClient.getBuildTimeline(any(), anyString(), eq(123L), anyString(), any()))
                .thenReturn(ResponseEntity.status(403).body("{}"));
        when(azureDevOpsApiClient.listBuildLogs(any(), anyString(), eq(123L), anyString(), any()))
                .thenReturn(ResponseEntity.ok("{\"value\":[]}"));

        assertThat(service.openBuildLogStream(COORDS, "check:build:123", "tok")).isNull();
    }

    @Test
    void openBuildLogStream_timelineForbidden_throwsPermissionDenied() {
        when(azureDevOpsApiClient.getBuildTimeline(any(), anyString(), eq(123L), anyString(), any()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, new byte[0], null));

        assertThatThrownBy(() -> service.openBuildLogStream(COORDS, "check:build:123", "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("Build (Read)")
                .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                        .isEqualTo(403));
    }

    @Test
    void openBuildLogStream_timelineTooManyRequests_throwsRateLimited() {
        when(azureDevOpsApiClient.getBuildTimeline(any(), anyString(), eq(123L), anyString(), any()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders.EMPTY, new byte[0], null));

        assertThatThrownBy(() -> service.openBuildLogStream(COORDS, "check:build:123", "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("rate limit")
                .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                        .isEqualTo(429));
    }

    @Test
    void openBuildLogStream_upstream429_throwsRateLimited() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            exchange.sendResponseHeaders(429, -1);
            try (var os = exchange.getResponseBody()) {
                os.write(new byte[0]);
            }
        });
        upstream.start();
        try {
            AzureDevOpsApiService.Coordinates localCoords = new AzureDevOpsApiService.Coordinates(
                    "http://127.0.0.1:" + upstream.getAddress().getPort(), "org", "proj", "repo");
            when(azureDevOpsApiClient.getBuildTimeline(any(), eq("proj"), eq(123L), anyString(), any()))
                    .thenReturn(ResponseEntity.ok("{\"records\":[{\"result\":\"failed\",\"log\":{\"id\":3}}]}"));

            assertThatThrownBy(() -> service.openBuildLogStream(localCoords, "check:build:123", "tok"))
                    .isInstanceOf(ProviderUnavailableException.class)
                    .hasMessageContaining("rate limit")
                    .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                            .isEqualTo(429));
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void openBuildLogStream_upstream401_throwsPermissionDenied() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            try (var os = exchange.getResponseBody()) {
                os.write(new byte[0]);
            }
        });
        upstream.start();
        try {
            AzureDevOpsApiService.Coordinates localCoords = new AzureDevOpsApiService.Coordinates(
                    "http://127.0.0.1:" + upstream.getAddress().getPort(), "org", "proj", "repo");
            when(azureDevOpsApiClient.getBuildTimeline(any(), eq("proj"), eq(123L), anyString(), any()))
                    .thenReturn(ResponseEntity.ok("{\"records\":[{\"result\":\"failed\",\"log\":{\"id\":3}}]}"));

            assertThatThrownBy(() -> service.openBuildLogStream(localCoords, "check:build:123", "tok"))
                    .isInstanceOf(ProviderUnavailableException.class)
                    .hasMessageContaining("Build (Read)")
                    .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                            .isEqualTo(403));
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void getPullRequestActivityItem_unknownItemIdThrows() {
        stubFeedWithBuild("{\"count\": 0, \"value\": []}");

        assertThatThrownBy(() -> service.getPullRequestActivityItem(COORDS, 42L, "check:build:404", "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("check:build:404");
    }

    private void stubFeedWithBuild(String buildsJson) {
        stubFeedWithBuild(buildsJson, true);
    }

    private void stubFeedWithBuild(String buildsJson, boolean stubThreads) {
        if (stubThreads) {
            when(azureDevOpsApiClient.getPullRequestThreads(
                            any(UriBuilderFactory.class),
                            eq("proj"),
                            eq("repo"),
                            eq(42L),
                            eq("7.1"),
                            eq(null),
                            eq(basicAuthHeader())))
                    .thenReturn(ResponseEntity.ok("{\"value\": []}"));
        }
        when(azureDevOpsApiClient.getPullRequestStatuses(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(null),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok("{\"value\": []}"));
        when(azureDevOpsApiClient.getPullRequest(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq(42L),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"pullRequestId\":42,\"status\":\"active\",\"sourceRefName\":\"refs/heads/feature\","
                                        + "\"targetRefName\":\"refs/heads/main\",\"lastMergeSourceCommit\":{\"commitId\":\"sha\"}}"));
        when(azureDevOpsApiClient.listBuilds(
                        any(UriBuilderFactory.class),
                        eq("proj"),
                        eq("repo"),
                        eq("refs/heads/feature"),
                        eq("7.1"),
                        eq(basicAuthHeader())))
                .thenReturn(ResponseEntity.ok(buildsJson));
    }

    private static final String THREAD_JSON = "{\"value\": [{\"id\": 1, \"status\": \"active\","
            + " \"threadContext\": {\"filePath\": \"/src/App.java\", \"rightFileStart\": {\"line\": 3}},"
            + " \"comments\": [{\"id\": 1, \"author\": {\"displayName\": \"reviewer\"},"
            + " \"content\": \"Fix this\", \"publishedDate\": \"2024-01-01T00:00:00Z\"}]}]}";

    private static String buildJson(long id, String status, String result, String buildNumber) {
        StringBuilder json = new StringBuilder("{\"id\":")
                .append(id)
                .append(",\"buildNumber\":\"")
                .append(buildNumber)
                .append("\",");
        if (status != null) {
            json.append("\"status\":\"").append(status).append("\",");
        }
        if (result != null) {
            json.append("\"result\":\"").append(result).append("\",");
        }
        json.append("\"queueTime\":\"2026-12-10T08:00:00Z\",\"finishTime\":\"2026-12-10T08:05:00Z\",")
                .append("\"requestedBy\":{\"displayName\":\"pipeline-bot\"},")
                .append("\"definition\":{\"name\":\"CI\"},")
                .append("\"_links\":{\"web\":{\"href\":\"https://dev.azure.com/myorg/proj/_build/results?buildId=")
                .append(id)
                .append("\"}}}");
        return json.toString();
    }

    private static Optional<PullRequestActivityItem> itemId(List<PullRequestActivityItem> items, String id) {
        return items.stream().filter(item -> item.id().equals(id)).findFirst();
    }

    private static PullRequestActivityItem.State stateOf(List<PullRequestActivityItem> items, String id) {
        return itemId(items, id).orElseThrow().state();
    }
}
