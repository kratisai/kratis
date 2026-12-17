package com.kratisai.controlplane.git.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// Full status matrix of the Actions job-log redirect probe and blob stream. The probe must reuse
/// the secondary rate-limit header signature so a limiter never reads as a permission failure.
class GitHubActionsLogFetcherTest {

    private HttpServer apiServer;
    private HttpServer blobServer;
    private GitHubActionsLogFetcher fetcher;
    private String blobUrl;

    @BeforeEach
    void setUp() throws IOException {
        apiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        blobServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        apiServer.start();
        blobServer.start();
        blobUrl = "http://127.0.0.1:" + blobServer.getAddress().getPort() + "/stream";
        fetcher = new GitHubActionsLogFetcher(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                "http://127.0.0.1:" + apiServer.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        apiServer.stop(0);
        blobServer.stop(0);
    }

    /// ApiAnswers registers the job-log endpoint with the given status and headers; job 99 has a
    /// redirect target, job 98 has none.
    private void apiAnswers(int status, Consumer<com.sun.net.httpserver.Headers> headers, boolean withLocation) {
        apiServer.createContext("/repos/o/r/actions/jobs/99/logs", exchange -> {
            headers.accept(exchange.getResponseHeaders());
            if (withLocation) {
                exchange.getResponseHeaders().add("Location", blobUrl);
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    private void blobRespond(int status, String payload) {
        blobServer.createContext("/stream", exchange -> {
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    @Test
    void streamsTheBlobAfterTheRedirect() {
        apiAnswers(302, ignored -> {}, true);
        blobRespond(200, "log line\nerror line");

        try (InputStream stream = fetcher.openJobLogStream("o", "r", 99, "tok")) {
            assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("log line\nerror line");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void explicitFourTwentyNineSurfacesAsRateLimited() {
        apiAnswers(429, ignored -> {}, false);

        assertThatThrownBy(() -> fetcher.openJobLogStream("o", "r", 99, "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("rate limit")
                .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                        .isEqualTo(429));
    }

    @Test
    void headerMarkedFourOhThreeSurfacesAsRateLimited() {
        apiAnswers(403, h -> h.add("X-RateLimit-Remaining", "0"), false);

        assertThatThrownBy(() -> fetcher.openJobLogStream("o", "r", 99, "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("rate limit");
    }

    @Test
    void headerWithRetryAfterSurfacesAsRateLimited() {
        apiAnswers(403, h -> h.add("Retry-After", "30"), false);

        assertThatThrownBy(() -> fetcher.openJobLogStream("o", "r", 99, "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("rate limit");
    }

    @Test
    void plainFourOhThreeSurfacesAsPermissionDenied() {
        apiAnswers(403, ignored -> {}, false);

        assertThatThrownBy(() -> fetcher.openJobLogStream("o", "r", 99, "tok"))
                .isInstanceOf(ProviderUnavailableException.class)
                .hasMessageContaining("permission denied")
                .satisfies(e -> assertThat(((ProviderUnavailableException) e).mappedStatus())
                        .isEqualTo(403));
    }

    @Test
    void missingJobLogSurfacesAsNull() {
        apiAnswers(404, ignored -> {}, false);

        assertThat(fetcher.openJobLogStream("o", "r", 99, "tok")).isNull();
    }

    @Test
    void redirectWithoutLocationSurfacesAsNull() {
        apiAnswers(302, ignored -> {}, false);

        assertThat(fetcher.openJobLogStream("o", "r", 99, "tok")).isNull();
    }

    @Test
    void nonTwoHundredBlobStatusSurfacesAsNull() {
        apiAnswers(302, ignored -> {}, true);
        blobRespond(410, "gone");

        assertThat(fetcher.openJobLogStream("o", "r", 99, "tok")).isNull();
    }

    @Test
    void redirectWithoutLocationNeverContactsTheBlob() {
        apiAnswers(302, ignored -> {}, false);

        assertThat(fetcher.openJobLogStream("o", "r", 99, "tok")).isNull();
    }
}
