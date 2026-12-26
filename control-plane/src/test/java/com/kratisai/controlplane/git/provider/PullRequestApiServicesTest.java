package com.kratisai.controlplane.git.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.kratisai.controlplane.client.AzureDevOpsApiClient;
import com.kratisai.controlplane.client.BitbucketApiClient;
import com.kratisai.controlplane.client.GitHubApiClient;
import com.kratisai.controlplane.client.GitHubGraphQlClient;
import com.kratisai.controlplane.client.GitLabApiClient;
import com.kratisai.controlplane.config.GitHubAppConfig;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

class PullRequestApiServicesTest {

    @Test
    void gitHubParsesCommentsAndChecksAndReplies() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":10,\"user\":{\"login\":\"rev\"},\"body\":\"fix\","
                        + "\"path\":\"a.java\",\"line\":3,\"position\":1,\"commit_id\":\"sha\","
                        + "\"created_at\":\"2024-01-01T00:00:00Z\"},"
                        + "{\"id\":11,\"user\":{\"login\":\"rev\"},\"body\":\"reply\",\"position\":1,"
                        + "\"in_reply_to_id\":10,\"created_at\":\"2024-01-01T00:00:00Z\"}]"));
        when(client.listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":20,\"user\":{\"login\":\"author\"},\"body\":\"thanks\","
                        + "\"created_at\":\"2024-01-01T00:00:00Z\"}]"));
        when(client.listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"check_runs\":[{\"id\":30,\"name\":\"build\","
                        + "\"status\":\"completed\",\"conclusion\":\"failure\","
                        + "\"output\":{\"summary\":\"bad\",\"text\":\"line1\\nline2\","
                        + "\"annotations_count\":1}},"
                        + "{\"id\":32,\"name\":\"unit-tests\",\"status\":\"completed\",\"conclusion\":\"failure\","
                        + "\"details_url\":\"https://github.com/o/r/actions/runs/77/job/3200\","
                        + "\"output\":{\"summary\":\"failed\"}}]}"));
        when(client.getActionsJobLogs("o", "r", 3200L, "Bearer tok"))
                .thenReturn(ResponseEntity.ok("running tests\nFAILED: TestFoo#bar"));
        when(client.getCombinedStatus(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"statuses\":[{\"id\":31,\"context\":\"ci\","
                        + "\"state\":\"success\",\"description\":\"ok\"}]}"));
        when(client.listCheckRunAnnotations(anyString(), anyString(), eq(30L), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"annotation_level\":\"warning\",\"path\":\"a.java\","
                        + "\"start_line\":4,\"end_line\":6,\"title\":\"Possible bug\","
                        + "\"message\":\"Review this branch\"}]"));
        when(client.getCheckRun(anyString(), anyString(), eq(30L), anyString()))
                .thenReturn(ResponseEntity.ok("{\"id\":30,\"name\":\"build\",\"status\":\"completed\","
                        + "\"conclusion\":\"failure\","
                        + "\"output\":{\"title\":\"build failed\",\"summary\":\"bad\","
                        + "\"text\":\"line1\\nline2\",\"annotations_count\":1}}"));
        when(client.getCheckRun(anyString(), anyString(), eq(32L), anyString()))
                .thenReturn(ResponseEntity.ok("{\"id\":32,\"name\":\"unit-tests\",\"status\":\"completed\","
                        + "\"conclusion\":\"failure\","
                        + "\"details_url\":\"https://github.com/o/r/actions/runs/77/job/3200\","
                        + "\"output\":{\"summary\":\"failed\",\"annotations_count\":0}}"));
        when(client.replyToReviewComment(anyString(), anyString(), anyLong(), anyLong(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201)
                        .body("{\"id\":40,\"html_url\":\"url\",\"created_at\":\"2024-01-02T00:00:00Z\"}"));
        when(client.createIssueComment(anyString(), anyString(), anyLong(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201)
                        .body("{\"id\":41,\"html_url\":\"url2\",\"created_at\":\"2024-01-02T00:00:00Z\"}"));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());

        List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha", "tok", false);
        assertThat(items).hasSize(5);
        PullRequestActivityItem thread = items.stream()
                .filter(item -> item.id().equals("thread:10"))
                .findFirst()
                .orElseThrow();
        assertThat(thread.replies()).hasSize(1);
        assertThat(thread.path()).isEqualTo("a.java");
        assertThat(thread.line()).isEqualTo(3);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);

        PullRequestActivityItem buildItem = service.getPullRequestActivityItem("o", "r", 1L, "sha", "check:30", "tok");
        assertThat(buildItem.body()).isEqualTo("bad\n\nline1\nline2");
        assertThat(buildItem.annotations()).hasSize(1);
        assertThat(buildItem.annotations().getFirst().title()).isEqualTo("Possible bug");
        assertThat(buildItem.annotations().getFirst().line()).isEqualTo(4);

        assertThat(service.replyToPullRequestComment(
                                "o", "r", new PostPullRequestReplyCommand(1L, null, "10", false, "ok"), "tok")
                        .commentId())
                .isEqualTo("40");
        assertThat(service.replyToPullRequestComment(
                                "o", "r", new PostPullRequestReplyCommand(1L, null, null, true, "ok"), "tok")
                        .commentId())
                .isEqualTo("41");
    }

    @Test
    void gitHubFileLevelReviewCommentsAreNotTreatedAsOutdated() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":10,\"user\":{\"login\":\"rev\"},\"body\":\"summary\","
                        + "\"path\":\"a.java\",\"subject_type\":\"file\","
                        + "\"commit_id\":\"sha\",\"created_at\":\"2024-01-01T00:00:00Z\"}]"));
        when(client.listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));

        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"check_runs\":[]}"));
        when(client.getCombinedStatus(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"statuses\":[]}"));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());
        List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha", "tok", false);

        assertThat(items).hasSize(1);
        assertThat(items.getFirst().outdated()).isFalse();
    }

    @Test
    void gitHubPaginatesReviewCommentsUntilShortPage() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        StringBuilder pageOne = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                pageOne.append(',');
            }
            pageOne.append("{\"id\":")
                    .append(1000 + i)
                    .append(",\"user\":{\"login\":\"rev\"},\"body\":\"b")
                    .append(i)
                    .append("\",\"path\":\"a.java\",\"line\":1,\"position\":1,")
                    .append("\"commit_id\":\"sha\",\"created_at\":\"2024-01-01T00:00:00Z\"}");
        }
        pageOne.append(']');
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), eq(1), anyString()))
                .thenReturn(ResponseEntity.ok(pageOne.toString()));
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), eq(2), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":9999,\"user\":{\"login\":\"rev\"},\"body\":\"last\","
                        + "\"path\":\"a.java\",\"line\":2,\"position\":2,\"commit_id\":\"sha\","
                        + "\"created_at\":\"2024-01-01T00:00:00Z\"}]"));
        when(client.listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));

        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"check_runs\":[]}"));
        when(client.getCombinedStatus(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"statuses\":[]}"));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());
        List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha", "tok", false);

        assertThat(items).hasSize(101);
        verify(client).listPullRequestReviewComments(anyString(), anyString(), anyLong(), eq(100), eq(2), anyString());
    }

    @Test
    void gitLabIncludesSystemNotesAsNonReviewThreads() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getDiscussions(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":\"d1\",\"notes\":[{\"id\":11,"
                        + "\"author\":{\"name\":\"gitlab-bot\"},\"body\":\"approved this merge request\","
                        + "\"system\":true,\"created_at\":\"2024-01-01T00:00:00Z\"}]}]"));

        when(client.getMergeRequestPipelines(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));

        GitLabApiService service = new GitLabApiService(client);
        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("g/r", 1L, "sha", "tok", "https://gitlab.com", false);

        assertThat(items).hasSize(1);
        assertThat(items.getFirst().path()).isNull();
        assertThat(items.getFirst().body()).isEqualTo("approved this merge request");
    }

    @Test
    void gitLabPaginatesDiscussionsAcrossPages() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        StringBuilder pageOne = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                pageOne.append(',');
            }
            pageOne.append("{\"id\":\"d")
                    .append(i)
                    .append("\",\"notes\":[{\"id\":")
                    .append(1000 + i)
                    .append(",\"author\":{\"name\":\"rev\"},\"body\":\"b")
                    .append(i)
                    .append("\",\"created_at\":\"2024-01-01T00:00:00Z\"}]}");
        }
        pageOne.append(']');
        when(client.getDiscussions(any(), anyString(), anyLong(), eq(100), eq(1), anyString()))
                .thenReturn(ResponseEntity.ok(pageOne.toString()));
        when(client.getDiscussions(any(), anyString(), anyLong(), eq(100), eq(2), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":\"last\",\"notes\":[{\"id\":9999,"
                        + "\"author\":{\"name\":\"rev\"},\"body\":\"last\","
                        + "\"created_at\":\"2024-01-01T00:00:00Z\"}]}]"));

        when(client.getMergeRequestPipelines(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));

        GitLabApiService service = new GitLabApiService(client);
        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("g/r", 1L, "sha", "tok", "https://gitlab.com", false);

        assertThat(items).hasSize(101);
        verify(client).getDiscussions(any(), anyString(), anyLong(), eq(100), eq(2), anyString());
    }

    @Test
    void bitbucketPaginatesCommentsUntilNextIsAbsent() {
        BitbucketApiClient client = mock(BitbucketApiClient.class);
        org.mockito.Mockito.when(
                        client.getPullRequestComments(anyString(), anyString(), anyLong(), eq(100), eq(1), anyString()))
                .thenReturn(ResponseEntity.ok("{\"pagelen\":100,\"size\":2,\"next\":\"https://next\","
                        + "\"values\":[{\"id\":1,\"user\":{\"display_name\":\"rev\"},"
                        + "\"content\":{\"raw\":\"one\"},\"created_on\":\"2024-01-01T00:00:00Z\"}]}"));
        org.mockito.Mockito.when(
                        client.getPullRequestComments(anyString(), anyString(), anyLong(), eq(100), eq(2), anyString()))
                .thenReturn(ResponseEntity.ok("{\"pagelen\":100,\"size\":2,"
                        + "\"values\":[{\"id\":2,\"user\":{\"display_name\":\"rev\"},"
                        + "\"content\":{\"raw\":\"two\"},\"created_on\":\"2024-01-01T00:00:00Z\"}]}"));

        when(client.getPullRequestStatuses(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\":[]}"));

        BitbucketApiService service = new BitbucketApiService(client);
        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("ws", "repo", 1L, "headsha", "tok", false);

        assertThat(items).hasSize(2);
        verify(client).getPullRequestComments(anyString(), anyString(), anyLong(), eq(100), eq(2), anyString());
    }

    @Test
    void azurePaginatesThreadsWithContinuationToken() {
        AzureDevOpsApiClient client = mock(AzureDevOpsApiClient.class);
        org.mockito.Mockito.when(client.getPullRequestThreads(
                        any(),
                        anyString(),
                        anyString(),
                        anyLong(),
                        anyString(),
                        org.mockito.ArgumentMatchers.isNull(),
                        anyString()))
                .thenReturn(ResponseEntity.ok()
                        .header("x-ms-continuationtoken", "token-2")
                        .body("{\"value\":[{\"id\":1,\"status\":\"active\","
                                + "\"threadContext\":{\"filePath\":\"/a.java\",\"rightFileStart\":{\"line\":3}},"
                                + "\"comments\":[{\"id\":1,\"author\":{\"displayName\":\"rev\"},"
                                + "\"content\":\"first\",\"publishedDate\":\"2024-01-01T00:00:00Z\"}]}]}"));
        org.mockito.Mockito.when(client.getPullRequestThreads(
                        any(), anyString(), anyString(), anyLong(), anyString(), eq("token-2"), anyString()))
                .thenReturn(ResponseEntity.ok("{\"value\":[{\"id\":2,\"status\":\"active\","
                        + "\"threadContext\":{\"filePath\":\"/b.java\",\"rightFileStart\":{\"line\":7}},"
                        + "\"comments\":[{\"id\":2,\"author\":{\"displayName\":\"rev\"},"
                        + "\"content\":\"second\",\"publishedDate\":\"2024-01-02T00:00:00Z\"}]}]}"));

        org.mockito.Mockito.when(client.getPullRequestStatuses(
                        any(), anyString(), anyString(), anyLong(), anyString(), nullable(String.class), anyString()))
                .thenReturn(ResponseEntity.ok("{\"value\":[]}"));

        AzureDevOpsApiService service = new AzureDevOpsApiService(client);
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://dev.azure.com/org/project/_git/repo");
        List<PullRequestActivityItem> items = service.listPullRequestActivity(coords, 1L, "tok", false);

        assertThat(items).hasSize(2);
        org.mockito.Mockito.verify(client)
                .getPullRequestThreads(
                        any(), anyString(), anyString(), anyLong(), anyString(), eq("token-2"), anyString());
    }

    @Test
    void gitLabParsesCommentsChecksAndReplies() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getDiscussions(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(
                        ResponseEntity.ok(
                                "[{\"id\":\"d1\",\"notes\":[{\"id\":1,"
                                        + "\"author\":{\"name\":\"rev\"},\"body\":\"fix\",\"resolvable\":true,\"resolved\":true,"
                                        + "\"position\":{\"new_path\":\"a.java\",\"new_line\":3,\"head_sha\":\"sha\"},"
                                        + "\"created_at\":\"2024-01-01T00:00:00Z\"},{\"id\":2,\"author\":{\"name\":\"rev\"},"
                                        + "\"body\":\"reply\",\"resolvable\":false,\"resolved\":false,\"created_at\":\"2024-01-01T00:00:00Z\"}]}]"));
        when(client.getMergeRequestPipelines(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":5,\"sha\":\"sha\"}]"));
        when(client.getPipelineJobs(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":6,\"name\":\"test\",\"status\":\"failed\"}]"));
        when(client.getJobTrace(any(), anyString(), anyLong(), anyString()))
                .thenReturn(ResponseEntity.ok("line1\nline2"));
        when(client.replyToDiscussion(any(), anyString(), anyLong(), anyString(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201).body("{\"id\":7,\"created_at\":\"2024-01-02T00:00:00Z\"}"));
        when(client.createMergeRequestNote(any(), anyString(), anyLong(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201).body("{\"id\":8,\"created_at\":\"2024-01-02T00:00:00Z\"}"));

        GitLabApiService service = new GitLabApiService(client);
        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("g/r", 1L, "sha", "tok", "https://gitlab.com", false);
        assertThat(items).hasSize(2);
        PullRequestActivityItem thread = items.stream()
                .filter(item -> item.id().startsWith("thread:"))
                .findFirst()
                .orElseThrow();
        assertThat(thread.replies()).hasSize(1);
        assertThat(thread.state()).isEqualTo(PullRequestActivityItem.State.RESOLVED);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);

        PullRequestActivityItem check =
                service.getPullRequestActivityItem("g/r", 1L, "sha", "tok", "https://gitlab.com", "check:6");
        assertThat(check.isFailedCheck()).isTrue();

        assertThat(service.replyToPullRequestComment(
                                "g/r",
                                "tok",
                                "https://gitlab.com",
                                new PostPullRequestReplyCommand(1L, "d1", null, false, "ok"))
                        .commentId())
                .isEqualTo("7");
        assertThat(service.replyToPullRequestComment(
                                "g/r",
                                "tok",
                                "https://gitlab.com",
                                new PostPullRequestReplyCommand(1L, null, null, true, "ok"))
                        .commentId())
                .isEqualTo("8");
    }

    @Test
    void bitbucketParsesCommentsChecksAndReplies() {
        BitbucketApiClient client = mock(BitbucketApiClient.class);
        when(client.getPullRequestComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\":[{\"id\":1,\"user\":{\"display_name\":\"rev\"},"
                        + "\"content\":{\"raw\":\"fix\"},\"inline\":{\"path\":\"a.java\",\"to\":3},"
                        + "\"created_on\":\"2024-01-01T00:00:00Z\"}]}"));
        when(client.getPullRequestStatuses(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\":[{\"key\":\"build\",\"state\":\"FAILED\"}]}"));
        when(client.createPullRequestComment(anyString(), anyString(), anyLong(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201).body("{\"id\":2,\"created_on\":\"2024-01-02T00:00:00Z\"}"));

        BitbucketApiService service = new BitbucketApiService(client);
        List<PullRequestActivityItem> items = service.listPullRequestActivity("w", "r", 1L, "headsha", "tok", false);
        assertThat(items).hasSize(2);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);
        assertThat(service.replyToPullRequestComment(
                                "w", "r", "tok", new PostPullRequestReplyCommand(1L, null, "1", false, "ok"))
                        .commentId())
                .isEqualTo("2");
    }

    @Test
    void azureTreatsByDesignAndAbandonedThreadsAsResolved() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/project/_apis/git/repositories/repo/pullrequests/7/statuses", exchange -> {
            byte[] body = "{\"value\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/project/_apis/git/repositories/repo/pullrequests/7/threads", exchange -> {
            byte[] body = ("{\"value\":["
                            + "{\"id\":1,\"status\":\"byDesign\",\"comments\":[{\"id\":1,\"content\":\"by design\"}]},"
                            + "{\"id\":2,\"status\":\"abandoned\",\"comments\":[{\"id\":2,\"content\":\"abandoned\"}],"
                            + "\"threadContext\":{\"filePath\":\"/A.java\"}}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            HttpClient jdkClient = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            RestClient restClient = RestClient.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .requestFactory(new JdkClientHttpRequestFactory(jdkClient))
                    .build();
            AzureDevOpsApiClient httpClient = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                    .build()
                    .createClient(AzureDevOpsApiClient.class);
            AzureDevOpsApiService service = new AzureDevOpsApiService(httpClient);
            AzureDevOpsApiService.Coordinates coords = new AzureDevOpsApiService.Coordinates(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "org", "project", "repo");

            List<PullRequestActivityItem> items = service.listPullRequestActivity(coords, 7L, "token", false);

            assertThat(items).hasSize(2);
            assertThat(items).allMatch(item -> item.state() == PullRequestActivityItem.State.RESOLVED);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void azureParsesCommentsChecksAndReplies() {
        AzureDevOpsApiClient client = mock(AzureDevOpsApiClient.class);
        when(client.getPullRequestThreads(
                        any(), anyString(), anyString(), anyLong(), anyString(), nullable(String.class), anyString()))
                .thenReturn(ResponseEntity.ok("{\"value\":[{\"id\":1,\"status\":\"active\","
                        + "\"threadContext\":{\"filePath\":\"/a.java\",\"rightFileStart\":{\"line\":3}},"
                        + "\"comments\":[{\"id\":1,\"author\":{\"displayName\":\"rev\"},\"content\":\"fix\","
                        + "\"publishedDate\":\"2024-01-01T00:00:00Z\"}]}]}"));
        when(client.getPullRequestStatuses(
                        any(), anyString(), anyString(), anyLong(), anyString(), nullable(String.class), anyString()))
                .thenReturn(ResponseEntity.ok(
                        "{\"value\":[{\"id\":2,\"state\":\"failed\"," + "\"context\":{\"name\":\"build\"}}]}"));
        when(client.replyToThread(
                        any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), any(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"id\":3,\"publishedDate\":\"2024-01-02T00:00:00Z\"}"));
        when(client.createThread(any(), anyString(), anyString(), anyLong(), anyString(), any(), anyString()))
                .thenReturn(ResponseEntity.ok(
                        "{\"id\":4,\"comments\":[{\"id\":5," + "\"publishedDate\":\"2024-01-02T00:00:00Z\"}]}"));

        AzureDevOpsApiService service = new AzureDevOpsApiService(client);
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://dev.azure.com/org/project/_git/repo");
        List<PullRequestActivityItem> items = service.listPullRequestActivity(coords, 1L, "tok", false);
        assertThat(items).hasSize(2);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);
        assertThat(service.replyToPullRequestComment(
                                coords, "tok", new PostPullRequestReplyCommand(1L, "1", null, false, "ok"))
                        .commentId())
                .isEqualTo("3");
        assertThat(service.replyToPullRequestComment(
                                coords, "tok", new PostPullRequestReplyCommand(1L, null, null, true, "ok"))
                        .commentId())
                .isEqualTo("5");

        ArgumentCaptor<Map<String, Object>> bodyCaptor = ArgumentCaptor.forClass(java.util.Map.class);
        verify(client)
                .createThread(
                        any(), anyString(), anyString(), anyLong(), anyString(), bodyCaptor.capture(), anyString());
        Object comment = ((List<?>) bodyCaptor.getValue().get("comments")).getFirst();
        assertThat(comment).isNotSameAs(bodyCaptor.getValue());
    }

    @Test
    void checksStateWaitsForPendingChecksBeforeSettlingToFailed() {
        List<PullRequestActivityItem> mixed = List.of(
                checkItem("check:1", PullRequestActivityItem.State.FAILURE),
                checkItem("check:2", PullRequestActivityItem.State.PENDING));
        assertThat(PullRequestActivity.checksState(mixed))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.PENDING);

        List<PullRequestActivityItem> settled = List.of(
                checkItem("check:1", PullRequestActivityItem.State.FAILURE),
                checkItem("check:2", PullRequestActivityItem.State.FAILURE));
        assertThat(PullRequestActivity.checksState(settled))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);

        List<PullRequestActivityItem> unresolvedOnly = List.of(new PullRequestActivityItem(
                "thread:1",
                "rev",
                java.time.Instant.EPOCH,
                java.time.Instant.EPOCH,
                PullRequestActivityItem.State.RESOLVED,
                null,
                null,
                null,
                null,
                false,
                null,
                0,
                0,
                "",
                "",
                List.of(),
                List.of()));
        assertThat(PullRequestActivity.checksState(unresolvedOnly))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.NONE);
    }

    private static PullRequestActivityItem checkItem(String id, PullRequestActivityItem.State state) {
        return new PullRequestActivityItem(
                id,
                "ci",
                java.time.Instant.EPOCH,
                java.time.Instant.EPOCH,
                state,
                "build",
                null,
                null,
                null,
                false,
                null,
                0,
                0,
                "",
                "",
                List.of(),
                List.of());
    }

    @Test
    void gitHubChecksOnlySkipsDiscussionEndpoints() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"check_runs\":[{\"id\":30,\"name\":\"build\",\"status\":\"completed\",\"conclusion\":\"success\",\"output\":{}}]}"));
        when(client.getCombinedStatus(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"statuses\":[]}"));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());
        List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha", "tok", true);

        assertThat(items).extracting(PullRequestActivityItem::id).containsExactly("check:30");
        verify(client, never())
                .listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString());
        verify(client, never()).listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString());
        verify(client, never())
                .listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString());
    }

    @Test
    void reviewBotCheckSuccessIsExecutionOutcomeNotReviewVerdict() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":9001,\"user\":{\"login\":\"kilo-code-bot[bot]\"},"
                        + "\"body\":\"<!-- kilo-review -->\\n## Code Review Summary\\n**Status:** 17 Issues Found\","
                        + "\"created_at\":\"2024-01-01T00:00:00Z\",\"updated_at\":\"2024-01-02T00:00:00Z\"}]"));
        when(client.listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"check_runs\":["
                        + "{\"id\":4001,\"name\":\"Kilo Code Review\",\"status\":\"completed\","
                        + "\"conclusion\":\"success\","
                        + "\"output\":{\"summary\":\"Code review completed successfully.\"}},"
                        + "{\"id\":4002,\"name\":\"opt-in\",\"status\":\"completed\","
                        + "\"conclusion\":\"neutral\",\"output\":{}},"
                        + "{\"id\":4003,\"name\":\"stale-check\",\"status\":\"completed\","
                        + "\"conclusion\":\"stale\",\"output\":{}}]}"));
        when(client.getCombinedStatus(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"statuses\":[]}"));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());
        List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha", "tok", false);

        PullRequestActivityItem reviewCheck = items.stream()
                .filter(item -> item.id().equals("check:4001"))
                .findFirst()
                .orElseThrow();
        // The job ran successfully; this must not be read as "the review approved the PR".
        assertThat(reviewCheck.state()).isEqualTo(PullRequestActivityItem.State.SUCCESS);
        assertThat(reviewCheck.title()).isEqualTo("Kilo Code Review");

        PullRequestActivityItem reviewComment = items.stream()
                .filter(item -> item.id().equals("comment:9001"))
                .findFirst()
                .orElseThrow();
        assertThat(reviewComment.state()).isNull();
        assertThat(reviewComment.preview()).contains("17 Issues Found");

        assertThat(items.stream()
                        .filter(item -> item.id().equals("check:4002"))
                        .findFirst()
                        .orElseThrow()
                        .state())
                .isEqualTo(PullRequestActivityItem.State.SKIPPED);
        assertThat(items.stream()
                        .filter(item -> item.id().equals("check:4003"))
                        .findFirst()
                        .orElseThrow()
                        .state())
                .isEqualTo(PullRequestActivityItem.State.SKIPPED);

        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.PASSED);
    }

    @Test
    void azureStatusStatesMapNotSetAndSucceededWithIssues() {
        AzureDevOpsApiClient client = mock(AzureDevOpsApiClient.class);
        when(client.getPullRequestThreads(
                        any(), anyString(), anyString(), anyLong(), anyString(), nullable(String.class), anyString()))
                .thenReturn(ResponseEntity.ok("{\"value\":[]}"));
        when(client.getPullRequestStatuses(
                        any(), anyString(), anyString(), anyLong(), anyString(), nullable(String.class), anyString()))
                .thenReturn(
                        ResponseEntity.ok(
                                "{\"value\":["
                                        + "{\"id\":1,\"state\":\"notSet\",\"creationDate\":\"2024-01-02T03:04:05Z\",\"context\":{\"name\":\"opt-in\",\"genre\":\"policy\"}},"
                                        + "{\"id\":2,\"state\":\"succeededWithIssues\",\"context\":{\"name\":\"scan\",\"genre\":\"build\"}},"
                                        + "{\"id\":3,\"state\":\"notApplicable\",\"context\":{\"name\":\"skip\",\"genre\":\"build\"}}]}"));

        AzureDevOpsApiService service = new AzureDevOpsApiService(client);
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://dev.azure.com/org/project/_git/repo");
        List<PullRequestActivityItem> items = service.listPullRequestActivity(coords, 1L, "tok", true);

        assertThat(items).hasSize(3);
        PullRequestActivityItem optIn = items.stream()
                .filter(item -> item.id().equals("status:policy:opt-in"))
                .findFirst()
                .orElseThrow();
        assertThat(optIn.state()).isEqualTo(PullRequestActivityItem.State.SKIPPED);
        assertThat(optIn.updatedAt()).isEqualTo(Instant.parse("2024-01-02T03:04:05Z"));
        assertThat(items.stream()
                        .filter(item -> item.id().equals("status:build:scan"))
                        .findFirst()
                        .orElseThrow()
                        .state())
                .isEqualTo(PullRequestActivityItem.State.SUCCESS);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.PASSED);
    }

    @Test
    void gitLabPaginatesPipelineJobsAcrossMultiplePages() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getMergeRequestPipelines(any(), anyString(), anyLong(), eq(100), eq(1), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":5,\"sha\":\"sha\"}]"));
        StringBuilder jobsPageOne = new StringBuilder("[");
        for (int i = 0; i < 100; i++) {
            if (i > 0) {
                jobsPageOne.append(',');
            }
            jobsPageOne
                    .append("{\"id\":")
                    .append(100 + i)
                    .append(",\"name\":\"job-")
                    .append(i)
                    .append("\",\"status\":\"success\"}");
        }
        jobsPageOne.append(']');
        when(client.getPipelineJobs(any(), anyString(), eq(5L), eq(100), eq(1), anyString()))
                .thenReturn(ResponseEntity.ok(jobsPageOne.toString()));
        when(client.getPipelineJobs(any(), anyString(), eq(5L), eq(100), eq(2), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":999,\"name\":\"e2e\",\"status\":\"failed\"}]"));

        GitLabApiService service = new GitLabApiService(client);
        List<PullRequestActivityItem> items =
                service.listPullRequestActivity("g/r", 1L, "sha", "tok", "https://gitlab.com", true);

        assertThat(items).hasSize(101);
        assertThat(PullRequestActivity.checksState(items))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.FAILED);
        verify(client).getPipelineJobs(any(), anyString(), eq(5L), eq(100), eq(2), anyString());
    }

    @Test
    void checksStateIgnoresSkippedChecks() {
        assertThat(PullRequestActivity.checksState(
                        List.of(checkItem("check:1", PullRequestActivityItem.State.SKIPPED))))
                .isEqualTo(com.kratisai.controlplane.model.PrChecksState.NONE);
    }

    @Test
    void gitLabEncodesProjectPathExactlyOnceOverRestClient() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();
        GitLabApiClient client = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                .build()
                .createClient(GitLabApiClient.class);
        GitLabApiService service = new GitLabApiService(client);

        server.expect(requestTo("https://gitlab.example/api/v4/projects/group%2Frepo/merge_requests/7"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"iid\":7,\"web_url\":\"https://gitlab.example/group/repo/-/merge_requests/7\","
                                + "\"source_branch\":\"feat\",\"target_branch\":\"main\",\"state\":\"opened\",\"sha\":\"s1\"}",
                        MediaType.APPLICATION_JSON));

        var snap = service.getMergeRequest("group/repo", 7L, "tok", "https://gitlab.example");
        assertThat(snap).isNotNull();
        assertThat(snap.number()).isEqualTo(7L);
        server.verify();
    }

    @Test
    void gitHubFollows302JobLogRedirectWithoutAuthorizationAndIncludesReviews() throws Exception {
        AtomicReference<String> redirectedAuthHeader = new AtomicReference<>();
        HttpServer apiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer blobServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String blobUrl = "http://localhost:" + blobServer.getAddress().getPort() + "/logs/job-99";
        apiServer.createContext("/repos/o/r/actions/jobs/99/logs", exchange -> {
            exchange.getResponseHeaders().add("Location", blobUrl);
            exchange.sendResponseHeaders(302, -1);
        });
        apiServer.createContext("/repos/o/r/check-runs/99", exchange -> {
            byte[] body =
                    "{\"id\":99,\"name\":\"test\",\"status\":\"completed\",\"conclusion\":\"failure\",\"details_url\":\"https://github.com/o/r/actions/runs/12/job/99\",\"output\":{\"summary\":\"boom\",\"annotations_count\":0}}"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        apiServer.createContext("/repos/o/r/commits/sha1/check-runs", exchange -> {
            byte[] body =
                    "{\"check_runs\":[{\"id\":99,\"name\":\"test\",\"status\":\"completed\",\"conclusion\":\"failure\",\"details_url\":\"https://github.com/o/r/actions/runs/12/job/99\",\"output\":{}}]}"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        apiServer.createContext("/repos/o/r/commits/sha1/status", exchange -> {
            byte[] body = "{\"statuses\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        apiServer.createContext("/repos/o/r/pulls/1/comments", exchange -> {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        apiServer.createContext("/repos/o/r/issues/1/comments", exchange -> {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        apiServer.createContext("/repos/o/r/pulls/1/reviews", exchange -> {
            byte[] body =
                    "[{\"id\":55,\"user\":{\"login\":\"lead\"},\"body\":\"Please add tests\",\"state\":\"CHANGES_REQUESTED\",\"submitted_at\":\"2024-01-02T00:00:00Z\"}]"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        blobServer.createContext("/logs/job-99", exchange -> {
            redirectedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = "step 1\nFAILED: AssertionError\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        apiServer.start();
        blobServer.start();
        try {
            HttpClient httpClient = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            RestClient restClient = RestClient.builder()
                    .baseUrl("http://127.0.0.1:" + apiServer.getAddress().getPort())
                    .requestFactory(new JdkClientHttpRequestFactory(httpClient))
                    .build();
            GitHubApiClient client = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                    .build()
                    .createClient(GitHubApiClient.class);

            GitHubActionsLogFetcher fetcher = new GitHubActionsLogFetcher(
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build(),
                    "http://127.0.0.1:" + apiServer.getAddress().getPort());
            GitHubApiService service =
                    new GitHubApiService(client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), fetcher);
            List<PullRequestActivityItem> items = service.listPullRequestActivity("o", "r", 1L, "sha1", "tok", false);
            assertThat(items).hasSize(2);
            assertThat(items).anyMatch(item -> "Please add tests".equals(item.body()));

            PullRequestActivityItem check = service.getPullRequestActivityItem("o", "r", 1L, "sha1", "check:99", "tok");
            assertThat(check.isFailedCheck()).isTrue();

            try (InputStream log = service.openLogStream("o", "r", "check:99", "tok")) {
                assertThat(new String(log.readAllBytes(), StandardCharsets.UTF_8))
                        .contains("FAILED: AssertionError");
            }
            assertThat(redirectedAuthHeader.get()).isNull();
        } finally {
            apiServer.stop(0);
            blobServer.stop(0);
        }
    }

    @Test
    void gitHubStreamsTheFullJobLogThroughTheRedirectTarget() throws Exception {
        AtomicReference<String> blobAuth = new AtomicReference<>();
        AtomicInteger apiJobLogHits = new AtomicInteger();
        HttpServer apiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer blobServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String blobUrl = "http://localhost:" + blobServer.getAddress().getPort() + "/logs/job-99";
        apiServer.createContext("/repos/o/r/actions/jobs/99/logs", exchange -> {
            apiJobLogHits.incrementAndGet();
            exchange.getResponseHeaders().add("Location", blobUrl);
            exchange.sendResponseHeaders(302, -1);
        });
        apiServer.createContext("/repos/o/r/check-runs/99", exchange -> {
            byte[] body =
                    "{\"id\":99,\"name\":\"test\",\"status\":\"completed\",\"conclusion\":\"failure\",\"details_url\":\"https://github.com/o/r/actions/runs/12/job/99\",\"output\":{\"summary\":\"boom\"}}"
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        blobServer.createContext("/logs/job-99", exchange -> {
            blobAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = buildJobLog(500).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        apiServer.start();
        blobServer.start();
        try {
            HttpClient neverRedirect = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            GitHubActionsLogFetcher fetcher = new GitHubActionsLogFetcher(
                    neverRedirect, "http://127.0.0.1:" + apiServer.getAddress().getPort());
            GitHubApiClient client = gitHubClientPointingAt(apiServer, neverRedirect);

            GitHubApiService service =
                    new GitHubApiService(client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), fetcher);

            try (InputStream log = service.openLogStream("o", "r", "check:99", "tok")) {
                String text = new String(log.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(text).contains("line-000001: build step output");
                assertThat(text).endsWith("FAILED: AssertionError");
            }
            assertThat(apiJobLogHits.get()).isEqualTo(1);
            assertThat(blobAuth.get()).isNull();
        } finally {
            apiServer.stop(0);
            blobServer.stop(0);
        }
    }

    private static String buildJobLog(int lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= lines; i++) {
            sb.append(String.format("line-%06d: build step output%n", i));
        }
        sb.append("FAILED: AssertionError");
        return sb.toString();
    }

    private static GitHubApiClient gitHubClientPointingAt(HttpServer server, HttpClient httpClient) {
        RestClient restClient = RestClient.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .requestFactory(new JdkClientHttpRequestFactory(httpClient))
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient))
                .build()
                .createClient(GitHubApiClient.class);
    }

    @Test
    void gitHub403OnCheckRunsIsReportedAsPermissionDenied() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.listPullRequestReviewComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listIssueComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listPullRequestReviews(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.listCheckRuns(anyString(), anyString(), anyString(), anyInt(), anyInt(), anyString()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN,
                        "Forbidden",
                        null,
                        "{\"message\":\"Resource not accessible by integration\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());

        assertThatThrownBy(() -> service.listPullRequestActivity("o", "r", 1L, "sha", "tok", false))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("GitHub returned 403 Forbidden")
                .hasMessageContaining("Checks and Commit statuses read");
    }

    @Test
    void gitHub403OnReplyIsReportedAsPermissionDenied() {
        GitHubApiClient client = mock(GitHubApiClient.class);
        when(client.replyToReviewComment(anyString(), anyString(), anyLong(), anyLong(), any(), anyString()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN,
                        "Forbidden",
                        null,
                        "{\"message\":\"Resource not accessible by integration\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        GitHubApiService service = new GitHubApiService(
                client, mock(GitHubGraphQlClient.class), mock(GitHubAppConfig.class), new GitHubActionsLogFetcher());

        assertThatThrownBy(() -> service.replyToPullRequestComment(
                        "o", "r", new PostPullRequestReplyCommand(1L, null, "10", false, "ok"), "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("GitHub returned 403 Forbidden")
                .hasMessageContaining("Pull requests read & write");
    }

    @Test
    void gitLab403OnChecksIsReportedAsPermissionDenied() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getDiscussions(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[]"));
        when(client.getMergeRequestPipelines(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.FORBIDDEN,
                        "Forbidden",
                        null,
                        "{\"message\":\"insufficient_scope\"}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        GitLabApiService service = new GitLabApiService(client);

        assertThatThrownBy(() -> service.listPullRequestActivity("g/r", 1L, "sha", "tok", "https://gitlab.com", false))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("GitLab permission denied")
                .hasMessageContaining("api scope");
    }

    @Test
    void gitLabReplyWithCommentIdResolvesOwningDiscussion() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getDiscussions(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":\"other\",\"notes\":[{\"id\":7,\"body\":\"x\"}]},"
                        + "{\"id\":\"d9\",\"notes\":[{\"id\":55,\"body\":\"target\"}]}]"));
        when(client.replyToDiscussion(any(), anyString(), anyLong(), anyString(), any(), anyString()))
                .thenReturn(ResponseEntity.status(201).body("{\"id\":9,\"created_at\":\"2024-01-02T00:00:00Z\"}"));

        GitLabApiService service = new GitLabApiService(client);
        PullRequestReplyResult result = service.replyToPullRequestComment(
                "g/r", "tok", "https://gitlab.com", new PostPullRequestReplyCommand(1L, null, "55", false, "ok"));

        assertThat(result.commentId()).isEqualTo("9");
        verify(client).replyToDiscussion(any(), anyString(), eq(1L), eq("d9"), any(), anyString());
    }

    @Test
    void gitLabReplyWithUnknownCommentIdFailsWithClearError() {
        GitLabApiClient client = mock(GitLabApiClient.class);
        when(client.getDiscussions(any(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("[{\"id\":\"d1\",\"notes\":[{\"id\":7}]}]"));

        GitLabApiService service = new GitLabApiService(client);
        assertThatThrownBy(() -> service.replyToPullRequestComment(
                        "g/r",
                        "tok",
                        "https://gitlab.com",
                        new PostPullRequestReplyCommand(1L, null, "55", false, "ok")))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("no discussion containing comment id 55");
    }

    @Test
    void azureParsesCompositeThreadCommentIdAndBitbucketKeepsNestedReplies() {
        AzureDevOpsApiClient azureClient = mock(AzureDevOpsApiClient.class);
        when(azureClient.replyToThread(
                        any(), anyString(), anyString(), anyLong(), anyLong(), anyString(), any(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"id\": 9, \"publishedDate\": \"2024-01-02T00:00:00Z\"}"));
        AzureDevOpsApiService azureService = new AzureDevOpsApiService(azureClient);
        AzureDevOpsApiService.Coordinates coords =
                AzureDevOpsApiService.parse("https://dev.azure.com/org/project/_git/repo");

        PullRequestReplyResult reply = azureService.replyToPullRequestComment(
                coords, "tok", new PostPullRequestReplyCommand(1L, null, "12:34", false, "fixed"));
        assertThat(reply.commentId()).isEqualTo("9");
        verify(azureClient)
                .replyToThread(any(), anyString(), anyString(), eq(1L), eq(12L), anyString(), any(), anyString());

        BitbucketApiClient bbClient = mock(BitbucketApiClient.class);
        when(bbClient.getPullRequestComments(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\":["
                        + "{\"id\":1,\"user\":{\"display_name\":\"r1\"},\"content\":{\"raw\":\"root\"},\"created_on\":\"2024-01-01T00:00:00Z\"},"
                        + "{\"id\":2,\"parent\":{\"id\":1},\"user\":{\"display_name\":\"a\"},\"content\":{\"raw\":\"reply1\"},\"created_on\":\"2024-01-01T00:01:00Z\"},"
                        + "{\"id\":3,\"parent\":{\"id\":2},\"user\":{\"display_name\":\"r1\"},\"content\":{\"raw\":\"reply2\"},\"created_on\":\"2024-01-01T00:02:00Z\"}"
                        + "]}"));
        BitbucketApiService bbService = new BitbucketApiService(bbClient);
        when(bbClient.getPullRequestStatuses(anyString(), anyString(), anyLong(), anyInt(), anyInt(), anyString()))
                .thenReturn(ResponseEntity.ok("{\"values\":[]}"));
        List<PullRequestActivityItem> items = bbService.listPullRequestActivity("w", "r", 1L, "headsha", "tok", false);
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().replies()).hasSize(2);
    }
}
