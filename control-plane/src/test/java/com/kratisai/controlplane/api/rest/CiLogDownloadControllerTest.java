package com.kratisai.controlplane.api.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.config.AuthProperties;
import com.kratisai.controlplane.git.provider.ProviderUnavailableException;
import com.kratisai.controlplane.service.JwtService;
import com.kratisai.controlplane.service.PullRequestAgentService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

/** Grant model: single-purpose JWT, execution+prNumber+itemId pinned, mapped HTTP statuses. */
class CiLogDownloadControllerTest {

    private static final String JWT_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final PullRequestAgentService pullRequestAgentService = mock(PullRequestAgentService.class);
    private final JwtService jwtService = new JwtService(authProperties());
    private CiLogDownloadController controller;

    private static AuthProperties authProperties() {
        AuthProperties properties = new AuthProperties();
        properties.setSecret(JWT_SECRET);
        return properties;
    }

    @BeforeEach
    void setUp() {
        controller = new CiLogDownloadController(pullRequestAgentService, jwtService);
    }

    private String mintedToken(UUID executionId, long prNumber, String itemId) {
        return jwtService.generateCiLogToken(executionId, prNumber, itemId);
    }

    private org.springframework.http.HttpStatusCode statusOf(Runnable call) {
        try {
            call.run();
        } catch (ResponseStatusException e) {
            return e.getStatusCode();
        }
        throw new IllegalStateException("expected a ResponseStatusException");
    }

    @Test
    void streamsTheGrantedLogWithBearerAuth() {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(executionId, 42L, "check:99"))
                .thenReturn(new ByteArrayInputStream("BUILD LOG".getBytes(StandardCharsets.UTF_8)));

        ResponseEntity<?> response = controller.download("Bearer " + token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.TEXT_PLAIN);
    }

    @Test
    void rejectsMissingAndInvalidTokens() {
        assertThat(statusOf(() -> controller.download(null))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(statusOf(() -> controller.download("Bearer not-a-jwt"))).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void aMissingUpstreamLogSurfacesAsNotFound() {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(executionId, 42L, "check:99"))
                .thenReturn(null);

        assertThat(statusOf(() -> controller.download("Bearer " + token))).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void permissionDeniedSurfacesAsForbidden() {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(executionId, 42L, "check:99"))
                .thenThrow(ProviderUnavailableException.permissionDenied(
                        "GitHub", "the Actions read permission", new IllegalStateException("upstream")));

        assertThat(statusOf(() -> controller.download("Bearer " + token))).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void rateLimitedSurfacesAsTooManyRequests() {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(executionId, 42L, "check:99"))
                .thenThrow(ProviderUnavailableException.rateLimited("GitHub", new IllegalStateException("upstream")));

        assertThat(statusOf(() -> controller.download("Bearer " + token))).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void streamingBodyDeliversTheRawBytesAndClosesTheUpstream() throws Exception {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(executionId, 42L, "check:99"))
                .thenReturn(new ByteArrayInputStream("RAW LOG BYTES".getBytes(StandardCharsets.UTF_8)));

        ResponseEntity<?> response = controller.download("Bearer " + token);

        var body = (org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody) response.getBody();
        assertThat(body).isNotNull();
        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        body.writeTo(sink);
        assertThat(sink.toString(StandardCharsets.UTF_8)).isEqualTo("RAW LOG BYTES");
    }

    @Test
    void unexpectedFailuresSurfacesAsBadGateway() {
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(any(), eq(42L), eq("check:99")))
                .thenThrow(new ProviderUnavailableException("transport exploded", new RuntimeException("io")));

        assertThat(statusOf(() -> controller.download("Bearer " + token))).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void foreignPrNumberSurfacesAsNotFound() {
        // The pin refuses to resolve the grant's PR once it is gone: the provider layer must
        // surface the RpcErrorException ("Pull request 42 was not found") as a 404, not a 502.
        UUID executionId = UUID.randomUUID();
        String token = mintedToken(executionId, 42L, "check:99");
        when(pullRequestAgentService.openCheckLogStream(eq(executionId), eq(42L), eq("check:99")))
                .thenThrow(new com.kratisai.controlplane.api.wsdto.RpcErrorException(
                        com.kratisai.controlplane.api.wsdto.JsonRpcError.InvalidParams(
                                "Pull request 42 was not found")));

        assertThat(statusOf(() -> controller.download("Bearer " + token))).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
