package com.kratisai.controlplane.git.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.AzureDevOpsApiClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.UriBuilderFactory;
import org.springframework.web.util.UriUtils;

@Service
public class AzureDevOpsApiService {

    private static final Logger logger = LoggerFactory.getLogger(AzureDevOpsApiService.class);
    private static final int MAX_FILE_SIZE_BYTES = 1_000_000;
    private static final String API_VERSION = "7.1";

    private final HttpClient azureHttp = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final Pattern DEV_AZURE_COM_PATTERN =
            Pattern.compile("https://dev\\.azure\\.com/([^/]+)/([^/]+)/_git/([^/.]+)");
    private static final Pattern VISUALSTUDIO_COM_PATTERN =
            Pattern.compile("https://([^/.]+)\\.visualstudio\\.com/([^/]+)/_git/([^/.]+)");
    private static final Pattern SSH_DEV_AZURE_COM_PATTERN =
            Pattern.compile("git@ssh\\.dev\\.azure\\.com:v3/([^/]+)/([^/]+)/([^/.]+)");
    private static final Pattern SERVER_PATTERN = Pattern.compile("https://([^/]+)/(.+?)/_git/([^/.]+)");

    /** Parsed coordinates of an Azure DevOps repository URL. */
    public record Coordinates(
            /* API base URL, e.g. {@code https://dev.azure.com/myorg} (no trailing slash). */
            String apiBaseUrl, String organization, String project, String repository) {}

    private final AzureDevOpsApiClient azureDevOpsApiClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AzureDevOpsApiService(AzureDevOpsApiClient azureDevOpsApiClient) {
        this.azureDevOpsApiClient = azureDevOpsApiClient;
    }

    /**
     * Lists Git repositories for an organization, optionally scoped to a project.
     *
     * @param apiBaseUrl e.g. {@code https://dev.azure.com/myorg} or
     *     {@code https://myserver/tfs/DefaultCollection}
     */
    public List<RemoteRepositoryDto> listRepositories(String apiBaseUrl, String project, String token) {
        requireToken(token);
        UriBuilderFactory base = baseUriFactory(apiBaseUrl);

        try {
            ResponseEntity<String> response = project != null && !project.isBlank()
                    ? azureDevOpsApiClient.getProjectRepositories(base, project, API_VERSION, basic(token))
                    : azureDevOpsApiClient.getOrganizationRepositories(base, API_VERSION, basic(token));
            JsonNode root = objectMapper.readTree(response.getBody());
            List<RemoteRepositoryDto> repos = new ArrayList<>();
            JsonNode values = root.get("value");
            if (values != null && values.isArray()) {
                for (JsonNode repo : values) {
                    repos.add(toRemoteRepositoryDto(repo));
                }
            }
            return repos;
        } catch (Exception e) {
            logger.error("Failed to fetch repositories from Azure DevOps API", e);
            throw new RuntimeException("Failed to fetch available Azure DevOps repositories: " + e.getMessage(), e);
        }
    }

    public String readFile(Coordinates coords, String path, String branch, String token) {
        requireToken(token);
        String ref = branch != null && !branch.isBlank() ? branch : "main";

        ResponseEntity<String> response = azureDevOpsApiClient.getItem(
                baseUriFactory(coords.apiBaseUrl()),
                coords.project(),
                coords.repository(),
                path,
                ref,
                true,
                API_VERSION,
                basic(token));
        String body = response.getBody();
        if (body == null) {
            throw new IllegalStateException("Empty response from Azure DevOps Items API for " + path);
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_SIZE_BYTES) {
            throw new IllegalStateException("File too large (" + body.getBytes(StandardCharsets.UTF_8).length
                    + " bytes). Maximum is " + MAX_FILE_SIZE_BYTES);
        }
        return body;
    }

    public PullRequestResultDto createPullRequest(Coordinates coords, CreatePullRequestCommand command, String token) {
        requireToken(token);
        try {
            String headRef = command.headBranch().startsWith("refs/heads/")
                    ? command.headBranch()
                    : "refs/heads/" + command.headBranch();
            String baseRef = command.baseBranch().startsWith("refs/heads/")
                    ? command.baseBranch()
                    : "refs/heads/" + command.baseBranch();

            Map<String, Object> body = new HashMap<>();
            body.put("sourceRefName", headRef);
            body.put("targetRefName", baseRef);
            body.put("title", command.title());
            body.put("description", command.description());
            if (command.draft()) {
                body.put("isDraft", true);
            }

            ResponseEntity<String> response = azureDevOpsApiClient.createPullRequest(
                    baseUriFactory(coords.apiBaseUrl()),
                    coords.project(),
                    coords.repository(),
                    API_VERSION,
                    body,
                    basic(token));

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException(
                        "Azure DevOps PR creation failed with status: " + response.getStatusCode());
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            long prNumber = root.path("pullRequestId").asLong();
            String prUrl = root.path("_links")
                    .path("web")
                    .path("href")
                    .asText(root.path("url").asText(""));
            String headBranch = root.path("sourceRefName").asText(headRef);
            if (headBranch.startsWith("refs/heads/")) {
                headBranch = headBranch.substring("refs/heads/".length());
            }
            String baseBranch = root.path("targetRefName").asText(baseRef);
            if (baseBranch.startsWith("refs/heads/")) {
                baseBranch = baseBranch.substring("refs/heads/".length());
            }

            return new PullRequestResultDto(prNumber, prUrl, headBranch, baseBranch);
        } catch (Exception e) {
            logger.error(
                    "Failed to create Azure DevOps pull request for {}/{}", coords.project(), coords.repository(), e);
            throw new RuntimeException("Failed to create Azure DevOps pull request: " + e.getMessage(), e);
        }
    }

    public Optional<RemoteRepositoryDto> findRepository(String apiBaseUrl, String project, String name, String token) {
        requireToken(token);
        ResponseEntity<String> response;
        try {
            response = azureDevOpsApiClient.getRepository(
                    baseUriFactory(apiBaseUrl), project, name, API_VERSION, basic(token));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            throw e;
        }
        if (response.getStatusCode().value() == 404) {
            return Optional.empty();
        }
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException(
                    "Azure DevOps repository lookup failed with status: " + response.getStatusCode());
        }
        return Optional.of(toRemoteRepositoryDto(parseBody(response)));
    }

    public boolean repositoryHasCommits(String apiBaseUrl, String project, String name, String token) {
        requireToken(token);
        ResponseEntity<String> response = azureDevOpsApiClient.getCommits(
                baseUriFactory(apiBaseUrl), project, name, 1, API_VERSION, basic(token));
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException(
                    "Azure DevOps commit lookup failed with status: " + response.getStatusCode());
        }
        return parseBody(response).path("count").asInt(0) > 0;
    }

    public RemoteRepositoryDto createRepository(
            String apiBaseUrl, String project, CreateRepositoryCommand command, String token) {
        requireToken(token);
        Map<String, Object> body = new HashMap<>();
        body.put("name", command.name());
        body.put("project", Map.of("name", project));

        ResponseEntity<String> response = azureDevOpsApiClient.createRepository(
                baseUriFactory(apiBaseUrl), project, API_VERSION, body, basic(token));
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException(
                    "Azure DevOps repository creation failed with status: " + response.getStatusCode());
        }
        return toRemoteRepositoryDto(parseBody(response));
    }

    private static UriBuilderFactory baseUriFactory(String apiBaseUrl) {
        return new DefaultUriBuilderFactory(stripTrailingSlash(apiBaseUrl));
    }

    /** Azure DevOps signals more pages via an x-ms-continuationtoken response header. */
    private List<JsonNode> fetchAllPages(Function<String, ResponseEntity<String>> fetch) {
        List<JsonNode> all = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            ResponseEntity<String> response = fetch.apply(token);
            JsonNode values = parseBody(response).path("value");
            values.forEach(all::add);
            token = response.getHeaders().getFirst("x-ms-continuationtoken");
            if (token != null && token.isBlank()) {
                token = null;
            }
            pages++;
        } while (token != null && pages < 25);
        return all;
    }

    private JsonNode parseBody(ResponseEntity<String> response) {
        try {
            if (response.getBody() == null) {
                throw new IllegalStateException("Empty response from Azure DevOps API");
            }
            return objectMapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Azure DevOps API response: " + e.getMessage(), e);
        }
    }

    /** Parses an Azure DevOps repository URL (dev.azure.com, *.visualstudio.com, SSH, or server). */
    public static Coordinates parse(String repoUrl) {
        Objects.requireNonNull(repoUrl, "repoUrl");
        Matcher devAzureCom = DEV_AZURE_COM_PATTERN.matcher(repoUrl);
        if (devAzureCom.find()) {
            return new Coordinates(
                    "https://dev.azure.com/" + devAzureCom.group(1),
                    devAzureCom.group(1),
                    devAzureCom.group(2),
                    devAzureCom.group(3));
        }
        Matcher visualStudio = VISUALSTUDIO_COM_PATTERN.matcher(repoUrl);
        if (visualStudio.find()) {
            return new Coordinates(
                    "https://" + visualStudio.group(1) + ".visualstudio.com",
                    visualStudio.group(1),
                    visualStudio.group(2),
                    visualStudio.group(3));
        }
        Matcher ssh = SSH_DEV_AZURE_COM_PATTERN.matcher(repoUrl);
        if (ssh.find()) {
            return new Coordinates("https://dev.azure.com/" + ssh.group(1), ssh.group(1), ssh.group(2), ssh.group(3));
        }
        Matcher server = SERVER_PATTERN.matcher(repoUrl);
        if (server.find()) {
            String host = server.group(1);
            // rest is e.g. "DefaultCollection/myproject" or "tfs/DefaultCollection/myproject"
            String rest = server.group(2);
            int lastSlash = rest.lastIndexOf('/');
            String collectionPath = lastSlash >= 0 ? rest.substring(0, lastSlash) : rest;
            String project = lastSlash >= 0 ? rest.substring(lastSlash + 1) : rest;
            String organization = collectionPath.substring(collectionPath.lastIndexOf('/') + 1);
            return new Coordinates("https://" + host + "/" + collectionPath, organization, project, server.group(3));
        }
        throw new IllegalArgumentException("Unable to parse Azure DevOps repository URL: " + repoUrl);
    }

    private static String basic(String token) {
        return "Basic " + Base64.getEncoder().encodeToString((":" + token).getBytes(StandardCharsets.UTF_8));
    }

    private static void requireToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Azure DevOps access requires a token, but no token was provided");
        }
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Azure DevOps API base URL must not be blank");
        }
        String trimmed = url.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private RemoteRepositoryDto toRemoteRepositoryDto(JsonNode repo) {
        String name = repo.path("name").asText("");
        String project = repo.path("project").path("name").asText("");
        String displayName = project.isEmpty() ? name : project + "/" + name;
        String cloneUrl = repo.path("remoteUrl").asText("");
        String sshUrl = repo.path("sshUrl").asText("");
        String branch = "main";
        JsonNode defaultBranch = repo.path("defaultBranch");
        if (!defaultBranch.isMissingNode()
                && !defaultBranch.isNull()
                && !defaultBranch.asText("").isBlank()) {
            String ref = defaultBranch.asText();
            branch = ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
        }
        return new RemoteRepositoryDto(displayName, cloneUrl, sshUrl, branch);
    }

    public PullRequestSnapshot getPullRequest(Coordinates coords, long pullRequestId, String token) {
        requireToken(token);
        try {
            UriBuilderFactory uriFactory = baseUriFactory(coords.apiBaseUrl());
            ResponseEntity<String> response = azureDevOpsApiClient.getPullRequest(
                    uriFactory, coords.project(), coords.repository(), pullRequestId, API_VERSION, basic(token));
            return toPullRequestSnapshot(parseBody(response));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return null;
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied("Azure DevOps", "the Code (Read) permission", e);
            }
            throw new ProviderUnavailableException("Azure DevOps getPullRequest failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("Azure DevOps getPullRequest failed: " + e.getMessage(), e);
        }
    }

    public Optional<PullRequestSnapshot> findOpenPullRequestForHead(
            Coordinates coords, String headBranch, String token) {
        requireToken(token);
        try {
            UriBuilderFactory uriFactory = baseUriFactory(coords.apiBaseUrl());
            String sourceRef = headBranch.startsWith("refs/heads/") ? headBranch : "refs/heads/" + headBranch;
            ResponseEntity<String> response = azureDevOpsApiClient.listPullRequests(
                    uriFactory, coords.project(), coords.repository(), sourceRef, "active", API_VERSION, basic(token));
            JsonNode root = parseBody(response);
            JsonNode values = root.path("value");
            if (values.isArray() && !values.isEmpty()) {
                return Optional.of(toPullRequestSnapshot(values.get(0)));
            }
            return Optional.empty();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied("Azure DevOps", "the Code (Read) permission", e);
            }
            throw new ProviderUnavailableException(
                    "Azure DevOps findOpenPullRequestForHead failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException(
                    "Azure DevOps findOpenPullRequestForHead failed: " + e.getMessage(), e);
        }
    }

    public List<PullRequestActivityItem> listPullRequestActivity(
            Coordinates coords, long pullRequestId, String token, boolean checksOnly) {
        try {
            List<JsonNode> threadNodes = checksOnly
                    ? List.of()
                    : fetchAllPages(continuation -> azureDevOpsApiClient.getPullRequestThreads(
                            baseUriFactory(coords.apiBaseUrl()),
                            coords.project(),
                            coords.repository(),
                            pullRequestId,
                            API_VERSION,
                            continuation,
                            basic(token)));
            List<PullRequestActivityItem> items = new ArrayList<>();
            for (JsonNode thread : threadNodes) {
                JsonNode comments = thread.path("comments");
                if (!comments.isArray() || comments.isEmpty()) {
                    continue;
                }
                JsonNode context = thread.path("threadContext");
                boolean review = context.isObject() && !context.isEmpty();
                JsonNode first = comments.get(0);
                String status = thread.path("status").asText("");
                boolean resolved = "fixed".equalsIgnoreCase(status)
                        || "wontFix".equalsIgnoreCase(status)
                        || "closed".equalsIgnoreCase(status)
                        || "byDesign".equalsIgnoreCase(status)
                        || "abandoned".equalsIgnoreCase(status);
                Integer line = context.path("rightFileStart").path("line").isNumber()
                        ? context.path("rightFileStart").path("line").asInt()
                        : null;
                List<PullRequestActivityItem.Reply> replies = new ArrayList<>();
                for (int i = 1; i < comments.size(); i++) {
                    JsonNode comment = comments.get(i);
                    replies.add(new PullRequestActivityItem.Reply(
                            comment.path("author").path("displayName").asText("unknown"),
                            PullRequestActivity.parseInstant(comment, "publishedDate"),
                            comment.path("content").asText("")));
                }
                Instant created = PullRequestActivity.parseInstant(first, "publishedDate");
                Instant updated = PullRequestActivity.parseInstant(thread, "lastUpdatedDate");
                if (updated == null) {
                    updated = replies.stream()
                            .map(PullRequestActivityItem.Reply::createdAt)
                            .filter(java.util.Objects::nonNull)
                            .reduce(created, (a, b) -> a == null || b.isAfter(a) ? b : a);
                }
                String threadId = thread.path("id").asText("");
                items.add(PullRequestActivity.item(
                        (review ? "thread:" : "comment:") + threadId,
                        first.path("author").path("displayName").asText("unknown"),
                        created,
                        updated,
                        resolved ? PullRequestActivityItem.State.RESOLVED : null,
                        null,
                        null,
                        review ? context.path("filePath").asText(null) : null,
                        line,
                        false,
                        new PullRequestActivityItem.ReplyTarget(threadId, null, false),
                        replies.size(),
                        first.path("content").asText(""),
                        replies,
                        List.of()));
            }
            List<JsonNode> statusValues = fetchAllPages(continuation -> azureDevOpsApiClient.getPullRequestStatuses(
                    baseUriFactory(coords.apiBaseUrl()),
                    coords.project(),
                    coords.repository(),
                    pullRequestId,
                    API_VERSION,
                    continuation,
                    basic(token)));
            Map<String, JsonNode> latestByContext = new LinkedHashMap<>();
            for (JsonNode node : statusValues) {
                String contextName = node.path("context")
                        .path("name")
                        .asText(node.path("context").path("genre").asText("status"));
                String contextKey = node.path("context").path("genre").asText("") + ":" + contextName;
                JsonNode existing = latestByContext.get(contextKey);
                if (existing == null
                        || node.path("id").asLong(0) >= existing.path("id").asLong(0)) {
                    latestByContext.put(contextKey, node);
                }
            }
            for (JsonNode node : latestByContext.values()) {
                String contextName = node.path("context")
                        .path("name")
                        .asText(node.path("context").path("genre").asText("status"));
                String genre = node.path("context").path("genre").asText("");
                Instant created = PullRequestActivity.firstNonNull(
                        PullRequestActivity.parseInstant(node, "creationDate"),
                        PullRequestActivity.parseInstant(node, "createdDate"),
                        null);
                items.add(PullRequestActivity.item(
                        "status:" + genre + ":" + contextName,
                        node.path("createdBy").path("displayName").asText(null),
                        created,
                        created,
                        azureStatusState(node.path("state").asText("")),
                        contextName,
                        node.path("targetUrl").asText(null),
                        null,
                        null,
                        false,
                        null,
                        0,
                        node.path("description").asText(""),
                        List.of(),
                        List.of()));
            }
            items.addAll(discoverBuildItems(coords, pullRequestId, token));
            return items;
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied("Azure DevOps", "the Code (Read) permission", e);
            }
            throw new ProviderUnavailableException("Azure DevOps listPullRequestActivity failed: " + e.getMessage(), e);
        }
    }

    private static final String BUILD_ITEM_PREFIX = "check:build:";

    /** Best-effort: a missing Build (Read) scope only omits the check items, never the feed. */
    private List<PullRequestActivityItem> discoverBuildItems(Coordinates coords, long pullRequestId, String token) {
        try {
            PullRequestSnapshot pullRequest = getPullRequest(coords, pullRequestId, token);
            if (pullRequest == null || pullRequest.headBranch().isBlank()) {
                return List.of();
            }
            ResponseEntity<String> response = azureDevOpsApiClient.listBuilds(
                    baseUriFactory(coords.apiBaseUrl()),
                    coords.project(),
                    coords.repository(),
                    "refs/heads/" + pullRequest.headBranch(),
                    API_VERSION,
                    basic(token));
            List<PullRequestActivityItem> items = new ArrayList<>();
            JsonNode builds = parseBody(response).path("value");
            for (JsonNode build : builds) {
                items.add(toBuildItem(build));
            }
            return items;
        } catch (Exception e) {
            logger.debug("Azure Pipelines build discovery failed for pull request {}", pullRequestId, e);
            return List.of();
        }
    }

    private static PullRequestActivityItem toBuildItem(JsonNode build) {
        String status = build.path("status").asText("");
        String result = build.path("result").asText("");
        PullRequestActivityItem.State state;
        if (!"completed".equalsIgnoreCase(status)) {
            state = PullRequestActivityItem.State.PENDING;
        } else {
            state = "succeeded".equalsIgnoreCase(result)
                    ? PullRequestActivityItem.State.SUCCESS
                    : PullRequestActivityItem.State.FAILURE;
        }
        Instant created = instantOr(build, "queueTime", null);
        Instant updated = instantOr(build, "finishTime", created);
        return PullRequestActivity.item(
                BUILD_ITEM_PREFIX + build.path("id").asLong(),
                build.path("requestedBy").path("displayName").asText(null),
                created,
                updated,
                state,
                build.path("definition").path("name").asText("build") + " #"
                        + build.path("buildNumber").asText(""),
                build.path("_links").path("web").path("href").asText(null),
                null,
                null,
                false,
                null,
                0,
                "",
                List.of(),
                List.of());
    }

    private static Instant instantOr(JsonNode node, String field, Instant fallback) {
        try {
            Instant parsed = PullRequestActivity.parseInstant(node, field);
            return parsed != null ? parsed : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    public PullRequestActivityItem getPullRequestActivityItem(
            Coordinates coords, long pullRequestId, String itemId, String token) {
        return listPullRequestActivity(coords, pullRequestId, token, false).stream()
                .filter(candidate -> candidate.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new ProviderUnavailableException("Pull request activity item not found: " + itemId));
    }

    /** Resolves the failed-task (or last) build log and opens its byte stream. */
    public InputStream openBuildLogStream(Coordinates coords, String itemId, String token) {
        long buildId = Long.parseLong(itemId.substring(BUILD_ITEM_PREFIX.length()));
        UriBuilderFactory uriFactory = baseUriFactory(coords.apiBaseUrl());
        Long logId = failedTimelineLogId(uriFactory, coords, buildId, token);
        if (logId == null) {
            logId = lastBuildLogId(uriFactory, coords, buildId, token);
        }
        if (logId == null) {
            return null;
        }
        return azureLogStream(
                coords.apiBaseUrl() + "/"
                        + UriUtils.encodePathSegment(coords.project(), StandardCharsets.UTF_8)
                        + "/_apis/build/builds/" + buildId + "/logs/" + logId + "?api-version=" + API_VERSION,
                token);
    }

    /** Streams an Azure DevOps REST endpoint directly; a missing auth header fails closed. */
    private InputStream azureLogStream(String url, String token) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", basic(token))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<InputStream> response = azureHttp.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status == 429) {
                response.body().close();
                throw ProviderUnavailableException.rateLimited("Azure DevOps", null);
            }
            if (status == 401 || status == 403) {
                response.body().close();
                throw ProviderUnavailableException.permissionDenied(
                        "Azure DevOps", "the Build (Read) permission", null);
            }
            if (status != 200) {
                response.body().close();
                return null;
            }
            return response.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ProviderUnavailableException("Azure Pipelines log stream failed: " + e.getMessage(), e);
        }
    }

    private Long failedTimelineLogId(UriBuilderFactory uriFactory, Coordinates coords, long buildId, String token) {
        ResponseEntity<String> response = requireOk(() -> azureDevOpsApiClient.getBuildTimeline(
                uriFactory, coords.project(), buildId, API_VERSION, basic(token)));
        if (response == null || response.getBody() == null) {
            return null;
        }
        JsonNode records = parseBody(response).path("records");
        for (JsonNode record : records) {
            if (!"failed".equalsIgnoreCase(record.path("result").asText(""))) {
                continue;
            }
            Long logId = logReferenceId(record.path("log"));
            if (logId != null) {
                return logId;
            }
        }
        return null;
    }

    private Long lastBuildLogId(UriBuilderFactory uriFactory, Coordinates coords, long buildId, String token) {
        ResponseEntity<String> response = requireOk(() ->
                azureDevOpsApiClient.listBuildLogs(uriFactory, coords.project(), buildId, API_VERSION, basic(token)));
        if (response == null || response.getBody() == null) {
            return null;
        }
        JsonNode logs = parseBody(response).path("value");
        if (!logs.isArray() || logs.isEmpty()) {
            return null;
        }
        return logReferenceId(logs.get(logs.size() - 1));
    }

    /** Runs a client call whose 4xx/5xx surface as exceptions: 404 -> null, 403/429 -> mapped, else 502. */
    private ResponseEntity<String> requireOk(Supplier<ResponseEntity<String>> call) {
        try {
            ResponseEntity<String> response = call.get();
            return response.getStatusCode().is2xxSuccessful() ? response : null;
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status == 404) {
                return null;
            }
            if (status == 403 || status == 429) {
                throw status == 403
                        ? ProviderUnavailableException.permissionDenied(
                                "Azure DevOps", "the Build (Read) permission", e)
                        : ProviderUnavailableException.rateLimited("Azure DevOps", e);
            }
            throw new ProviderUnavailableException("Azure DevOps log lookup failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("Azure DevOps log lookup failed: " + e.getMessage(), e);
        }
    }

    private static Long logReferenceId(JsonNode log) {
        if (log.isMissingNode() || log.isNull()) {
            return null;
        }
        JsonNode id = log.path("id");
        if (id.isNumber() && id.asInt() > 0) {
            return (long) id.asInt();
        }
        String url = log.path("url").asText("");
        int question = url.indexOf('?');
        if (question >= 0) {
            url = url.substring(0, question);
        }
        int lastSlash = url.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash == url.length() - 1) {
            return null;
        }
        try {
            return Long.parseLong(url.substring(lastSlash + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public PullRequestReplyResult replyToPullRequestComment(
            Coordinates coords, String token, PostPullRequestReplyCommand command) {
        try {
            Map<String, Object> comment = new HashMap<>();
            comment.put("content", command.body());
            comment.put("commentType", 1);
            ResponseEntity<String> response;
            if (command.generalComment()) {
                Map<String, Object> thread = new HashMap<>();
                thread.put("comments", List.of(comment));
                thread.put("status", "active");
                response = azureDevOpsApiClient.createThread(
                        baseUriFactory(coords.apiBaseUrl()),
                        coords.project(),
                        coords.repository(),
                        command.prNumber(),
                        API_VERSION,
                        thread,
                        basic(token));
            } else {
                long threadId = parseAzureThreadId(command);
                response = azureDevOpsApiClient.replyToThread(
                        baseUriFactory(coords.apiBaseUrl()),
                        coords.project(),
                        coords.repository(),
                        command.prNumber(),
                        threadId,
                        API_VERSION,
                        comment,
                        basic(token));
            }
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new ProviderUnavailableException(
                        "Azure DevOps reply failed with status: " + response.getStatusCode());
            }
            JsonNode root = parseBody(response);
            JsonNode created =
                    root.path("comments").isArray() ? root.path("comments").get(0) : root;
            return new PullRequestReplyResult(
                    created.path("id").asText(""), null, PullRequestActivity.parseInstant(created, "publishedDate"));
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied(
                        "Azure DevOps", "the Pull Request Threads (Read & Write) permission", e);
            }
            throw new ProviderUnavailableException("Azure DevOps reply failed: " + e.getMessage(), e);
        }
    }

    private static long parseAzureThreadId(PostPullRequestReplyCommand command) {
        String raw =
                command.threadId() != null && !command.threadId().isBlank() ? command.threadId() : command.commentId();
        if (raw == null || raw.isBlank()) {
            throw new ProviderUnavailableException("Azure DevOps thread reply requires threadId or commentId");
        }
        String trimmed = raw.trim();
        int colon = trimmed.indexOf(':');
        String candidate = colon >= 0 ? trimmed.substring(0, colon) : trimmed;
        try {
            return Long.parseLong(candidate);
        } catch (NumberFormatException e) {
            throw new ProviderUnavailableException("Invalid Azure DevOps thread id: " + raw, e);
        }
    }

    private static PullRequestActivityItem.State azureStatusState(String state) {
        return switch (state.toLowerCase(Locale.ROOT)) {
            case "succeeded", "succeededwithissues" -> PullRequestActivityItem.State.SUCCESS;
            case "failed", "error" -> PullRequestActivityItem.State.FAILURE;
            case "pending" -> PullRequestActivityItem.State.PENDING;
            case "notapplicable", "notset" -> PullRequestActivityItem.State.SKIPPED;
            default -> PullRequestActivityItem.State.PENDING;
        };
    }

    private PullRequestSnapshot toPullRequestSnapshot(JsonNode node) {
        long number = node.path("pullRequestId").asLong();
        String statusStr = node.path("status").asText("");
        PullRequestSnapshot.PullRequestState state;
        if ("completed".equalsIgnoreCase(statusStr)) {
            state = PullRequestSnapshot.PullRequestState.MERGED;
        } else if ("abandoned".equalsIgnoreCase(statusStr)) {
            state = PullRequestSnapshot.PullRequestState.CLOSED;
        } else {
            state = PullRequestSnapshot.PullRequestState.OPEN;
        }
        String url = node.path("url").asText("");
        JsonNode links = node.path("_links").path("web");
        if (!links.isMissingNode() && links.has("href")) {
            url = links.path("href").asText();
        }
        String headBranch = node.path("sourceRefName").asText("");
        if (headBranch.startsWith("refs/heads/")) {
            headBranch = headBranch.substring("refs/heads/".length());
        }
        String baseBranch = node.path("targetRefName").asText("");
        if (baseBranch.startsWith("refs/heads/")) {
            baseBranch = baseBranch.substring("refs/heads/".length());
        }
        String headSha = node.path("lastMergeSourceCommit").path("commitId").asText("");
        Instant mergedAt = state == PullRequestSnapshot.PullRequestState.MERGED
                ? PullRequestActivity.parseInstant(node, "closedDate")
                : null;
        return new PullRequestSnapshot(number, state, url, headBranch, baseBranch, headSha, mergedAt);
    }
}
