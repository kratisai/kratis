package com.kratisai.controlplane.git.provider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Opens a GitHub Actions job log as a byte stream via the 302 target: the API answers the job-log
 * request with a redirect to a short-lived signed blob URL, which is followed manually (and without
 * the auth header, so range-free downloads also bypass API rate limits).
 */
@Component
public class GitHubActionsLogFetcher {

    private static final Logger logger = LoggerFactory.getLogger(GitHubActionsLogFetcher.class);

    private static final String ACTIONS_API_BASE = "https://api.github.com";

    private final HttpClient client;
    private final String apiBase;

    public GitHubActionsLogFetcher() {
        this(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .connectTimeout(Duration.ofSeconds(10))
                        .build(),
                ACTIONS_API_BASE);
    }

    GitHubActionsLogFetcher(HttpClient client, String apiBase) {
        this.client = client;
        this.apiBase = apiBase;
    }

    InputStream openJobLogStream(String owner, String repo, long jobId, String token) {
        try {
            String logUrl = resolveRedirect(owner, repo, jobId, token);
            if (logUrl == null) {
                return null;
            }
            HttpResponse<InputStream> response =
                    client.send(openStream(logUrl), HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                response.body().close();
                logger.debug("GitHub Actions log stream for job {} returned {}", jobId, response.statusCode());
                return null;
            }
            return response.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ProviderUnavailableException("GitHub Actions log stream failed: " + e.getMessage(), e);
        }
    }

    private String resolveRedirect(String owner, String repo, long jobId, String token)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiBase + "/repos/" + owner + "/" + repo + "/actions/jobs/" + jobId + "/logs"))
                .header("Accept", "application/vnd.github.v3+json")
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        int status = response.statusCode();
        if (status == 302) {
            return response.headers().firstValue("Location").orElse(null);
        }
        if (status == 429 || (status == 403 && isSecondaryRateLimit(response.headers()))) {
            throw ProviderUnavailableException.rateLimited("GitHub", null);
        }
        if (status == 403) {
            throw ProviderUnavailableException.permissionDenied("GitHub", "the Actions read permission", null);
        }
        if (status == 404) {
            return null;
        }
        logger.debug("GitHub Actions job-log redirect for job {} returned {}", jobId, status);
        return null;
    }

    /** Mirrors the secondary-rate-limit header signature that {@code isRateLimit} checks on 403s. */
    private static boolean isSecondaryRateLimit(java.net.http.HttpHeaders headers) {
        String remaining = headers.firstValue("X-RateLimit-Remaining").orElse("");
        if ("0".equals(remaining)) {
            return true;
        }
        return headers.firstValue("Retry-After").isPresent();
    }

    private static HttpRequest openStream(String url) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
    }
}
