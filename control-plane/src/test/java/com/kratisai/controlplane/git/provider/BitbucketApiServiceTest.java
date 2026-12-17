package com.kratisai.controlplane.git.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.BitbucketApiClient;
import com.kratisai.controlplane.model.RepositoryVisibility;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;

@ExtendWith(MockitoExtension.class)
class BitbucketApiServiceTest {

    @Mock
    private BitbucketApiClient bitbucketApiClient;

    private BitbucketApiService service;

    @BeforeEach
    void setUp() {
        service = new BitbucketApiService(bitbucketApiClient);
    }

    @Test
    void listRepositories_parsesValuesWithCloneLinks() {
        String json = "{\"values\": [{\"full_name\": \"team/repo\", \"links\": {\"clone\": ["
                + "{\"name\": \"https\", \"href\": \"https://bitbucket.org/team/repo.git\"},"
                + "{\"name\": \"ssh\", \"href\": \"git@bitbucket.org:team/repo.git\"}]},"
                + "\"mainbranch\": {\"name\": \"master\"}}]}";
        when(bitbucketApiClient.getRepositories(any(), anyInt(), anyInt(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(json));

        List<RemoteRepositoryDto> result = service.listRepositories(null, "tok");

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().name()).isEqualTo("team/repo");
        assertThat(result.getFirst().cloneUrl()).isEqualTo("https://bitbucket.org/team/repo.git");
        assertThat(result.getFirst().sshUrl()).isEqualTo("git@bitbucket.org:team/repo.git");
        assertThat(result.getFirst().defaultBranch()).isEqualTo("master");
    }

    @Test
    void listRepositories_followsNextPagination() {
        String page1 =
                "{\"values\": [{\"full_name\": \"team/one\"}], \"next\": \"https://api.bitbucket.org/2.0/repositories?page=2\"}";
        String page2 = "{\"values\": [{\"full_name\": \"team/two\"}]}";
        when(bitbucketApiClient.getRepositories(any(), anyInt(), anyInt(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(page1))
                .thenReturn(ResponseEntity.ok(page2));

        List<RemoteRepositoryDto> result = service.listRepositories(null, "tok");

        assertThat(result).hasSize(2);
        assertThat(result).extracting(RemoteRepositoryDto::name).containsExactly("team/one", "team/two");
    }

    @Test
    void listRepositories_withWorkspace_scopesRequestToWorkspace() {
        String json = "{\"values\": [{\"full_name\": \"myteam/repo\"}]}";
        when(bitbucketApiClient.getWorkspaceRepositories(eq("myteam"), eq("member"), eq(100), eq(1), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(json));

        service.listRepositories("myteam", "tok");

        org.mockito.Mockito.verify(bitbucketApiClient)
                .getWorkspaceRepositories(eq("myteam"), eq("member"), eq(100), eq(1), eq("Bearer tok"));
    }

    @Test
    void listRepositories_emptyToken_throws() {
        assertThatThrownBy(() -> service.listRepositories(null, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
        assertThatThrownBy(() -> service.listRepositories(null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void listRepositories_apiError_throws() {
        when(bitbucketApiClient.getRepositories(any(), anyInt(), anyInt(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.internalServerError().build());

        assertThatThrownBy(() -> service.listRepositories(null, "tok"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Bitbucket");
    }

    @Test
    void readFile_returnsRawBody() {
        when(bitbucketApiClient.getSource(eq("team"), eq("repo"), eq("main"), eq("src/a.txt"), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok("raw content"));

        String result = service.readFile("team", "repo", "src/a.txt", "main", "tok");

        assertThat(result).isEqualTo("raw content");
    }

    @Test
    void readFile_defaultsRefToMain_whenBranchBlank() {
        when(bitbucketApiClient.getSource(eq("team"), eq("repo"), eq("main"), eq("src/a.txt"), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok("raw content"));

        String result = service.readFile("team", "repo", "src/a.txt", "  ", "tok");

        assertThat(result).isEqualTo("raw content");
    }

    @Test
    void readFile_emptyToken_throws() {
        assertThatThrownBy(() -> service.readFile("team", "repo", "a.txt", "main", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }

    @Test
    void readFile_emptyResponse_throws() {
        when(bitbucketApiClient.getSource(eq("team"), eq("repo"), eq("main"), eq("a.txt"), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(null));

        assertThatThrownBy(() -> service.readFile("team", "repo", "a.txt", "main", "tok"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Empty response");
    }

    @Test
    void extractWorkspace_parsesHttpsAndSshUrls() {
        assertThat(BitbucketApiService.extractWorkspace("https://bitbucket.org/team/repo"))
                .isEqualTo("team");
        assertThat(BitbucketApiService.extractWorkspace("git@bitbucket.org:team/repo.git"))
                .isEqualTo("team");
    }

    @Test
    void extractRepoSlug_parsesHttpsAndSshUrls() {
        assertThat(BitbucketApiService.extractRepoSlug("https://bitbucket.org/team/repo"))
                .isEqualTo("repo");
        assertThat(BitbucketApiService.extractRepoSlug("git@bitbucket.org:team/repo.git"))
                .isEqualTo("repo");
    }

    @Test
    void extract_invalidUrl_throws() {
        assertThatThrownBy(() -> BitbucketApiService.extractWorkspace("not-a-url"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to extract");
        assertThatThrownBy(() -> BitbucketApiService.extractRepoSlug("not-a-url"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unable to extract");
    }

    @Test
    void findRepository_returnsEmptyOn404() {
        when(bitbucketApiClient.getRepository(eq("myteam"), eq("repo"), eq("Bearer tok")))
                .thenReturn(ResponseEntity.status(404).body("{}"));

        assertThat(service.findRepository("myteam", "repo", "tok")).isEmpty();
    }

    @Test
    void findRepository_thrownNotFound_returnsEmpty() {
        when(bitbucketApiClient.getRepository(eq("myteam"), eq("repo"), eq("Bearer tok")))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null));

        assertThat(service.findRepository("myteam", "repo", "tok")).isEmpty();
    }

    @Test
    void findRepository_thrownForbidden_propagates() {
        when(bitbucketApiClient.getRepository(eq("myteam"), eq("repo"), eq("Bearer tok")))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, new byte[0], null));

        assertThatThrownBy(() -> service.findRepository("myteam", "repo", "tok"))
                .isInstanceOf(HttpClientErrorException.Forbidden.class);
    }

    @Test
    void findRepository_returnsRepository() {
        when(bitbucketApiClient.getRepository(eq("myteam"), eq("repo"), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok("{\"full_name\": \"myteam/repo\", \"links\": {\"clone\": ["
                        + "{\"name\": \"https\", \"href\": \"https://bitbucket.org/myteam/repo.git\"}]},"
                        + "\"mainbranch\": {\"name\": \"main\"}}"));

        RemoteRepositoryDto result =
                service.findRepository("myteam", "repo", "tok").orElseThrow();

        assertThat(result.name()).isEqualTo("myteam/repo");
        assertThat(result.cloneUrl()).isEqualTo("https://bitbucket.org/myteam/repo.git");
    }

    @Test
    void repositoryHasCommits_reflectsBranchList() {
        when(bitbucketApiClient.getBranches(eq("myteam"), eq("repo"), eq(1), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok("{\"values\": [{\"name\": \"main\"}]}"))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));

        assertThat(service.repositoryHasCommits("myteam", "repo", "tok")).isTrue();
        assertThat(service.repositoryHasCommits("myteam", "repo", "tok")).isFalse();
    }

    @Test
    void createRepository_postsAndParsesResult() {
        when(bitbucketApiClient.createRepository(eq("myteam"), eq("repo"), any(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.status(201)
                        .body("{\"full_name\": \"myteam/repo\", \"links\": {\"clone\": ["
                                + "{\"name\": \"https\", \"href\": \"https://bitbucket.org/myteam/repo.git\"}]},"
                                + "\"mainbranch\": {\"name\": \"main\"}}"));

        RemoteRepositoryDto result = service.createRepository(
                "myteam", new CreateRepositoryCommand("repo", RepositoryVisibility.PRIVATE, "main"), "tok");

        assertThat(result.cloneUrl()).isEqualTo("https://bitbucket.org/myteam/repo.git");
    }

    @Test
    void getPullRequest_usesUpdatedOnAsMergedAtApproximation() {
        String json = "{\"id\":42,\"state\":\"MERGED\","
                + "\"updated_on\":\"2026-05-01T12:05:00.123456+00:00\","
                + "\"links\":{\"html\":{\"href\":\"https://bitbucket.org/team/repo/pull-requests/42\"}},"
                + "\"source\":{\"branch\":{\"name\":\"feature\"},\"commit\":{\"hash\":\"head-sha\"}},"
                + "\"destination\":{\"branch\":{\"name\":\"main\"}}}";
        when(bitbucketApiClient.getPullRequest(eq("team"), eq("repo"), eq(42L), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(json));

        PullRequestSnapshot snapshot = service.getPullRequest("team", "repo", 42L, "tok");

        assertThat(snapshot.state()).isEqualTo(PullRequestSnapshot.PullRequestState.MERGED);
        assertThat(snapshot.mergedAt()).isEqualTo(Instant.parse("2026-05-01T12:05:00.123456Z"));
    }

    @Test
    void createRepository_errorStatus_throws() {
        when(bitbucketApiClient.createRepository(eq("myteam"), eq("repo"), any(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.status(400).body("{}"));

        CreateRepositoryCommand command = new CreateRepositoryCommand("repo", RepositoryVisibility.PRIVATE, "main");
        assertThatThrownBy(() -> service.createRepository("myteam", command, "tok"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("creation failed");
    }

    @Test
    void listPullRequestActivity_pipelinesSurfaceAsCheckItems() {
        when(bitbucketApiClient.getPullRequestComments(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.getPullRequestStatuses(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.listPipelines(
                        eq("team"), eq("repo"), eq("head-sha"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.ok(pipelinesJson()));

        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("team", "repo", 7L, "head-sha", "tok", false);

        assertThat(items)
                .extracting(PullRequestActivityItem::id)
                .containsExactlyInAnyOrder(
                        "check:pipeline:{p-ok}",
                        "check:pipeline:{p-fail}",
                        "check:pipeline:{p-err}",
                        "check:pipeline:{p-run}",
                        "check:pipeline:{p-stop}");
        assertThat(itemById(items, "check:pipeline:{p-ok}").state()).isEqualTo(PullRequestActivityItem.State.SUCCESS);
        assertThat(itemById(items, "check:pipeline:{p-ok}").title()).isEqualTo("feature/bb #12");
        assertThat(itemById(items, "check:pipeline:{p-ok}").url())
                .isEqualTo("https://bitbucket.org/team/repo/pipelines/results/12");
        assertThat(itemById(items, "check:pipeline:{p-ok}").author()).isEqualTo("ci-bot");
        assertThat(itemById(items, "check:pipeline:{p-ok}").createdAt())
                .isEqualTo(Instant.parse("2026-12-08T10:00:00Z"));
        assertThat(itemById(items, "check:pipeline:{p-ok}").updatedAt())
                .isEqualTo(Instant.parse("2026-12-08T10:12:00Z"));
        assertThat(itemById(items, "check:pipeline:{p-fail}").state()).isEqualTo(PullRequestActivityItem.State.FAILURE);
        assertThat(itemById(items, "check:pipeline:{p-fail}").title()).isEqualTo("branch #13");
        assertThat(itemById(items, "check:pipeline:{p-fail}").author()).isNull();
        assertThat(itemById(items, "check:pipeline:{p-err}").state()).isEqualTo(PullRequestActivityItem.State.FAILURE);
        assertThat(itemById(items, "check:pipeline:{p-err}").title()).isEqualTo("pipeline #14");
        assertThat(itemById(items, "check:pipeline:{p-run}").state()).isEqualTo(PullRequestActivityItem.State.PENDING);
        assertThat(itemById(items, "check:pipeline:{p-stop}").state()).isEqualTo(PullRequestActivityItem.State.SKIPPED);
    }

    @Test
    void listPullRequestActivity_checksOnlyIncludesPipelineChecksAndSkipsComments() {
        when(bitbucketApiClient.getPullRequestStatuses(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": [{\"key\": \"build\", \"state\": \"FAILED\"}]}"));
        when(bitbucketApiClient.listPipelines(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": [{\"uuid\": \"{p-fail}\", \"build_number\": 13, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}},"
                                        + " \"created_on\": \"2026-12-08T11:00:00Z\", \"target\": {\"ref_name\": \"feature/bb\"}}]}"));

        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("team", "repo", 7L, "head-sha", "tok", true);

        assertThat(items)
                .extracting(PullRequestActivityItem::id)
                .containsExactlyInAnyOrder("check:pipeline:{p-fail}", "status:build");
        verify(bitbucketApiClient, never())
                .getPullRequestComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString());
    }

    @Test
    void listPullRequestActivity_pipelineDiscoveryFailureLeavesFeedIntact() {
        when(bitbucketApiClient.getPullRequestComments(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.getPullRequestStatuses(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": [{\"key\": \"build\", \"state\": \"FAILED\"}]}"));
        when(bitbucketApiClient.listPipelines(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenThrow(new RuntimeException("no pipelines scope"));

        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("team", "repo", 7L, "head-sha", "tok", false);

        assertThat(items).hasSize(1);
        assertThat(items.getFirst().id()).isEqualTo("status:build");
    }

    @Test
    void listPullRequestActivity_withoutHeadSha_skipsPipelineDiscovery() {
        when(bitbucketApiClient.getPullRequestComments(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.getPullRequestStatuses(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));

        List<PullRequestActivityItem> items = service.listPullRequestActivity("team", "repo", 7L, null, "tok", false);

        assertThat(items).isEmpty();
        verify(bitbucketApiClient, never())
                .listPipelines(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString());
    }

    @Test
    void getPullRequestActivityItem_returnsMetadataForPipeline() {
        stubFeedWithFailedPipeline();

        PullRequestActivityItem item =
                service.getPullRequestActivityItem("team", "repo", 7L, "head-sha", "tok", "check:pipeline:{p-fail}");

        assertThat(item.isFailedCheck()).isTrue();
        assertThat(item.title()).isNotBlank();
    }

    @Test
    void openPipelineLogStreamsTheFailedStepFromTheUpstream() throws Exception {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-fail}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": [{\"uuid\": \"{step-1}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"SUCCESSFUL\"}}},"
                                        + "{\"uuid\": \"{step-2}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}}}]}"));
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/2.0/repositories/team/repo/pipelines/{p-fail}/steps/{step-2}/log", exchange -> {
            byte[] payload = "FATAL: compile error".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (var os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        upstream.start();
        try {
            BitbucketApiService streaming = new BitbucketApiService(
                    bitbucketApiClient,
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build(),
                    "http://127.0.0.1:" + upstream.getAddress().getPort());

            try (InputStream log = streaming.openPipelineLogStream("team", "repo", "check:pipeline:{p-fail}", "tok")) {
                assertThat(new String(log.readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("FATAL: compile error");
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void openPipelineLogStream_withoutFailedStep_returnsNull() {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-ok}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": ["
                                        + "{\"uuid\": \"{step-1}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"SUCCESSFUL\"}}},"
                                        + "{\"uuid\": \"{step-2}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"STOPPED\"}}}]}"));

        assertThat(service.openPipelineLogStream("team", "repo", "check:pipeline:{p-ok}", "tok"))
                .isNull();
    }

    @Test
    void openPipelineLogStream_stepsMissingResponse_returnsNull() {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-gone}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(ResponseEntity.status(404).body("{}"));

        assertThat(service.openPipelineLogStream("team", "repo", "check:pipeline:{p-gone}", "tok"))
                .isNull();
    }

    @Test
    void openPipelineLogStream_steps404_returnsNull() {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-404}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null));

        assertThat(service.openPipelineLogStream("team", "repo", "check:pipeline:{p-404}", "tok"))
                .isNull();
    }

    @Test
    void openPipelineLogStream_steps403SurfacesAsPermissionDenied() {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-403}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, new byte[0], null));

        assertThatThrownBy(() -> service.openPipelineLogStream("team", "repo", "check:pipeline:{p-403}", "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                        .isEqualTo(403));
    }

    @Test
    void openPipelineLogStream_logEndpoint404_returnsNull() throws Exception {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-fail}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": [{\"uuid\": \"{step-2}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}}}]}"));
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            try (var os = exchange.getResponseBody()) {
                os.write(new byte[0]);
            }
        });
        upstream.start();
        try {
            BitbucketApiService streaming = new BitbucketApiService(
                    bitbucketApiClient,
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build(),
                    "http://127.0.0.1:" + upstream.getAddress().getPort());

            assertThat(streaming.openPipelineLogStream("team", "repo", "check:pipeline:{p-fail}", "tok"))
                    .isNull();
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void openPipelineLogStream_logForbidden_throwsPermissionDenied() throws Exception {
        when(bitbucketApiClient.listPipelineSteps(
                        eq("team"), eq("repo"), eq("{p-fail}"), eq(100), anyInt(), eq("Bearer tok")))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": [{\"uuid\": \"{step-2}\", \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}}}]}"));
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            exchange.sendResponseHeaders(403, -1);
            try (var os = exchange.getResponseBody()) {
                os.write(new byte[0]);
            }
        });
        upstream.start();
        try {
            BitbucketApiService streaming = new BitbucketApiService(
                    bitbucketApiClient,
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build(),
                    "http://127.0.0.1:" + upstream.getAddress().getPort());

            assertThatThrownBy(() -> streaming.openPipelineLogStream("team", "repo", "check:pipeline:{p-fail}", "tok"))
                    .isInstanceOf(ProviderUnavailableException.class)
                    .hasMessageContaining("Pipelines read scope")
                    .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                            .isEqualTo(403));
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void getPullRequestActivityItem_unknownItem_throws() {
        stubFeedWithFailedPipeline();

        assertThatThrownBy(() -> service.getPullRequestActivityItem(
                        "team", "repo", 7L, "head-sha", "tok", "check:pipeline:{missing}"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("check:pipeline:{missing}");
    }

    private void stubFeedWithFailedPipeline() {
        when(bitbucketApiClient.getPullRequestComments(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.getPullRequestStatuses(
                        anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\": []}"));
        when(bitbucketApiClient.listPipelines(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"values\": [{\"uuid\": \"{p-fail}\", \"build_number\": 13, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}},"
                                        + " \"created_on\": \"2026-12-08T11:00:00Z\", \"target\": {\"ref_name\": \"feature/bb\"}}]}"));
    }

    private static String pipelinesJson() {
        return "{\"values\": ["
                + "{\"uuid\": \"{p-ok}\", \"build_number\": 12, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"SUCCESSFUL\"}},"
                + " \"created_on\": \"2026-12-08T10:00:00Z\", \"completed_on\": \"2026-12-08T10:12:00Z\","
                + " \"creator\": {\"display_name\": \"ci-bot\"},"
                + " \"target\": {\"ref_name\": \"feature/bb\", \"selector\": {\"pattern\": \"branch\"}},"
                + " \"links\": {\"html\": {\"href\": \"https://bitbucket.org/team/repo/pipelines/results/12\"}}},"
                + "{\"uuid\": \"{p-fail}\", \"build_number\": 13, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"FAILED\"}},"
                + " \"created_on\": \"2026-12-08T11:00:00Z\","
                + " \"target\": {\"selector\": {\"pattern\": \"branch\"}},"
                + " \"links\": {\"html\": {\"href\": \"https://bitbucket.org/team/repo/pipelines/results/13\"}}},"
                + "{\"uuid\": \"{p-err}\", \"build_number\": 14, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"ERROR\"}},"
                + " \"created_on\": \"2026-12-08T12:00:00Z\", \"target\": {}},"
                + "{\"uuid\": \"{p-run}\", \"build_number\": 15, \"state\": {\"name\": \"IN_PROGRESS\"},"
                + " \"created_on\": \"2026-12-08T13:00:00Z\", \"target\": {}},"
                + "{\"uuid\": \"{p-stop}\", \"build_number\": 16, \"state\": {\"name\": \"COMPLETED\", \"result\": {\"name\": \"STOPPED\"}},"
                + " \"created_on\": \"2026-12-08T14:00:00Z\", \"target\": {}}]}";
    }

    private static PullRequestActivityItem itemById(List<PullRequestActivityItem> items, String id) {
        return items.stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow();
    }
}
