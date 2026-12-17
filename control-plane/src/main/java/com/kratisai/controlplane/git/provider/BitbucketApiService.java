package com.kratisai.controlplane.git.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.BitbucketApiClient;
import com.kratisai.controlplane.model.RepositoryVisibility;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

@Service
public class BitbucketApiService {

    private static final Logger logger = LoggerFactory.getLogger(BitbucketApiService.class);
    private static final int MAX_FILE_SIZE_BYTES = 1_000_000;
    private static final Pattern BITBUCKET_URL_PATTERN =
            Pattern.compile("(?:https?://|git@)bitbucket\\.org[:/]([^/]+)/([^/.]+)(?:\\.git)?$");
    private static final String CHECK_PIPELINE_ID_PREFIX = "check:pipeline:";

    private final BitbucketApiClient bitbucketApiClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient bitbucketHttp;
    private final String apiBase;

    @Autowired
    public BitbucketApiService(BitbucketApiClient bitbucketApiClient) {
        this(bitbucketApiClient, defaultClient(), "https://api.bitbucket.org");
    }

    BitbucketApiService(BitbucketApiClient bitbucketApiClient, HttpClient bitbucketHttp, String apiBase) {
        this.bitbucketApiClient = bitbucketApiClient;
        this.bitbucketHttp = bitbucketHttp;
        this.apiBase = apiBase;
    }

    private static HttpClient defaultClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Lists repositories the authenticated user is a member of, optionally scoped to a workspace.
     * The Bitbucket API pages results via its {@code next} field.
     */
    public List<RemoteRepositoryDto> listRepositories(String workspace, String token) {
        requireToken(token);
        List<RemoteRepositoryDto> repos = new ArrayList<>();
        boolean scoped = workspace != null && !workspace.isBlank();

        try {
            Integer page = 1;
            while (page != null) {
                ResponseEntity<String> response = scoped
                        ? bitbucketApiClient.getWorkspaceRepositories(workspace, "member", 100, page, bearer(token))
                        : bitbucketApiClient.getRepositories("member", 100, page, bearer(token));
                JsonNode root = objectMapper.readTree(response.getBody());
                JsonNode values = root.get("values");
                if (values != null && values.isArray()) {
                    for (JsonNode repo : values) {
                        repos.add(toRemoteRepositoryDto(repo));
                    }
                }
                page = root.hasNonNull("next")
                        ? extractPageNumber(root.get("next").asText())
                        : null;
            }
            return repos;
        } catch (Exception e) {
            logger.error("Failed to fetch repositories from Bitbucket API", e);
            throw new RuntimeException("Failed to fetch available Bitbucket repositories: " + e.getMessage(), e);
        }
    }

    /** The Bitbucket Source API returns the raw file content as the response body. */
    public String readFile(String workspace, String repoSlug, String path, String branch, String token) {
        requireToken(token);
        String ref = branch != null && !branch.isBlank() ? branch : "main";
        ResponseEntity<String> response = bitbucketApiClient.getSource(workspace, repoSlug, ref, path, bearer(token));
        String body = response.getBody();
        if (body == null) {
            throw new IllegalStateException("Empty response from Bitbucket Source API for " + path);
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_SIZE_BYTES) {
            throw new IllegalStateException("File too large (" + body.getBytes(StandardCharsets.UTF_8).length
                    + " bytes). Maximum is " + MAX_FILE_SIZE_BYTES);
        }
        return body;
    }

    public static String extractWorkspace(String repoUrl) {
        Matcher matcher = BITBUCKET_URL_PATTERN.matcher(Objects.requireNonNull(repoUrl, "repoUrl"));
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new IllegalArgumentException("Unable to extract workspace from repository URL: " + repoUrl);
    }

    public static String extractRepoSlug(String repoUrl) {
        Matcher matcher = BITBUCKET_URL_PATTERN.matcher(Objects.requireNonNull(repoUrl, "repoUrl"));
        if (matcher.find()) {
            return matcher.group(2);
        }
        throw new IllegalArgumentException("Unable to extract repo slug from repository URL: " + repoUrl);
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private static void requireToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Bitbucket access requires a token, but no token was provided");
        }
    }

    private RemoteRepositoryDto toRemoteRepositoryDto(JsonNode repo) {
        String fullName = repo.path("full_name").asText("");
        String name = fullName.isEmpty() ? repo.path("name").asText("") : fullName;
        String httpsUrl = "";
        String sshUrl = "";
        JsonNode clones = repo.path("links").path("clone");
        if (clones.isArray()) {
            for (JsonNode clone : clones) {
                String cloneName = clone.path("name").asText("");
                String href = clone.path("href").asText("");
                if ("https".equals(cloneName)) {
                    httpsUrl = href;
                } else if ("ssh".equals(cloneName)) {
                    sshUrl = href;
                }
            }
        }
        String branch = repo.path("mainbranch").hasNonNull("name")
                ? repo.path("mainbranch").path("name").asText()
                : "main";
        return new RemoteRepositoryDto(name, httpsUrl, sshUrl, branch);
    }

    public PullRequestResultDto createPullRequest(
            String workspace, String repoSlug, CreatePullRequestCommand command, String token) {
        requireToken(token);
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("title", command.title());
            body.put("description", command.description());
            body.put("source", Map.of("branch", Map.of("name", command.headBranch())));
            body.put("destination", Map.of("branch", Map.of("name", command.baseBranch())));

            ResponseEntity<String> response =
                    bitbucketApiClient.createPullRequest(workspace, repoSlug, body, bearer(token));

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException(
                        "Bitbucket PR creation failed with status: " + response.getStatusCode());
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            long prNumber = root.path("id").asLong();
            String prUrl = root.path("links").path("html").path("href").asText("");
            String headBranch = root.path("source").path("branch").path("name").asText(command.headBranch());
            String baseBranch =
                    root.path("destination").path("branch").path("name").asText(command.baseBranch());

            return new PullRequestResultDto(prNumber, prUrl, headBranch, baseBranch);
        } catch (Exception e) {
            logger.error("Failed to create Bitbucket pull request for {}/{}", workspace, repoSlug, e);
            throw new RuntimeException("Failed to create Bitbucket pull request: " + e.getMessage(), e);
        }
    }

    public Optional<RemoteRepositoryDto> findRepository(String workspace, String repoSlug, String token) {
        requireToken(token);
        ResponseEntity<String> response;
        try {
            response = bitbucketApiClient.getRepository(workspace, repoSlug, bearer(token));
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
                    "Bitbucket repository lookup failed with status: " + response.getStatusCode());
        }
        return Optional.of(toRemoteRepositoryDto(parse(response)));
    }

    public boolean repositoryHasCommits(String workspace, String repoSlug, String token) {
        requireToken(token);
        ResponseEntity<String> response = bitbucketApiClient.getBranches(workspace, repoSlug, 1, bearer(token));
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException("Bitbucket branch lookup failed with status: " + response.getStatusCode());
        }
        JsonNode values = parse(response).path("values");
        return values.isArray() && !values.isEmpty();
    }

    public RemoteRepositoryDto createRepository(String workspace, CreateRepositoryCommand command, String token) {
        requireToken(token);
        Map<String, Object> body = new HashMap<>();
        body.put("scm", "git");
        body.put("name", command.name());
        body.put("is_private", command.visibility() != RepositoryVisibility.PUBLIC);
        body.put("mainbranch", Map.of("name", command.defaultBranch()));

        ResponseEntity<String> response =
                bitbucketApiClient.createRepository(workspace, command.name(), body, bearer(token));
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException(
                    "Bitbucket repository creation failed with status: " + response.getStatusCode());
        }
        return toRemoteRepositoryDto(parse(response));
    }

    public PullRequestSnapshot getPullRequest(String workspace, String repoSlug, long id, String token) {
        requireToken(token);
        try {
            ResponseEntity<String> response = bitbucketApiClient.getPullRequest(workspace, repoSlug, id, bearer(token));
            return toPullRequestSnapshot(parse(response));
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return null;
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied(
                        "Bitbucket", "the Pull requests read permission", e);
            }
            throw new ProviderUnavailableException("Bitbucket getPullRequest failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("Bitbucket getPullRequest failed: " + e.getMessage(), e);
        }
    }

    public Optional<PullRequestSnapshot> findOpenPullRequestForHead(
            String workspace, String repoSlug, String headBranch, String token) {
        requireToken(token);
        try {
            String escapedBranch = headBranch.replace("\\", "\\\\").replace("\"", "\\\"");
            String query = String.format("source.branch.name = \"%s\" AND state = \"OPEN\"", escapedBranch);
            ResponseEntity<String> response =
                    bitbucketApiClient.listPullRequests(workspace, repoSlug, query, bearer(token));
            JsonNode root = parse(response);
            JsonNode values = root.path("values");
            if (values.isArray() && !values.isEmpty()) {
                return Optional.of(toPullRequestSnapshot(values.get(0)));
            }
            return Optional.empty();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.permissionDenied(
                        "Bitbucket", "the Pull requests read permission", e);
            }
            throw new ProviderUnavailableException("Bitbucket findOpenPullRequestForHead failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("Bitbucket findOpenPullRequestForHead failed: " + e.getMessage(), e);
        }
    }

    /** Absent {@code headSha} skips pipeline discovery. */
    public List<PullRequestActivityItem> listPullRequestActivity(
            String workspace, String repoSlug, long id, String headSha, String token, boolean checksOnly) {
        try {
            List<PullRequestActivityItem> items = new ArrayList<>();
            List<JsonNode> commentNodes = checksOnly
                    ? List.of()
                    : fetchAllPages(page -> parse(bitbucketApiClient.getPullRequestComments(
                            workspace, repoSlug, id, 100, page, bearer(token))));
            Map<String, String> parentById = new HashMap<>();
            for (JsonNode node : commentNodes) {
                JsonNode parent = node.path("parent");
                if (parent.isObject() && parent.path("id").isNumber()) {
                    parentById.put(node.path("id").asText(""), parent.path("id").asText());
                }
            }
            Map<String, List<JsonNode>> repliesByRoot = new HashMap<>();
            List<JsonNode> roots = new ArrayList<>();
            for (JsonNode node : commentNodes) {
                String nodeId = node.path("id").asText("");
                String rootId = parentById.get(nodeId);
                if (rootId == null) {
                    roots.add(node);
                    continue;
                }
                for (int depth = 0; depth < 32 && parentById.containsKey(rootId); depth++) {
                    rootId = parentById.get(rootId);
                }
                repliesByRoot.computeIfAbsent(rootId, k -> new ArrayList<>()).add(node);
            }
            for (JsonNode root : roots) {
                items.add(bitbucketItem(
                        root, repliesByRoot.getOrDefault(root.path("id").asText(""), List.of())));
            }
            List<JsonNode> statusValues = fetchAllPages(page -> parse(
                    bitbucketApiClient.getPullRequestStatuses(workspace, repoSlug, id, 100, page, bearer(token))));
            Map<String, JsonNode> latestByKey = new LinkedHashMap<>();
            for (JsonNode node : statusValues) {
                String key = node.path("key").asText("");
                JsonNode existing = latestByKey.get(key);
                if (existing == null || newestInstant(node).isAfter(newestInstant(existing))) {
                    latestByKey.put(key, node);
                }
            }
            for (JsonNode node : latestByKey.values()) {
                Instant created = PullRequestActivity.parseInstant(node, "created_on");
                Instant updated = PullRequestActivity.parseInstant(node, "updated_on");
                items.add(PullRequestActivity.item(
                        "status:" + node.path("key").asText(""),
                        null,
                        created,
                        updated != null ? updated : created,
                        bitbucketStatusState(node.path("state").asText("")),
                        node.path("name").asText(node.path("key").asText("status")),
                        node.path("url").asText(null),
                        null,
                        null,
                        false,
                        null,
                        0,
                        node.path("description").asText(""),
                        List.of(),
                        List.of()));
            }
            appendPipelineItems(items, workspace, repoSlug, headSha, token);
            return items;
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied(
                        "Bitbucket", "the Pull requests read permission", e);
            }
            throw new ProviderUnavailableException("Bitbucket listPullRequestActivity failed: " + e.getMessage(), e);
        }
    }

    /** Best-effort: a missing Pipelines read scope only omits the check items, never the feed. */
    private void appendPipelineItems(
            List<PullRequestActivityItem> items, String workspace, String repoSlug, String headSha, String token) {
        if (headSha == null || headSha.isBlank()) {
            return;
        }
        try {
            List<JsonNode> pipelines = fetchAllPages(page ->
                    parse(bitbucketApiClient.listPipelines(workspace, repoSlug, headSha, 100, page, bearer(token))));
            for (JsonNode pipeline : pipelines) {
                items.add(toPipelineCheckItem(pipeline));
            }
        } catch (Exception e) {
            logger.debug(
                    "Bitbucket Pipelines discovery failed for {}/{} at commit {}", workspace, repoSlug, headSha, e);
        }
    }

    private static PullRequestActivityItem toPipelineCheckItem(JsonNode pipeline) {
        JsonNode creator = pipeline.path("creator");
        String author = creator.isObject() && !creator.isEmpty()
                ? creator.path("display_name").asText(creator.path("nickname").asText("unknown"))
                : null;
        JsonNode target = pipeline.path("target");
        String refName = target.path("ref_name").asText("");
        String pattern = target.path("selector").path("pattern").asText("");
        String label = !refName.isBlank() ? refName : !pattern.isBlank() ? pattern : "pipeline";
        Instant created = PullRequestActivity.parseInstant(pipeline, "created_on");
        Instant completed = PullRequestActivity.parseInstant(pipeline, "completed_on");
        return PullRequestActivity.item(
                CHECK_PIPELINE_ID_PREFIX + pipeline.path("uuid").asText(""),
                author,
                created,
                completed != null ? completed : created,
                bitbucketPipelineState(pipeline.path("state")),
                label + " #" + pipeline.path("build_number").asInt(),
                pipeline.path("links").path("html").path("href").asText(null),
                null,
                null,
                false,
                null,
                0,
                "",
                List.of(),
                List.of());
    }

    /**
     * Outcome lives in {@code state.result.name}; {@code state.name} is the lifecycle phase
     * (COMPLETED/IN_PROGRESS/...) and never carries SUCCESSFUL/FAILED.
     */
    private static PullRequestActivityItem.State bitbucketPipelineState(JsonNode state) {
        String result = state.path("result").path("name").asText("");
        if (!result.isBlank()) {
            return switch (result.toUpperCase(Locale.ROOT)) {
                case "SUCCESSFUL" -> PullRequestActivityItem.State.SUCCESS;
                case "STOPPED" -> PullRequestActivityItem.State.SKIPPED;
                default -> PullRequestActivityItem.State.FAILURE;
            };
        }
        return PullRequestActivityItem.State.PENDING;
    }

    public PullRequestActivityItem getPullRequestActivityItem(
            String workspace, String repoSlug, long prNumber, String headSha, String token, String itemId) {
        return listPullRequestActivity(workspace, repoSlug, prNumber, headSha, token, false).stream()
                .filter(candidate -> candidate.id().equals(itemId))
                .findFirst()
                .orElseThrow(() -> new ProviderUnavailableException("Activity item not found: " + itemId));
    }

    public InputStream openPipelineLogStream(String workspace, String repoSlug, String itemId, String token) {
        String pipelineUuid = itemId.substring(CHECK_PIPELINE_ID_PREFIX.length());
        List<JsonNode> steps;
        try {
            steps = fetchAllPages(page -> parse(
                    bitbucketApiClient.listPipelineSteps(workspace, repoSlug, pipelineUuid, 100, page, bearer(token))));
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status == 404) {
                return null;
            }
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("Bitbucket", e);
            }
            if (status == 403) {
                throw ProviderUnavailableException.permissionDenied("Bitbucket", "the Pipelines read scope", e);
            }
            throw new ProviderUnavailableException("Bitbucket pipeline steps fetch failed: " + e.getMessage(), e);
        }
        String failedStepUuid = firstFailedStepUuid(steps);
        if (failedStepUuid == null) {
            return null;
        }
        try {
            // Bitbucket step/pipeline uuids are braced (`{uuid}`); java.net.URI rejects raw braces.
            String path = apiBase + "/2.0/repositories/" + workspace + "/" + repoSlug + "/pipelines/"
                    + encodeUuid(pipelineUuid) + "/steps/" + encodeUuid(failedStepUuid) + "/log";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(path))
                    .header("Authorization", bearer(token))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<InputStream> response = bitbucketHttp.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status == 429) {
                response.body().close();
                throw ProviderUnavailableException.rateLimited("Bitbucket", null);
            }
            if (status == 403) {
                response.body().close();
                throw ProviderUnavailableException.permissionDenied("Bitbucket", "the Pipelines read scope", null);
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
            throw new ProviderUnavailableException("Bitbucket pipeline log stream failed: " + e.getMessage(), e);
        }
    }

    private static String encodeUuid(String uuid) {
        return URLEncoder.encode(uuid, StandardCharsets.UTF_8);
    }

    private static String firstFailedStepUuid(List<JsonNode> steps) {
        for (JsonNode step : steps) {
            String result = step.path("state").path("result").path("name").asText("");
            if ("FAILED".equalsIgnoreCase(result) || "ERROR".equalsIgnoreCase(result)) {
                return step.path("uuid").asText(null);
            }
        }
        return null;
    }

    private static Instant newestInstant(JsonNode node) {
        Instant updated = PullRequestActivity.parseInstant(node, "updated_on");
        if (updated != null) {
            return updated;
        }
        Instant created = PullRequestActivity.parseInstant(node, "created_on");
        return created != null ? created : Instant.EPOCH;
    }

    private PullRequestActivityItem bitbucketItem(JsonNode root, List<JsonNode> replies) {
        JsonNode inline = root.path("inline");
        boolean review = inline.isObject() && !inline.isEmpty();
        boolean resolved =
                root.path("resolution").isObject() && !root.path("resolution").isEmpty();
        Instant created = PullRequestActivity.parseInstant(root, "created_on");
        Instant updated = replies.stream()
                .map(reply -> PullRequestActivity.parseInstant(reply, "updated_on"))
                .filter(Objects::nonNull)
                .reduce(
                        PullRequestActivity.parseInstant(root, "updated_on"),
                        (a, b) -> a == null || b.isAfter(a) ? b : a);
        List<PullRequestActivityItem.Reply> replyItems = replies.stream()
                .sorted(java.util.Comparator.comparing(
                        reply -> PullRequestActivity.parseInstant(reply, "created_on"),
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .map(reply -> new PullRequestActivityItem.Reply(
                        reply.path("user")
                                .path("display_name")
                                .asText(reply.path("user").path("nickname").asText("unknown")),
                        PullRequestActivity.parseInstant(reply, "created_on"),
                        reply.path("content").path("raw").asText("")))
                .toList();
        String author = root.path("user")
                .path("display_name")
                .asText(root.path("user").path("nickname").asText("unknown"));
        String rootId = root.path("id").asText("");
        String url = root.path("links").path("html").path("href").asText(null);
        return PullRequestActivity.item(
                (review ? "thread:" : "comment:") + rootId,
                author,
                created,
                updated != null ? updated : created,
                resolved ? PullRequestActivityItem.State.RESOLVED : null,
                null,
                url,
                review ? inline.path("path").asText(null) : null,
                review && inline.path("to").isNumber() ? inline.path("to").asInt() : null,
                false,
                review
                        ? new PullRequestActivityItem.ReplyTarget(rootId, null, false)
                        : new PullRequestActivityItem.ReplyTarget(null, null, true),
                replyItems.size(),
                root.path("content").path("raw").asText(""),
                replyItems,
                List.of());
    }

    public PullRequestReplyResult replyToPullRequestComment(
            String workspace, String repoSlug, String token, PostPullRequestReplyCommand command) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("content", Map.of("raw", command.body()));
            if (!command.generalComment()) {
                String parentId = command.commentId() != null ? command.commentId() : command.threadId();
                body.put("parent", Map.of("id", Long.parseLong(parentId)));
            }
            ResponseEntity<String> response = bitbucketApiClient.createPullRequestComment(
                    workspace, repoSlug, command.prNumber(), body, bearer(token));
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new ProviderUnavailableException(
                        "Bitbucket reply failed with status: " + response.getStatusCode());
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            return new PullRequestReplyResult(
                    root.path("id").asText(""), null, PullRequestActivity.parseInstant(root, "created_on"));
        } catch (Exception e) {
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.permissionDenied(
                        "Bitbucket", "the Pull requests write permission", e);
            }
            throw new ProviderUnavailableException("Bitbucket reply failed: " + e.getMessage(), e);
        }
    }

    /** Bitbucket returns `{values, page, pagelen, size, next?}`; follows `next` until absent. */
    private List<JsonNode> fetchAllPages(java.util.function.IntFunction<JsonNode> fetch) {
        List<JsonNode> all = new ArrayList<>();
        for (int page = 1; page <= 25; page++) {
            JsonNode root = fetch.apply(page);
            JsonNode values = root.path("values");
            if (values.isArray()) {
                values.forEach(all::add);
            }
            JsonNode next = root.path("next");
            if (!next.isTextual() || next.asText().isBlank() || !values.isArray()) {
                break;
            }
        }
        return all;
    }

    private static PullRequestActivityItem.State bitbucketStatusState(String state) {
        return switch (state.toUpperCase(Locale.ROOT)) {
            case "SUCCESSFUL" -> PullRequestActivityItem.State.SUCCESS;
            case "FAILED" -> PullRequestActivityItem.State.FAILURE;
            case "INPROGRESS", "PENDING" -> PullRequestActivityItem.State.PENDING;
            case "STOPPED" -> PullRequestActivityItem.State.SKIPPED;
            default -> PullRequestActivityItem.State.PENDING;
        };
    }

    private PullRequestSnapshot toPullRequestSnapshot(JsonNode node) {
        long number = node.path("id").asLong();
        String stateStr = node.path("state").asText("");
        PullRequestSnapshot.PullRequestState state;
        if ("MERGED".equalsIgnoreCase(stateStr)) {
            state = PullRequestSnapshot.PullRequestState.MERGED;
        } else if ("DECLINED".equalsIgnoreCase(stateStr) || "SUPERSEDED".equalsIgnoreCase(stateStr)) {
            state = PullRequestSnapshot.PullRequestState.CLOSED;
        } else {
            state = PullRequestSnapshot.PullRequestState.OPEN;
        }
        String url = node.path("links").path("html").path("href").asText("");
        String headBranch = node.path("source").path("branch").path("name").asText("");
        String baseBranch = node.path("destination").path("branch").path("name").asText("");
        String headSha = node.path("source").path("commit").path("hash").asText("");
        // Bitbucket Cloud exposes no dedicated merge timestamp; updated_on can include later activity.
        Instant mergedAt = state == PullRequestSnapshot.PullRequestState.MERGED
                ? PullRequestActivity.parseInstant(node, "updated_on")
                : null;
        return new PullRequestSnapshot(number, state, url, headBranch, baseBranch, headSha, mergedAt);
    }

    private Integer extractPageNumber(String url) {
        String query = URI.create(url).getQuery();
        if (query == null) {
            return null;
        }
        for (String param : query.split("&")) {
            if (param.startsWith("page=")) {
                try {
                    return Integer.valueOf(param.substring("page=".length()));
                } catch (NumberFormatException e) {
                    logger.warn("Ignoring unparseable Bitbucket pagination link: {}", url);
                    return null;
                }
            }
        }
        return null;
    }

    private JsonNode parse(ResponseEntity<String> response) {
        try {
            if (response.getBody() == null) {
                throw new IllegalStateException("Empty response from Bitbucket API");
            }
            return objectMapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Bitbucket API response: " + e.getMessage(), e);
        }
    }
}
