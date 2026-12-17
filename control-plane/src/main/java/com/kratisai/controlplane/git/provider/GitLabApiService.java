package com.kratisai.controlplane.git.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.GitLabApiClient;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.util.DefaultUriBuilderFactory;
import org.springframework.web.util.UriBuilderFactory;

@Service
public class GitLabApiService {

    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 25;

    private static final Logger logger = LoggerFactory.getLogger(GitLabApiService.class);
    private static final int MAX_FILE_SIZE_BYTES = 1_000_000;
    private static final Pattern GITLAB_URL_PATTERN =
            Pattern.compile("(?:https?://|git@)([^:/]+)[:/](.+?)(?:\\.git)?$");

    private final GitLabApiClient gitLabApiClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient gitLabHttp = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public GitLabApiService(GitLabApiClient gitLabApiClient) {
        this.gitLabApiClient = gitLabApiClient;
    }

    public List<RemoteRepositoryDto> listAvailableRepositories(String token, String baseUrl) {
        if (token == null || token.isEmpty()) {
            return List.of();
        }

        try {
            ResponseEntity<String> response =
                    gitLabApiClient.getProjects(baseUriFactory(baseUrl), true, true, 100, token);

            JsonNode root = objectMapper.readTree(response.getBody());
            List<RemoteRepositoryDto> repos = new ArrayList<>();

            if (root.isArray()) {
                for (JsonNode project : root) {
                    String name = project.has("path_with_namespace")
                            ? project.get("path_with_namespace").asText()
                            : project.get("name").asText();
                    String httpUrl = project.has("http_url_to_repo")
                            ? project.get("http_url_to_repo").asText()
                            : "";
                    String sshUrl = project.has("ssh_url_to_repo")
                            ? project.get("ssh_url_to_repo").asText()
                            : "";
                    String branch = project.has("default_branch")
                                    && !project.get("default_branch").isNull()
                            ? project.get("default_branch").asText()
                            : "main";
                    repos.add(new RemoteRepositoryDto(name, httpUrl, sshUrl, branch));
                }
            }
            return repos;
        } catch (Exception e) {
            logger.error("Failed to fetch repositories from GitLab API", e);
            throw new RuntimeException("Failed to fetch available GitLab repositories: " + e.getMessage(), e);
        }
    }

    /**
     * Reads a single file via the Repository Files API ({@code raw} endpoint). The project is
     * identified by its URL-encoded namespace path (e.g. {@code group%2Fsubgroup%2Frepo}).
     *
     * @param projectPath the full namespace path of the project
     * @param path the file path within the repository
     * @param branch the ref (branch or commit) to read from
     * @param token a GitLab PAT with {@code read_api}/{@code read_repository} scope
     * @param baseUrl the GitLab instance base URL (e.g. {@code https://gitlab.com})
     */
    public String readFile(String projectPath, String path, String branch, String token, String baseUrl) {
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("GitLab file read requires a token, but no token was provided");
        }
        String ref = branch != null && !branch.isBlank() ? branch : "HEAD";

        ResponseEntity<String> response =
                gitLabApiClient.getRawFile(baseUriFactory(baseUrl), projectPath, path, ref, token);
        String body = response.getBody();
        if (body == null) {
            throw new IllegalStateException("Empty response from GitLab raw file API for " + path);
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_SIZE_BYTES) {
            throw new IllegalStateException("File too large (" + body.getBytes(StandardCharsets.UTF_8).length
                    + " bytes). Maximum is " + MAX_FILE_SIZE_BYTES);
        }
        return body;
    }

    public PullRequestResultDto createPullRequest(
            String projectPath, CreatePullRequestCommand command, String token, String baseUrl) {
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("GitLab PR creation requires a token, but no token was provided");
        }
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("source_branch", command.headBranch());
            body.put("target_branch", command.baseBranch());
            String title = command.draft() && !command.title().startsWith("Draft:")
                    ? "Draft: " + command.title()
                    : command.title();
            body.put("title", title);
            body.put("description", command.description());

            ResponseEntity<String> response =
                    gitLabApiClient.createMergeRequest(baseUriFactory(baseUrl), projectPath, body, token);

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException("GitLab MR creation failed with status: " + response.getStatusCode());
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            long prNumber = root.path("iid").asLong();
            String prUrl = root.path("web_url").asText("");
            String headBranch = root.path("source_branch").asText(command.headBranch());
            String baseBranch = root.path("target_branch").asText(command.baseBranch());

            return new PullRequestResultDto(prNumber, prUrl, headBranch, baseBranch);
        } catch (Exception e) {
            logger.error("Failed to create GitLab merge request for {}", projectPath, e);
            throw new RuntimeException("Failed to create GitLab merge request: " + e.getMessage(), e);
        }
    }

    /**
     * Extracts the project namespace path from a GitLab repository URL, e.g.
     * {@code https://gitlab.com/group/subgroup/repo.git} → {@code group/subgroup/repo}.
     */
    public static String extractProjectPath(String repoUrl) {
        Matcher matcher = GITLAB_URL_PATTERN.matcher(Objects.requireNonNull(repoUrl, "repoUrl"));
        if (matcher.find()) {
            return matcher.group(2);
        }
        throw new IllegalArgumentException("Unable to extract project path from repository URL: " + repoUrl);
    }

    /**
     * Extracts the GitLab instance base URL from a repository URL, e.g.
     * {@code https://gitlab.com/group/repo.git} → {@code https://gitlab.com} and
     * {@code git@gitlab.mycompany.com:group/repo.git} → {@code https://gitlab.mycompany.com}.
     */
    public static String extractBaseUrl(String repoUrl) {
        Matcher matcher = GITLAB_URL_PATTERN.matcher(Objects.requireNonNull(repoUrl, "repoUrl"));
        if (matcher.find()) {
            return "https://" + matcher.group(1);
        }
        throw new IllegalArgumentException("Unable to extract base URL from repository URL: " + repoUrl);
    }

    /** Resolves the authenticated PAT user's username, used as the personal namespace. */
    public String getAuthenticatedUsername(String token, String baseUrl) {
        ResponseEntity<String> response = gitLabApiClient.getUser(baseUriFactory(baseUrl), token);
        String username = parse(response).path("username").asText("");
        if (username.isEmpty()) {
            throw new IllegalStateException("GitLab user response did not include a username");
        }
        return username;
    }

    public long getGroupId(String group, String token, String baseUrl) {
        ResponseEntity<String> response = gitLabApiClient.getGroup(baseUriFactory(baseUrl), group, token);
        long id = parse(response).path("id").asLong(0);
        if (id == 0) {
            throw new IllegalStateException("GitLab group response did not include an id for " + group);
        }
        return id;
    }

    public Optional<RemoteRepositoryDto> findProject(String projectPath, String token, String baseUrl) {
        ResponseEntity<String> response;
        try {
            response = gitLabApiClient.getProject(baseUriFactory(baseUrl), projectPath, token);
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
            throw new IllegalStateException("GitLab project lookup failed with status: " + response.getStatusCode());
        }
        return Optional.of(toRemoteRepositoryDto(parse(response)));
    }

    public boolean projectHasCommits(String projectPath, String token, String baseUrl) {
        ResponseEntity<String> response = gitLabApiClient.getCommits(baseUriFactory(baseUrl), projectPath, 1, token);
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException("GitLab commit lookup failed with status: " + response.getStatusCode());
        }
        JsonNode commits = parse(response);
        return commits.isArray() && !commits.isEmpty();
    }

    public RemoteRepositoryDto createRepository(
            Long namespaceId, CreateRepositoryCommand command, String token, String baseUrl) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", command.name());
        body.put("path", command.name());
        body.put("visibility", command.visibility().name().toLowerCase(Locale.ROOT));
        body.put("default_branch", command.defaultBranch());
        body.put("initialize_with_readme", false);
        if (namespaceId != null) {
            body.put("namespace_id", namespaceId);
        }

        ResponseEntity<String> response = gitLabApiClient.createProject(baseUriFactory(baseUrl), body, token);
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException("GitLab project creation failed with status: " + response.getStatusCode());
        }
        return toRemoteRepositoryDto(parse(response));
    }

    private static UriBuilderFactory baseUriFactory(String baseUrl) {
        return new DefaultUriBuilderFactory(Objects.requireNonNull(baseUrl, "baseUrl"));
    }

    private RemoteRepositoryDto toRemoteRepositoryDto(JsonNode project) {
        String name = project.has("path_with_namespace")
                ? project.get("path_with_namespace").asText()
                : project.path("name").asText("");
        String httpUrl = project.path("http_url_to_repo").asText("");
        String sshUrl = project.path("ssh_url_to_repo").asText("");
        String branch = project.hasNonNull("default_branch")
                ? project.get("default_branch").asText()
                : "main";
        return new RemoteRepositoryDto(name, httpUrl, sshUrl, branch);
    }

    public PullRequestSnapshot getMergeRequest(String projectPath, long iid, String token, String baseUrl) {
        try {
            UriBuilderFactory uriFactory = new DefaultUriBuilderFactory(baseUrl);
            ResponseEntity<String> response = gitLabApiClient.getMergeRequest(uriFactory, projectPath, iid, token);
            return toPullRequestSnapshot(parse(response));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return null;
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied("GitLab", "the api scope", e);
            }
            throw new ProviderUnavailableException("GitLab getMergeRequest failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("GitLab getMergeRequest failed: " + e.getMessage(), e);
        }
    }

    public Optional<PullRequestSnapshot> findOpenMergeRequestForHead(
            String projectPath, String headBranch, String token, String baseUrl) {
        try {
            UriBuilderFactory uriFactory = new DefaultUriBuilderFactory(baseUrl);
            ResponseEntity<String> response =
                    gitLabApiClient.listMergeRequests(uriFactory, projectPath, headBranch, "opened", token);
            JsonNode root = parse(response);
            if (root.isArray() && !root.isEmpty()) {
                return Optional.of(toPullRequestSnapshot(root.get(0)));
            }
            return Optional.empty();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied("GitLab", "the api scope", e);
            }
            throw new ProviderUnavailableException("GitLab findOpenMergeRequestForHead failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("GitLab findOpenMergeRequestForHead failed: " + e.getMessage(), e);
        }
    }

    public List<PullRequestActivityItem> listPullRequestActivity(
            String projectPath, long iid, String headSha, String token, String baseUrl, boolean checksOnly) {
        try {
            UriBuilderFactory uriFactory = new DefaultUriBuilderFactory(baseUrl);
            List<PullRequestActivityItem> items = new ArrayList<>();
            JsonNode discussions = checksOnly ? null : fetchAllDiscussions(uriFactory, projectPath, iid, token);
            for (JsonNode discussion : discussions == null ? List.<JsonNode>of() : discussions) {
                List<JsonNode> notes = new ArrayList<>();
                discussion.path("notes").forEach(notes::add);
                if (notes.isEmpty()) {
                    continue;
                }
                JsonNode first = notes.getFirst();
                boolean review = notes.stream()
                        .anyMatch(note -> note.path("position").isObject()
                                && !note.path("position").isEmpty());
                boolean outdated = review
                        && first.path("position").isObject()
                        && first.path("position").path("new_line").isNull()
                        && first.path("position").path("old_line").isNull();
                boolean resolved = notes.stream()
                                .filter(note -> note.path("resolvable").asBoolean(false))
                                .allMatch(note -> note.path("resolved").asBoolean(false))
                        && notes.stream()
                                .anyMatch(note -> note.path("resolvable").asBoolean(false));
                JsonNode position = first.path("position");
                Instant created = PullRequestActivity.parseInstant(first, "created_at");
                Instant updated = notes.stream()
                        .map(note -> PullRequestActivity.parseInstant(note, "updated_at"))
                        .filter(java.util.Objects::nonNull)
                        .reduce(created, (a, b) -> a != null && b.isAfter(a) ? b : a);
                List<PullRequestActivityItem.Reply> replies = notes.stream()
                        .skip(1)
                        .map(note -> new PullRequestActivityItem.Reply(
                                note.path("author").path("name").asText("unknown"),
                                PullRequestActivity.parseInstant(note, "created_at"),
                                note.path("body").asText("")))
                        .toList();
                String webBase = baseUrl.replaceAll("/+$", "") + "/" + projectPath + "/-/merge_requests/" + iid;
                items.add(PullRequestActivity.item(
                        "thread:" + discussion.path("id").asText(""),
                        first.path("author").path("name").asText("unknown"),
                        created,
                        updated != null ? updated : created,
                        resolved ? PullRequestActivityItem.State.RESOLVED : null,
                        null,
                        webBase + "#discussion_" + discussion.path("id").asText(""),
                        position.isObject() ? position.path("new_path").asText(null) : null,
                        position.isObject() && position.path("new_line").isNumber()
                                ? position.path("new_line").asInt()
                                : null,
                        outdated,
                        new PullRequestActivityItem.ReplyTarget(
                                discussion.path("id").asText(""), null, false),
                        replies.size(),
                        first.path("body").asText(""),
                        replies,
                        List.of()));
            }
            JsonNode pipelines = fetchAllGitLabPages(page ->
                    gitLabApiClient.getMergeRequestPipelines(uriFactory, projectPath, iid, PAGE_SIZE, page, token));
            JsonNode pipeline = null;
            for (JsonNode candidate : pipelines) {
                if (headSha == null
                        || headSha.isBlank()
                        || headSha.equals(candidate.path("sha").asText(""))) {
                    pipeline = candidate;
                    break;
                }
            }
            if (pipeline != null) {
                long pipelineId = pipeline.path("id").asLong();
                JsonNode jobs = fetchAllGitLabPages(page ->
                        gitLabApiClient.getPipelineJobs(uriFactory, projectPath, pipelineId, PAGE_SIZE, page, token));
                for (JsonNode job : jobs) {
                    Instant created = PullRequestActivity.parseInstant(job, "created_at");
                    Instant updated = PullRequestActivity.firstNonNull(
                            PullRequestActivity.parseInstant(job, "finished_at"),
                            PullRequestActivity.parseInstant(job, "started_at"),
                            created);
                    String failureReason = job.path("failure_reason").isNull()
                                    || job.path("failure_reason").isMissingNode()
                            ? ""
                            : job.path("failure_reason").asText("");
                    items.add(PullRequestActivity.item(
                            "check:" + job.path("id").asText(""),
                            job.path("user").path("name").asText(null),
                            created,
                            updated,
                            gitlabJobState(job.path("status").asText("")),
                            job.path("name").asText("job"),
                            job.path("web_url").asText(null),
                            null,
                            null,
                            false,
                            null,
                            0,
                            failureReason,
                            List.of(),
                            List.of()));
                }
            }
            return items;
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied("GitLab", "the api scope", e);
            }
            throw new ProviderUnavailableException("GitLab listPullRequestActivity failed: " + e.getMessage(), e);
        }
    }

    public PullRequestActivityItem getPullRequestActivityItem(
            String projectPath, long iid, String headSha, String token, String baseUrl, String itemId) {
        return listPullRequestActivity(projectPath, iid, headSha, token, baseUrl, false).stream()
                .filter(candidate -> candidate.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new ProviderUnavailableException("Activity item not found: " + itemId));
    }

    public InputStream openJobLogStream(String projectPath, String itemId, String token, String baseUrl) {
        long jobId = Long.parseLong(itemId.substring("check:".length()));
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v4/projects/"
                            + URLEncoder.encode(projectPath, StandardCharsets.UTF_8) + "/jobs/" + jobId + "/trace"))
                    .header("PRIVATE-TOKEN", token)
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            // NEVER: PRIVATE-TOKEN must not be replayed to a redirect target; follow only the
            // same instance's own redirects with the header intact.
            HttpResponse<InputStream> response = gitLabHttp.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 302 || response.statusCode() == 301) {
                String location = response.headers().firstValue("Location").orElse("");
                response.body().close();
                URI redirect = parseSameOriginRedirect(request.uri(), location);
                if (redirect == null) {
                    return null;
                }
                response = gitLabHttp.send(
                        HttpRequest.newBuilder()
                                .uri(redirect)
                                .header("PRIVATE-TOKEN", token)
                                .timeout(Duration.ofSeconds(30))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofInputStream());
            }
            int status = response.statusCode();
            if (status == 403 || status == 429) {
                response.body().close();
                throw ProviderUnavailableException.permissionDenied("GitLab", "the api scope", null);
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
            throw new ProviderUnavailableException("GitLab job log stream failed: " + e.getMessage(), e);
        }
    }

    public PullRequestReplyResult replyToPullRequestComment(
            String projectPath, String token, String baseUrl, PostPullRequestReplyCommand command) {
        try {
            UriBuilderFactory uriFactory = new DefaultUriBuilderFactory(baseUrl);
            Map<String, Object> body = new HashMap<>();
            body.put("body", command.body());
            ResponseEntity<String> response;
            if (command.generalComment()) {
                response = gitLabApiClient.createMergeRequestNote(
                        uriFactory, projectPath, command.prNumber(), body, token);
            } else {
                String discussionId = command.threadId();
                if (discussionId == null || discussionId.isBlank()) {
                    if (command.commentId() == null || command.commentId().isBlank()) {
                        throw new ProviderUnavailableException("GitLab reply requires threadId or commentId");
                    }
                    discussionId = resolveDiscussionId(
                            projectPath, command.prNumber(), command.commentId().trim(), token, baseUrl);
                }
                response = gitLabApiClient.replyToDiscussion(
                        uriFactory, projectPath, command.prNumber(), discussionId, body, token);
            }
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new ProviderUnavailableException("GitLab reply failed with status: " + response.getStatusCode());
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            return new PullRequestReplyResult(
                    root.path("id").asText(""), null, PullRequestActivity.parseInstant(root, "created_at"));
        } catch (ProviderUnavailableException e) {
            throw e;
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied("GitLab", "the api scope", e);
            }
            throw new ProviderUnavailableException("GitLab reply failed: " + e.getMessage(), e);
        }
    }

    /** Fetches every page up to {@link #MAX_PAGES}; GitLab returns at most {@link #PAGE_SIZE} items per page. */
    private JsonNode fetchAllDiscussions(UriBuilderFactory uriFactory, String projectPath, long iid, String token) {
        return fetchAllGitLabPages(
                page -> gitLabApiClient.getDiscussions(uriFactory, projectPath, iid, PAGE_SIZE, page, token));
    }

    private JsonNode fetchAllGitLabPages(IntFunction<ResponseEntity<String>> pageFetcher) {
        ArrayNode all = objectMapper.createArrayNode();
        for (int page = 1; page <= MAX_PAGES; page++) {
            JsonNode batch = parse(pageFetcher.apply(page));
            if (!batch.isArray() || batch.isEmpty()) {
                break;
            }
            all.addAll((ArrayNode) batch);
            if (batch.size() < PAGE_SIZE) {
                break;
            }
            if (page == MAX_PAGES) {
                logger.warn("GitLab list endpoint exceeded {} pages; results may be incomplete", MAX_PAGES);
            }
        }
        return all;
    }

    private String resolveDiscussionId(String projectPath, long iid, String noteId, String token, String baseUrl) {
        UriBuilderFactory uriFactory = new DefaultUriBuilderFactory(baseUrl);
        final JsonNode discussions;
        try {
            discussions = parse(gitLabApiClient.getDiscussions(uriFactory, projectPath, iid, 100, 1, token));
        } catch (Exception e) {
            throw new ProviderUnavailableException(
                    "GitLab failed to look up the discussion for comment " + noteId + ": " + e.getMessage(), e);
        }
        for (JsonNode discussion : discussions) {
            for (JsonNode note : discussion.path("notes")) {
                if (noteId.equals(note.path("id").asText())) {
                    return discussion.path("id").asText();
                }
            }
        }
        throw new ProviderUnavailableException("GitLab found no discussion containing comment id " + noteId
                + " on the first page of discussions; it may be on a later page or deleted");
    }

    /** Parses a same-origin Location header; null for empty, cross-origin, or malformed values. */
    private static URI parseSameOriginRedirect(URI requestUri, String location) {
        if (location == null || location.isBlank()) {
            return null;
        }
        try {
            URI redirect = URI.create(location);
            return sameOrigin(requestUri, redirect) ? redirect : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equals(b.getHost())
                && a.getPort() == b.getPort();
    }

    private static PullRequestActivityItem.State gitlabJobState(String status) {
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "success" -> PullRequestActivityItem.State.SUCCESS;
            case "failed" -> PullRequestActivityItem.State.FAILURE;
            case "running", "pending", "created", "waiting_for_resource", "preparing" ->
                PullRequestActivityItem.State.PENDING;
            case "canceled", "skipped", "manual" -> PullRequestActivityItem.State.SKIPPED;
            default -> PullRequestActivityItem.State.PENDING;
        };
    }

    private PullRequestSnapshot toPullRequestSnapshot(JsonNode node) {
        long number = node.path("iid").asLong();
        String stateStr = node.path("state").asText("");
        PullRequestSnapshot.PullRequestState state;
        if ("merged".equalsIgnoreCase(stateStr)) {
            state = PullRequestSnapshot.PullRequestState.MERGED;
        } else if ("closed".equalsIgnoreCase(stateStr)) {
            state = PullRequestSnapshot.PullRequestState.CLOSED;
        } else {
            state = PullRequestSnapshot.PullRequestState.OPEN;
        }
        String url = node.path("web_url").asText("");
        String headBranch = node.path("source_branch").asText("");
        String baseBranch = node.path("target_branch").asText("");
        String headSha = node.path("sha").asText("");
        Instant mergedAt = state == PullRequestSnapshot.PullRequestState.MERGED
                ? PullRequestActivity.parseInstant(node, "merged_at")
                : null;
        return new PullRequestSnapshot(number, state, url, headBranch, baseBranch, headSha, mergedAt);
    }

    private JsonNode parse(ResponseEntity<String> response) {
        try {
            if (response.getBody() == null) {
                throw new IllegalStateException("Empty response from GitLab API");
            }
            return objectMapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse GitLab API response: " + e.getMessage(), e);
        }
    }
}
