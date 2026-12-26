package com.kratisai.controlplane.git.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.kratisai.controlplane.api.restdto.PullRequestResultDto;
import com.kratisai.controlplane.api.restdto.RemoteRepositoryDto;
import com.kratisai.controlplane.client.GitHubApiClient;
import com.kratisai.controlplane.client.GitHubContentDto;
import com.kratisai.controlplane.client.GitHubGraphQlClient;
import com.kratisai.controlplane.config.GitHubAppConfig;
import com.kratisai.controlplane.model.RepositoryVisibility;
import io.jsonwebtoken.Jwts;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;

@Service
public class GitHubApiService {

    private static final Logger logger = LoggerFactory.getLogger(GitHubApiService.class);
    private static final int MAX_FILE_SIZE_BYTES = 1_000_000;

    private final GitHubApiClient gitHubApiClient;
    private final GitHubGraphQlClient gitHubGraphQlClient;
    private final GitHubAppConfig gitHubAppConfig;
    private final GitHubActionsLogFetcher actionsLogFetcher;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public GitHubApiService(
            GitHubApiClient gitHubApiClient,
            GitHubGraphQlClient gitHubGraphQlClient,
            GitHubAppConfig gitHubAppConfig,
            GitHubActionsLogFetcher actionsLogFetcher) {
        this.gitHubApiClient = gitHubApiClient;
        this.gitHubGraphQlClient = gitHubGraphQlClient;
        this.gitHubAppConfig = gitHubAppConfig;
        this.actionsLogFetcher = actionsLogFetcher;
    }

    /**
     * Lists repositories available to a specific GitHub App installation.
     *
     * @param installationId the GitHub App installation ID for this team/credential
     * @return list of repositories accessible by the installation
     */
    public List<RemoteRepositoryDto> listAvailableRepositories(String installationId) {
        try {
            String jwt = generateInstallationJwt(installationId);

            String token = fetchInstallationAccessToken(installationId, jwt);

            return fetchRepositories(token);
        } catch (Exception e) {
            logger.error("Failed to fetch repositories from GitHub App API", e);
            throw new RuntimeException("Failed to fetch available GitHub repositories: " + e.getMessage(), e);
        }
    }

    /**
     * Lists repositories visible to the authenticated user via a {@code PAT} credential.
     *
     * @param token the personal access token
     * @return list of repositories accessible to the token's user
     */
    public List<RemoteRepositoryDto> listUserRepositories(String token) {
        try {
            return fetchUserRepositories(token);
        } catch (Exception e) {
            logger.error("Failed to fetch repositories from GitHub user API", e);
            throw new RuntimeException("Failed to fetch available GitHub repositories: " + e.getMessage(), e);
        }
    }

    /** Gets the private key path from configuration. */
    public Path getPrivateKeyPath() {
        String privateKeyPath = gitHubAppConfig.getPrivateKeyPath();
        if (privateKeyPath == null || privateKeyPath.trim().isEmpty()) {
            throw new IllegalStateException("GitHub App private key path is not configured");
        }
        return Path.of(privateKeyPath);
    }

    /**
     * Reads and parses a PEM private key file, handling both PKCS#8 and PKCS#1 formats. PKCS#8
     * (BEGIN PRIVATE KEY) is used directly. PKCS#1 (BEGIN RSA PRIVATE KEY) is parsed into
     * RSAPrivateCrtKeySpec.
     */
    private PrivateKey loadPrivateKey(Path keyPath) throws Exception {
        String pem = Files.readString(keyPath);

        if (pem.contains("BEGIN RSA PRIVATE KEY")) {
            String base64 = pem.replace("-----BEGIN RSA PRIVATE KEY-----", "")
                    .replace("-----END RSA PRIVATE KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] derBytes = Base64.getDecoder().decode(base64);
            return parsePkcs1PrivateKey(derBytes);
        } else {
            String base64 = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s+", "");
            byte[] keyBytes = Base64.getDecoder().decode(base64);
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(keyBytes);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            return kf.generatePrivate(spec);
        }
    }

    /**
     * Parses a PKCS#1 RSAPrivateKey DER structure and creates a PrivateKey. The ASN.1 structure is:
     * SEQUENCE { version, modulus, publicExponent, privateExponent, prime1, prime2, exponent1,
     * exponent2, coefficient }
     */
    private PrivateKey parsePkcs1PrivateKey(byte[] derBytes) throws Exception {
        DerParser parser = new DerParser(derBytes);
        parser.readSequence();
        parser.readInteger();
        BigInteger modulus = parser.readInteger();
        BigInteger publicExponent = parser.readInteger();
        BigInteger privateExponent = parser.readInteger();
        BigInteger prime1 = parser.readInteger();
        BigInteger prime2 = parser.readInteger();
        BigInteger exponent1 = parser.readInteger();
        BigInteger exponent2 = parser.readInteger();
        BigInteger coefficient = parser.readInteger();

        RSAPrivateCrtKeySpec keySpec = new RSAPrivateCrtKeySpec(
                modulus, publicExponent, privateExponent, prime1, prime2, exponent1, exponent2, coefficient);
        KeyFactory kf = KeyFactory.getInstance("RSA");
        return kf.generatePrivate(keySpec);
    }

    /**
     * Minimal DER/ASN.1 parser for reading PKCS#1 key components. Only implements the subset needed
     * for RSA private keys.
     */
    private static class DerParser {
        private final DataInputStream in;

        DerParser(byte[] data) {
            this.in = new DataInputStream(new ByteArrayInputStream(data));
        }

        void readSequence() throws IOException {
            int tag = in.read();
            if (tag != 0x30) {
                throw new IOException("Expected SEQUENCE tag 0x30, got 0x" + Integer.toHexString(tag));
            }
            readLength();
        }

        BigInteger readInteger() throws IOException {
            int tag = in.read();
            if (tag < 0) {
                throw new IOException("Unexpected end of DER data");
            }
            if (tag != 0x02) {
                throw new IOException("Expected INTEGER tag 0x02, got 0x" + Integer.toHexString(tag));
            }
            int length = readLength();
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            return new BigInteger(1, bytes);
        }

        private int readLength() throws IOException {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Unexpected end of DER data");
            }
            if ((b & 0x80) == 0) {
                return b;
            }
            int numBytes = b & 0x7F;
            int result = 0;
            for (int i = 0; i < numBytes; i++) {
                result = (result << 8) | in.readUnsignedByte();
            }
            return result;
        }
    }

    public String generateJwt(String appId, Path privateKeyPath) throws Exception {
        PrivateKey privateKey = loadPrivateKey(privateKeyPath);
        long nowSec = Instant.now().getEpochSecond();
        return Jwts.builder()
                .issuer(appId)
                .issuedAt(Date.from(Instant.ofEpochSecond(nowSec - 60)))
                // 9 minutes; GitHub caps JWT exp at now+10min, so leave headroom for clock skew
                .expiration(Date.from(Instant.ofEpochSecond(nowSec + 540)))
                .signWith(privateKey, Jwts.SIG.RS256)
                .compact();
    }

    /**
     * Gets information about a GitHub App installation, including the account that installed it.
     *
     * @param installationId the GitHub App installation ID
     * @return the account login (username or organization name) that owns the installation
     */
    public String getInstallationAccountLogin(String installationId) {
        try {
            String jwt = generateInstallationJwt(installationId);

            return fetchInstallationAccountLogin(installationId, jwt);
        } catch (Exception e) {
            logger.error("Failed to fetch GitHub App installation info", e);
            throw new RuntimeException("Failed to fetch GitHub App installation info: " + e.getMessage(), e);
        }
    }

    /**
     * Obtains an installation access token for a given installation ID. Generates the JWT
     * internally based on app configuration.
     *
     * @param installationId the GitHub App installation ID
     * @return the installation access token
     */
    public String getInstallationAccessToken(String installationId) {
        try {
            String jwt = generateInstallationJwt(installationId);

            return fetchInstallationAccessToken(installationId, jwt);
        } catch (Exception e) {
            if (isTransportFailure(e)) {
                // GitHub being unreachable is expected while offline or during a transient outage;
                // the background refreshers retry on their next cycle.
                logger.warn(
                        "GitHub API unreachable while fetching installation token for {}: {}",
                        installationId,
                        rootCauseMessage(e));
            } else {
                logger.error("Failed to fetch GitHub App installation token", e);
            }
            throw new RuntimeException("Failed to fetch GitHub App installation token: " + e.getMessage(), e);
        }
    }

    private static boolean isTransportFailure(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof UnknownHostException
                    || current instanceof SocketException
                    || current instanceof SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String rootCauseMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() != null ? current.getMessage() : current.toString();
    }

    private String fetchInstallationAccountLogin(String installationId, String jwt) {
        try {
            ResponseEntity<String> response = gitHubApiClient.getInstallation(installationId, "Bearer " + jwt);
            String body = response.getBody();
            if (body == null) {
                throw new RuntimeException("Empty response from GitHub API");
            }
            JsonNode root = objectMapper.readTree(body);
            JsonNode account = root.get("account");
            if (account != null && account.has("login")) {
                return account.get("login").asText();
            }
            throw new RuntimeException("Account login not found in installation response");
        } catch (Exception e) {
            throw new RuntimeException("Failed to fetch installation info: " + e.getMessage(), e);
        }
    }

    private String fetchInstallationAccessToken(String installationId, String jwt) {
        try {
            ResponseEntity<String> response =
                    gitHubApiClient.createInstallationAccessToken(installationId, "Bearer " + jwt);
            JsonNode root = objectMapper.readTree(response.getBody());
            if (root.has("token")) {
                return root.get("token").asText();
            }
            throw new RuntimeException("Access token field not found in response");
        } catch (Exception e) {
            throw new RuntimeException("Failed to get installation access token: " + e.getMessage(), e);
        }
    }

    private List<RemoteRepositoryDto> fetchRepositories(String installationToken) {
        List<RemoteRepositoryDto> allRepos = new ArrayList<>();

        try {
            Integer page = 1;
            while (page != null) {
                ResponseEntity<String> response =
                        gitHubApiClient.getInstallationRepositories(100, page, "Bearer " + installationToken);
                JsonNode root = objectMapper.readTree(response.getBody());

                JsonNode reposNode = root.get("repositories");
                if (reposNode != null && reposNode.isArray()) {
                    for (JsonNode repo : reposNode) {
                        allRepos.add(toRemoteRepositoryDto(repo));
                    }
                }

                page = getNextPage(response);
            }
            return allRepos;
        } catch (Exception e) {
            throw new RuntimeException("Failed to fetch installations repositories: " + e.getMessage(), e);
        }
    }

    private List<RemoteRepositoryDto> fetchUserRepositories(String token) {
        List<RemoteRepositoryDto> allRepos = new ArrayList<>();

        try {
            Integer page = 1;
            while (page != null) {
                ResponseEntity<String> response = gitHubApiClient.getUserRepositories(
                        100, page, "full_name", "owner,collaborator,organization_member", "Bearer " + token);
                JsonNode root = objectMapper.readTree(response.getBody());

                if (root.isArray()) {
                    for (JsonNode repo : root) {
                        allRepos.add(toRemoteRepositoryDto(repo));
                    }
                }

                page = getNextPage(response);
            }
            return allRepos;
        } catch (Exception e) {
            throw new RuntimeException("Failed to fetch user repositories: " + e.getMessage(), e);
        }
    }

    private RemoteRepositoryDto toRemoteRepositoryDto(JsonNode repo) {
        String name = repo.has("full_name")
                ? repo.get("full_name").asText()
                : repo.get("name").asText();
        String cloneUrl = repo.has("clone_url") ? repo.get("clone_url").asText() : "";
        String sshUrl = repo.has("ssh_url") ? repo.get("ssh_url").asText() : "";
        String branch =
                repo.has("default_branch") && !repo.get("default_branch").isNull()
                        ? repo.get("default_branch").asText()
                        : "main";
        return new RemoteRepositoryDto(name, cloneUrl, sshUrl, branch);
    }

    private Integer getNextPage(ResponseEntity<String> response) {
        String linkHeader = response.getHeaders().getFirst("Link");
        if (linkHeader == null) {
            return null;
        }

        // Format: <https://api.github.com/...?page=2>; rel="next", <...>; rel="last"
        for (String link : linkHeader.split(",")) {
            if (link.contains("rel=\"next\"")) {
                int start = link.indexOf('<');
                int end = link.indexOf('>');
                if (start >= 0 && end > start) {
                    return extractPageNumber(link.substring(start + 1, end));
                }
            }
        }
        return null;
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
                    logger.warn("Ignoring unparseable GitHub pagination link: {}", url);
                    return null;
                }
            }
        }
        return null;
    }

    public String readFile(String owner, String repo, String path, String branch, String token) {
        GitHubContentDto content = gitHubApiClient.getFileContents(owner, repo, path, branch, "Bearer " + token);

        if (content.size() > MAX_FILE_SIZE_BYTES) {
            throw new IllegalStateException(
                    "File too large (" + content.size() + " bytes). Maximum is " + MAX_FILE_SIZE_BYTES);
        }

        if (!"base64".equals(content.encoding()) || content.content() == null) {
            throw new IllegalStateException(
                    "Unexpected GitHub Contents API response for " + path + ": encoding=" + content.encoding());
        }

        String base64 = content.content().replaceAll("\\s", "");
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    private String generateInstallationJwt(String installationId) throws Exception {
        String appId = gitHubAppConfig.getAppId();
        Path privateKeyPath = getPrivateKeyPath();

        if (appId == null || appId.trim().isEmpty()) {
            throw new IllegalStateException("GitHub App ID is not configured");
        }
        if (installationId == null || installationId.trim().isEmpty()) {
            throw new IllegalStateException("GitHub App installation ID is not provided");
        }

        return generateJwt(appId, privateKeyPath);
    }

    public PullRequestResultDto createPullRequest(
            String owner, String repo, CreatePullRequestCommand command, String token) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("title", command.title());
            body.put("head", command.headBranch());
            body.put("base", command.baseBranch());
            body.put("body", command.description());
            if (command.draft()) {
                body.put("draft", true);
            }

            ResponseEntity<String> response = gitHubApiClient.createPullRequest(owner, repo, body, "Bearer " + token);

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException("GitHub PR creation failed with status: " + response.getStatusCode());
            }

            JsonNode root = objectMapper.readTree(response.getBody());
            long prNumber = root.path("number").asLong();
            String prUrl = root.path("html_url").asText("");
            String headBranch = root.path("head").path("ref").asText(command.headBranch());
            String baseBranch = root.path("base").path("ref").asText(command.baseBranch());

            return new PullRequestResultDto(prNumber, prUrl, headBranch, baseBranch);
        } catch (Exception e) {
            logger.error("Failed to create GitHub pull request for {}/{}", owner, repo, e);
            throw new RuntimeException("Failed to create GitHub pull request: " + e.getMessage(), e);
        }
    }

    /** The account a credential creates repositories under. */
    public record GitHubAccount(String login, boolean organization) {}

    /** Resolves the account that installed the GitHub App, used as the repository owner. */
    public GitHubAccount getInstallationAccount(String installationId) {
        try {
            String jwt = generateInstallationJwt(installationId);
            ResponseEntity<String> response = gitHubApiClient.getInstallation(installationId, "Bearer " + jwt);
            JsonNode account = parse(response).path("account");
            String login = account.path("login").asText("");
            if (login.isEmpty()) {
                throw new IllegalStateException("GitHub installation response did not include an account login");
            }
            return new GitHubAccount(
                    login, "Organization".equals(account.path("type").asText("")));
        } catch (Exception e) {
            logger.error("Failed to fetch GitHub App installation account", e);
            throw new RuntimeException("Failed to fetch GitHub App installation account: " + e.getMessage(), e);
        }
    }

    /** Resolves the authenticated PAT user, used as the repository owner. */
    public GitHubAccount getAuthenticatedAccount(String token) {
        ResponseEntity<String> response = gitHubApiClient.getAuthenticatedUser("Bearer " + token);
        String login = parse(response).path("login").asText("");
        if (login.isEmpty()) {
            throw new IllegalStateException("GitHub user response did not include a login");
        }
        return new GitHubAccount(login, false);
    }

    public Optional<RemoteRepositoryDto> findRepository(String owner, String repo, String token) {
        ResponseEntity<String> response;
        try {
            response = gitHubApiClient.getRepository(owner, repo, "Bearer " + token);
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
            throw new IllegalStateException("GitHub repository lookup failed with status: " + response.getStatusCode());
        }
        return Optional.of(toRemoteRepositoryDto(parse(response)));
    }

    public boolean repositoryHasCommits(String owner, String repo, String token) {
        ResponseEntity<String> response = gitHubApiClient.getBranches(owner, repo, 1, "Bearer " + token);
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException("GitHub branch lookup failed with status: " + response.getStatusCode());
        }
        JsonNode branches = parse(response);
        return branches.isArray() && !branches.isEmpty();
    }

    public PullRequestSnapshot getPullRequest(String owner, String repo, long pullNumber, String token) {
        try {
            ResponseEntity<String> response =
                    gitHubApiClient.getPullRequest(owner, repo, pullNumber, "Bearer " + token);
            JsonNode root = parse(response);
            return toPullRequestSnapshot(root);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return null;
            }
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.forbidden(
                        "GitHub", "the Pull Requests or Checks read permission", e);
            }
            throw new ProviderUnavailableException("GitHub getPullRequest failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("GitHub getPullRequest failed: " + e.getMessage(), e);
        }
    }

    public Optional<PullRequestSnapshot> findOpenPullRequestForHead(
            String owner, String repo, String headBranch, String token) {
        try {
            String headQuery = owner + ":" + headBranch;
            ResponseEntity<String> response =
                    gitHubApiClient.listPullRequests(owner, repo, headQuery, "open", "Bearer " + token);
            JsonNode root = parse(response);
            if (root.isArray() && !root.isEmpty()) {
                return Optional.of(toPullRequestSnapshot(root.get(0)));
            }
            return Optional.empty();
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return Optional.empty();
            }
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (e.getStatusCode().value() == 403) {
                throw ProviderUnavailableException.forbidden(
                        "GitHub", "the Pull Requests or Checks read permission", e);
            }
            throw new ProviderUnavailableException("GitHub findOpenPullRequestForHead failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("GitHub findOpenPullRequestForHead failed: " + e.getMessage(), e);
        }
    }

    public RemoteRepositoryDto createRepository(
            String owner, boolean organization, CreateRepositoryCommand command, String token) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", command.name());
        body.put("private", command.visibility() != RepositoryVisibility.PUBLIC);
        body.put("auto_init", false);

        ResponseEntity<String> response = organization
                ? gitHubApiClient.createOrgRepository(owner, body, "Bearer " + token)
                : gitHubApiClient.createUserRepository(body, "Bearer " + token);
        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new IllegalStateException(
                    "GitHub repository creation failed with status: " + response.getStatusCode());
        }
        return toRemoteRepositoryDto(parse(response));
    }

    public List<PullRequestActivityItem> listPullRequestActivity(
            String owner, String repo, long pullNumber, String headSha, String token, boolean checksOnly) {
        try {
            List<PullRequestActivityItem> items = new ArrayList<>();
            if (!checksOnly) {
                items.addAll(listReviewThreads(owner, repo, pullNumber, token));
                items.addAll(listIssueComments(owner, repo, pullNumber, token));
                items.addAll(listReviews(owner, repo, pullNumber, token));
            }
            items.addAll(listCheckItems(owner, repo, headSha, token, false));
            items.addAll(listStatusItems(owner, repo, headSha, token));
            return items;
        } catch (Exception e) {
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.forbidden(
                        "GitHub", "the Pull Requests, Checks and Commit statuses read permissions", e);
            }
            throw new ProviderUnavailableException("GitHub listPullRequestActivity failed: " + e.getMessage(), e);
        }
    }

    public PullRequestActivityItem getPullRequestActivityItem(
            String owner, String repo, long pullNumber, String headSha, String itemId, String token) {
        try {
            if (itemId.startsWith("check:")) {
                long checkRunId;
                try {
                    checkRunId = Long.parseLong(itemId.substring("check:".length()));
                } catch (NumberFormatException e) {
                    throw new ProviderUnavailableException("Malformed activity item id: " + itemId, e);
                }
                JsonNode full = parse(gitHubApiClient.getCheckRun(owner, repo, checkRunId, "Bearer " + token));
                if (full == null || !full.isObject() || full.isEmpty()) {
                    throw new ProviderUnavailableException("Check run not found: " + checkRunId);
                }
                return checkRunItem(owner, repo, full, token, true);
            }
            return listPullRequestActivity(owner, repo, pullNumber, headSha, token, false).stream()
                    .filter(item -> item.id().equals(itemId))
                    .findFirst()
                    .orElseThrow(() -> new ProviderUnavailableException("Activity item not found: " + itemId));
        } catch (ProviderUnavailableException e) {
            throw e;
        } catch (Exception e) {
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (ProviderUnavailableException.isForbidden(e)) {
                throw ProviderUnavailableException.forbidden(
                        "GitHub", "the Pull Requests, Checks and Commit statuses read permissions", e);
            }
            throw new ProviderUnavailableException("GitHub getPullRequestActivityItem failed: " + e.getMessage(), e);
        }
    }

    /** Serves a failed check's log: Actions job output when it exists, else the check-run text. */
    public InputStream openLogStream(String owner, String repo, String itemId, String token) {
        long checkRunId;
        try {
            checkRunId = Long.parseLong(itemId.substring("check:".length()));
        } catch (NumberFormatException e) {
            throw new ProviderUnavailableException("Malformed activity item id: " + itemId, e);
        }
        JsonNode checkRun;
        try {
            checkRun = parse(gitHubApiClient.getCheckRun(owner, repo, checkRunId, "Bearer " + token));
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            if (status == 404) {
                return null;
            }
            if (status == 429
                    || (status == 403
                            && e.getResponseHeaders() != null
                            && ProviderUnavailableException.isRateLimit(e))) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (status == 403) {
                throw ProviderUnavailableException.permissionDenied("GitHub", "the Checks read permission", e);
            }
            throw new ProviderUnavailableException("GitHub check run fetch failed: " + e.getMessage(), e);
        }
        if (checkRun == null || !checkRun.isObject() || checkRun.isEmpty()) {
            return null;
        }
        Long jobId = actionsJobId(checkRun);
        if (jobId != null) {
            InputStream jobLog = actionsLogFetcher.openJobLogStream(owner, repo, jobId, token);
            if (jobLog != null) {
                return jobLog;
            }
        }
        String text = checkRun.path("output").path("text").asText("");
        return text.isBlank() ? null : new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private List<PullRequestActivityItem> listReviewThreads(String owner, String repo, long pullNumber, String token) {
        JsonNode reviewComments = fetchAllPages(page -> gitHubApiClient.listPullRequestReviewComments(
                owner, repo, pullNumber, PAGE_SIZE, page, "Bearer " + token));
        Set<String> resolvedCommentIds = fetchResolvedThreadCommentIds(owner, repo, pullNumber, token);
        Map<String, String> parentById = new HashMap<>();
        List<JsonNode> roots = new ArrayList<>();
        Map<String, List<JsonNode>> repliesByRoot = new LinkedHashMap<>();
        for (JsonNode node : reviewComments) {
            String id = node.path("id").asText("");
            String replyTo = node.path("in_reply_to_id").isNumber()
                    ? node.path("in_reply_to_id").asText()
                    : null;
            if (replyTo != null && !replyTo.isBlank()) {
                parentById.put(id, replyTo);
            } else {
                roots.add(node);
            }
        }
        for (JsonNode node : reviewComments) {
            String replyTo = node.path("in_reply_to_id").isNumber()
                    ? node.path("in_reply_to_id").asText()
                    : null;
            if (replyTo == null || replyTo.isBlank()) {
                continue;
            }
            String rootId = replyTo;
            for (int i = 0; i < 32 && parentById.containsKey(rootId); i++) {
                rootId = parentById.get(rootId);
            }
            repliesByRoot.computeIfAbsent(rootId, k -> new ArrayList<>()).add(node);
        }
        List<PullRequestActivityItem> items = new ArrayList<>();
        for (JsonNode root : roots) {
            String rootId = root.path("id").asText("");
            List<JsonNode> replies = repliesByRoot.getOrDefault(rootId, List.of());
            replies = new ArrayList<>(replies);
            replies.sort(Comparator.comparing(
                    node -> PullRequestActivity.parseInstant(node, "created_at"),
                    Comparator.nullsLast(Comparator.naturalOrder())));
            boolean fileLevel =
                    "file".equalsIgnoreCase(root.path("subject_type").asText(""));
            boolean outdated = !fileLevel
                    && (root.path("position").isNull() || root.path("position").isMissingNode());
            Integer line = null;
            if (root.path("line").isNumber()) {
                line = root.path("line").asInt();
            } else if (root.path("original_line").isNumber()) {
                line = root.path("original_line").asInt();
            }
            Instant created = PullRequestActivity.parseInstant(root, "created_at");
            Instant updated = replies.stream()
                    .map(reply -> PullRequestActivity.parseInstant(reply, "updated_at"))
                    .filter(Objects::nonNull)
                    .reduce(
                            PullRequestActivity.parseInstant(root, "updated_at"),
                            (a, b) -> a == null || b.isAfter(a) ? b : a);
            List<PullRequestActivityItem.Reply> replyItems = replies.stream()
                    .map(reply -> new PullRequestActivityItem.Reply(
                            reply.path("user").path("login").asText("unknown"),
                            PullRequestActivity.parseInstant(reply, "created_at"),
                            reply.path("body").asText("")))
                    .toList();
            String body = root.path("body").asText("");
            boolean resolved = resolvedCommentIds.contains(rootId);
            items.add(PullRequestActivity.item(
                    "thread:" + rootId,
                    root.path("user").path("login").asText("unknown"),
                    created,
                    updated != null ? updated : created,
                    resolved ? PullRequestActivityItem.State.RESOLVED : null,
                    null,
                    root.path("html_url").asText(null),
                    root.path("path").asText(null),
                    line,
                    outdated,
                    new PullRequestActivityItem.ReplyTarget(null, rootId, false),
                    replyItems.size(),
                    body,
                    replyItems,
                    List.of()));
        }
        return items;
    }

    private Set<String> fetchResolvedThreadCommentIds(String owner, String repo, long pullNumber, String token) {
        Set<String> resolved = new HashSet<>();
        String cursor = null;
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                GitHubGraphQlClient.ReviewThreadsPage result =
                        gitHubGraphQlClient.getReviewThreads(owner, repo, (int) pullNumber, cursor, "Bearer " + token);
                if (result == null) {
                    break;
                }
                for (GitHubGraphQlClient.ReviewThread thread : result.threads()) {
                    if (thread.isResolved() && thread.rootCommentDatabaseId() != null) {
                        resolved.add(thread.rootCommentDatabaseId());
                    }
                }
                if (!result.hasNextPage()
                        || result.endCursor() == null
                        || result.endCursor().isBlank()) {
                    break;
                }
                cursor = result.endCursor();
            }
        } catch (Exception e) {
            logger.debug(
                    "GitHub GraphQL review-thread resolution lookup failed for {}/{}#{}: {}",
                    owner,
                    repo,
                    pullNumber,
                    e.getMessage());
            return resolved;
        }
        return resolved;
    }

    private List<PullRequestActivityItem> listIssueComments(String owner, String repo, long pullNumber, String token) {
        JsonNode issueComments = fetchAllPages(
                page -> gitHubApiClient.listIssueComments(owner, repo, pullNumber, PAGE_SIZE, page, "Bearer " + token));
        List<PullRequestActivityItem> items = new ArrayList<>();
        for (JsonNode node : issueComments) {
            Instant created = PullRequestActivity.parseInstant(node, "created_at");
            Instant updated = PullRequestActivity.parseInstant(node, "updated_at");
            String body = node.path("body").asText("");
            items.add(PullRequestActivity.item(
                    "comment:" + node.path("id").asText(""),
                    node.path("user").path("login").asText("unknown"),
                    created,
                    updated != null ? updated : created,
                    null,
                    null,
                    node.path("html_url").asText(null),
                    null,
                    null,
                    false,
                    new PullRequestActivityItem.ReplyTarget(null, null, true),
                    0,
                    body,
                    List.of(),
                    List.of()));
        }
        return items;
    }

    private List<PullRequestActivityItem> listReviews(String owner, String repo, long pullNumber, String token) {
        JsonNode reviews = fetchAllPages(page ->
                gitHubApiClient.listPullRequestReviews(owner, repo, pullNumber, PAGE_SIZE, page, "Bearer " + token));
        List<PullRequestActivityItem> items = new ArrayList<>();
        for (JsonNode node : reviews) {
            String body = node.path("body").asText("");
            if (body.isBlank()) {
                continue;
            }
            Instant submitted = PullRequestActivity.parseInstant(node, "submitted_at");
            items.add(PullRequestActivity.item(
                    "review:" + node.path("id").asText(""),
                    node.path("user").path("login").asText("unknown"),
                    submitted,
                    submitted,
                    null,
                    null,
                    node.path("html_url").asText(null),
                    null,
                    null,
                    false,
                    new PullRequestActivityItem.ReplyTarget(null, null, true),
                    0,
                    body,
                    List.of(),
                    List.of()));
        }
        return items;
    }

    private List<PullRequestActivityItem> listCheckItems(
            String owner, String repo, String headSha, String token, boolean detail) {
        JsonNode checkRuns = fetchCheckRunPages(
                page -> gitHubApiClient.listCheckRuns(owner, repo, headSha, PAGE_SIZE, page, "Bearer " + token));
        List<PullRequestActivityItem> items = new ArrayList<>();
        for (JsonNode node : checkRuns.path("check_runs")) {
            items.add(checkRunItem(owner, repo, node, token, detail));
        }
        return items;
    }

    private PullRequestActivityItem checkRunItem(
            String owner, String repo, JsonNode node, String token, boolean detail) {
        PullRequestActivityItem.State state = githubCheckState(node);
        String name = node.path("name").asText("check");
        String title = node.path("output").path("title").asText("");
        String summary = node.path("output").path("summary").asText("");
        String text = node.path("output").path("text").asText("");
        List<String> parts = new ArrayList<>();
        if (!summary.isBlank()) {
            parts.add(summary);
        }
        if (!text.isBlank()) {
            parts.add(text);
        }
        String body = String.join("\n\n", parts);
        if (body.isBlank() && !title.isBlank()) {
            body = title;
        }
        List<PullRequestActivityItem.Annotation> annotations =
                detail ? fetchCheckRunAnnotations(owner, repo, node, token) : List.of();
        Instant updated = PullRequestActivity.firstNonNull(
                PullRequestActivity.parseInstant(node, "completed_at"),
                PullRequestActivity.parseInstant(node, "started_at"),
                PullRequestActivity.parseInstant(node, "created_at"));
        return PullRequestActivity.item(
                "check:" + node.path("id").asText(""),
                node.path("app").path("slug").asText(null),
                PullRequestActivity.parseInstant(node, "started_at"),
                updated,
                state,
                name,
                node.path("details_url").asText(null),
                null,
                null,
                false,
                null,
                0,
                body,
                List.of(),
                annotations);
    }

    private List<PullRequestActivityItem> listStatusItems(String owner, String repo, String headSha, String token) {
        JsonNode statusesRoot = fetchStatusPages(
                page -> gitHubApiClient.getCombinedStatus(owner, repo, headSha, PAGE_SIZE, page, "Bearer " + token));
        List<PullRequestActivityItem> items = new ArrayList<>();
        for (JsonNode node : statusesRoot.path("statuses")) {
            String context = node.path("context").asText("status");
            Instant updated = PullRequestActivity.parseInstant(node, "updated_at");
            String description = node.path("description").asText("");
            String statusId = node.path("id").asText("");
            items.add(PullRequestActivity.item(
                    statusId.isBlank() ? "status:" + context : "status:" + statusId,
                    node.path("creator").path("login").asText(null),
                    PullRequestActivity.parseInstant(node, "created_at"),
                    updated,
                    githubStatusState(node.path("state").asText("")),
                    context,
                    node.path("target_url").asText(null),
                    null,
                    null,
                    false,
                    null,
                    0,
                    description,
                    List.of(),
                    List.of()));
        }
        return items;
    }

    public PullRequestReplyResult replyToPullRequestComment(
            String owner, String repo, PostPullRequestReplyCommand command, String token) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("body", command.body());
            ResponseEntity<String> response;
            if (command.generalComment()) {
                response = gitHubApiClient.createIssueComment(owner, repo, command.prNumber(), body, "Bearer " + token);
            } else {
                String commentId = command.commentId() != null ? command.commentId() : command.threadId();
                if (commentId == null || commentId.isBlank()) {
                    throw new ProviderUnavailableException(
                            "GitHub review comment reply requires commentId or threadId; use generalComment=true for PR discussion comments");
                }
                response = gitHubApiClient.replyToReviewComment(
                        owner, repo, command.prNumber(), Long.parseLong(commentId), body, "Bearer " + token);
            }
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new ProviderUnavailableException("GitHub reply failed with status: " + response.getStatusCode());
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            return new PullRequestReplyResult(
                    root.path("id").asText(""),
                    root.path("html_url").asText(""),
                    PullRequestActivity.parseInstant(root, "created_at"));
        } catch (HttpClientErrorException e) {
            if (ProviderUnavailableException.isRateLimit(e)) {
                throw ProviderUnavailableException.rateLimited("GitHub", e);
            }
            if (e.getStatusCode().value() == 403 || e.getStatusCode().value() == 429) {
                throw ProviderUnavailableException.forbidden("GitHub", "the Pull requests read & write permission", e);
            }
            if (e.getStatusCode().value() == 404 && !command.generalComment()) {
                throw new ProviderUnavailableException(
                        "GitHub review comment not found (if replying to a top-level PR discussion comment, set generalComment=true)",
                        e);
            }
            throw new ProviderUnavailableException("GitHub reply failed: " + e.getMessage(), e);
        } catch (Exception e) {
            throw new ProviderUnavailableException("GitHub reply failed: " + e.getMessage(), e);
        }
    }

    private static final java.util.regex.Pattern ACTIONS_JOB_URL =
            java.util.regex.Pattern.compile("/actions/runs/\\d+/job/(\\d+)");

    /**
     * GitHub Actions job ids differ from check-run ids. The job id is only recoverable from the
     * check's details/html URL ({@code .../actions/runs/{run}/job/{job}}); third-party checks have
     * no Actions logs.
     */
    private static Long actionsJobId(JsonNode node) {
        for (String field : List.of("details_url", "html_url")) {
            String url = node.path(field).asText("");
            java.util.regex.Matcher matcher = ACTIONS_JOB_URL.matcher(url);
            if (matcher.find()) {
                try {
                    return Long.parseLong(matcher.group(1));
                } catch (NumberFormatException ignored) {
                    // fall through to the next URL field
                }
            }
        }
        return null;
    }

    private static PullRequestActivityItem.State githubCheckState(JsonNode node) {
        String status = node.path("status").asText("");
        String conclusion = node.path("conclusion").asText("");
        if (!"completed".equalsIgnoreCase(status)) {
            return PullRequestActivityItem.State.PENDING;
        }
        return switch (conclusion.toLowerCase(Locale.ROOT)) {
            case "success" -> PullRequestActivityItem.State.SUCCESS;
            case "skipped", "neutral", "stale" -> PullRequestActivityItem.State.SKIPPED;
            case "failure", "timed_out", "cancelled", "action_required", "startup_failure" ->
                PullRequestActivityItem.State.FAILURE;
            default -> PullRequestActivityItem.State.PENDING;
        };
    }

    private static PullRequestActivityItem.State githubStatusState(String state) {
        return switch (state.toLowerCase(Locale.ROOT)) {
            case "success" -> PullRequestActivityItem.State.SUCCESS;
            case "failure", "error" -> PullRequestActivityItem.State.FAILURE;
            case "pending" -> PullRequestActivityItem.State.PENDING;
            default -> PullRequestActivityItem.State.PENDING;
        };
    }

    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 25;
    private static final int MAX_ANNOTATIONS_PER_CHECK = 100;
    private static final int MAX_ANNOTATION_TITLE_CHARS = 200;
    private static final int MAX_ANNOTATION_MESSAGE_CHARS = 2000;

    /**
     * Fetches every page of a paginated GitHub list endpoint and returns them as a single array.
     * Stops at a short page or after MAX_PAGES pages as a safety bound.
     */
    private JsonNode fetchAllPages(java.util.function.IntFunction<ResponseEntity<String>> page) {
        ArrayNode combined = objectMapper.createArrayNode();
        for (int pageNumber = 1; pageNumber <= MAX_PAGES; pageNumber++) {
            ResponseEntity<String> response = page.apply(pageNumber);
            JsonNode parsed = parse(response);
            if (!parsed.isArray()) {
                return combined;
            }
            parsed.forEach(combined::add);
            if (parsed.size() < PAGE_SIZE) {
                break;
            }
            if (pageNumber == MAX_PAGES) {
                logger.warn("GitHub list endpoint exceeded {} pages; activity may be incomplete", MAX_PAGES);
            }
        }
        return combined;
    }

    /**
     * Fetches check-run annotations (non-replyable review findings shown on the PR's diff), bounded to
     * the first page worth of items so a chatty bot cannot flood the result.
     */
    private List<PullRequestActivityItem.Annotation> fetchCheckRunAnnotations(
            String owner, String repo, JsonNode checkRun, String token) {
        if (!checkRun.path("id").canConvertToLong()
                || checkRun.path("output").path("annotations_count").asInt(0) <= 0) {
            return List.of();
        }
        try {
            return fetchAnnotationsPage(owner, repo, checkRun.path("id").asLong(), token);
        } catch (Exception e) {
            // Annotation reads can be denied per check-run owner; degrade to no annotations instead of
            // failing the whole detail fetch.
            logger.debug(
                    "No GitHub check annotations available for check run {}: {}",
                    checkRun.path("id").asText("?"),
                    e.getMessage());
            return List.of();
        }
    }

    private List<PullRequestActivityItem.Annotation> fetchAnnotationsPage(
            String owner, String repo, long checkRunId, String token) {
        List<PullRequestActivityItem.Annotation> annotations = new ArrayList<>();
        int pages = 0;
        int page = 1;
        do {
            JsonNode batch = parse(gitHubApiClient.listCheckRunAnnotations(
                    owner, repo, checkRunId, PAGE_SIZE, page, "Bearer " + token));
            if (!batch.isArray() || batch.isEmpty()) {
                break;
            }
            for (JsonNode node : batch) {
                Integer line = null;
                JsonNode startLine = node.path("start_line");
                JsonNode endLine = node.path("end_line");
                if (startLine.isNumber()) {
                    line = startLine.asInt();
                } else if (endLine.isNumber()) {
                    line = endLine.asInt();
                }
                annotations.add(new PullRequestActivityItem.Annotation(
                        node.path("annotation_level").asText(null),
                        node.path("path").asText(null),
                        line,
                        truncateHead(node.path("title").asText(null), MAX_ANNOTATION_TITLE_CHARS),
                        truncateHead(node.path("message").asText(null), MAX_ANNOTATION_MESSAGE_CHARS)));
                if (annotations.size() >= MAX_ANNOTATIONS_PER_CHECK) {
                    return annotations;
                }
            }
            page++;
            if (batch.size() < PAGE_SIZE) {
                break;
            }
            pages++;
        } while (pages < MAX_PAGES);
        return annotations;
    }

    /** Aggregates check runs across pages into a synthetic object with a flattened check_runs array. */
    private JsonNode fetchCheckRunPages(java.util.function.IntFunction<ResponseEntity<String>> page) {
        com.fasterxml.jackson.databind.node.ObjectNode wrapper = objectMapper.createObjectNode();
        ArrayNode combined = objectMapper.createArrayNode();
        long total = 0;
        for (int pageNumber = 1; pageNumber <= MAX_PAGES; pageNumber++) {
            JsonNode parsed = parse(page.apply(pageNumber));
            JsonNode runs = parsed.path("check_runs");
            if (pageNumber == 1) {
                total = parsed.path("total_count").asLong(0);
            }
            if (runs instanceof ArrayNode runArray) {
                combined.addAll(runArray);
                if (runArray.size() < PAGE_SIZE) {
                    break;
                }
                if (pageNumber == MAX_PAGES) {
                    logger.warn("GitHub check-runs exceeded {} pages; CI state may be incomplete", MAX_PAGES);
                }
            } else {
                break;
            }
        }
        wrapper.set("check_runs", combined);
        wrapper.put("total_count", Math.max(total, combined.size()));
        return wrapper;
    }

    private JsonNode fetchStatusPages(java.util.function.IntFunction<ResponseEntity<String>> page) {
        ArrayNode combined = objectMapper.createArrayNode();
        com.fasterxml.jackson.databind.node.ObjectNode wrapper = objectMapper.createObjectNode();
        String state = "";
        String sha = "";
        long total = 0;
        for (int pageNumber = 1; pageNumber <= MAX_PAGES; pageNumber++) {
            ResponseEntity<String> response = page.apply(pageNumber);
            JsonNode parsed = parse(response);
            JsonNode statuses = parsed.path("statuses");
            if (pageNumber == 1) {
                state = parsed.path("state").asText("");
                sha = parsed.path("sha").asText("");
                total = parsed.path("total_count").asLong(0);
            }
            if (statuses instanceof ArrayNode statusArray) {
                combined.addAll(statusArray);
                if (statusArray.size() < PAGE_SIZE) {
                    break;
                }
                if (pageNumber == MAX_PAGES) {
                    logger.warn("GitHub commit statuses exceeded {} pages; CI state may be incomplete", MAX_PAGES);
                }
            } else {
                break;
            }
        }
        wrapper.put("state", state);
        wrapper.put("sha", sha);
        wrapper.put("total_count", total);
        wrapper.set("statuses", combined);
        return wrapper;
    }

    private static String truncateHead(String text, int maxChars) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private PullRequestSnapshot toPullRequestSnapshot(JsonNode node) {
        long number = node.path("number").asLong();
        String stateStr = node.path("state").asText("");
        boolean merged = node.path("merged").asBoolean(false)
                || (!node.path("merged_at").isNull()
                        && !node.path("merged_at").asText("").isEmpty());
        PullRequestSnapshot.PullRequestState state;
        if (merged) {
            state = PullRequestSnapshot.PullRequestState.MERGED;
        } else if ("closed".equalsIgnoreCase(stateStr)) {
            state = PullRequestSnapshot.PullRequestState.CLOSED;
        } else {
            state = PullRequestSnapshot.PullRequestState.OPEN;
        }
        String url = node.path("html_url").asText("");
        String headBranch = node.path("head").path("ref").asText("");
        String baseBranch = node.path("base").path("ref").asText("");
        String headSha = node.path("head").path("sha").asText("");
        Instant mergedAt = merged ? PullRequestActivity.parseInstant(node, "merged_at") : null;
        return new PullRequestSnapshot(number, state, url, headBranch, baseBranch, headSha, mergedAt);
    }

    private JsonNode parse(ResponseEntity<String> response) {
        try {
            if (response.getBody() == null) {
                throw new IllegalStateException("Empty response from GitHub API");
            }
            return objectMapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse GitHub API response: " + e.getMessage(), e);
        }
    }
}
