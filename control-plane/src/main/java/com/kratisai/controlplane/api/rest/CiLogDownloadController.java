package com.kratisai.controlplane.api.rest;

import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.git.provider.ProviderUnavailableException;
import com.kratisai.controlplane.service.JwtService;
import com.kratisai.controlplane.service.PullRequestAgentService;
import java.io.InputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Streams a failed check's CI log to the owning sidecar. The caller presents a single-purpose
 * {@code ci_log} JWT minted by {@code env.pr_activity_item} seconds earlier; any replica can serve
 * the request because the token carries only the execution and item ids, and everything else is
 * rebuilt from the database plus the upstream CI host. Bytes stream straight from upstream into the
 * response, so no replica ever buffers or stores the log.
 */
@RestController
public class CiLogDownloadController {

    private static final Logger logger = LoggerFactory.getLogger(CiLogDownloadController.class);

    private final PullRequestAgentService pullRequestAgentService;
    private final JwtService jwtService;

    public CiLogDownloadController(PullRequestAgentService pullRequestAgentService, JwtService jwtService) {
        this.pullRequestAgentService = pullRequestAgentService;
        this.jwtService = jwtService;
    }

    @GetMapping("/ci-logs")
    public ResponseEntity<StreamingResponseBody> download(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "ci_log token required");
        }
        JwtService.CiLogGrant grant = jwtService.parseCiLogGrant(authorization.substring("Bearer ".length()));
        if (grant == null) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "expired or invalid ci_log token; re-run kratis-pr show");
        }
        InputStream stream;
        try {
            stream = pullRequestAgentService.openCheckLogStream(grant.executionId(), grant.prNumber(), grant.itemId());
        } catch (ProviderUnavailableException e) {
            logger.debug("CI log stream denied for execution {}: {}", grant.executionId(), e.getMessage());
            throw new ResponseStatusException(statusFor(e), e.getMessage());
        } catch (RpcErrorException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (Exception e) {
            logger.debug("CI log stream failed for execution {}: {}", grant.executionId(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "CI log stream failed");
        }
        if (stream == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no log is available for this check");
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(response -> {
            try (stream) {
                stream.transferTo(response);
            }
        });
    }

    private static HttpStatus statusFor(ProviderUnavailableException e) {
        Integer mapped = e.mappedStatus();
        if (mapped == null && e.getCause() instanceof HttpClientErrorException hce) {
            mapped = hce.getStatusCode().value();
            if (ProviderUnavailableException.isRateLimit(hce)) {
                mapped = 429;
            }
        }
        return switch (mapped == null ? 502 : mapped) {
            case 403 -> HttpStatus.FORBIDDEN;
            case 429 -> HttpStatus.TOO_MANY_REQUESTS;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }
}
