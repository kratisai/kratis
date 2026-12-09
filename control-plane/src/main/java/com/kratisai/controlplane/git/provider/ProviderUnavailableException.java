package com.kratisai.controlplane.git.provider;

import org.springframework.http.HttpHeaders;
import org.springframework.web.client.HttpClientErrorException;

public class ProviderUnavailableException extends RuntimeException {
    public ProviderUnavailableException(String message) {
        super(message);
    }

    public ProviderUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public static boolean isForbidden(Throwable cause) {
        if (!(cause instanceof HttpClientErrorException e)) {
            return false;
        }
        if (e.getStatusCode().value() != 403 && e.getStatusCode().value() != 429) {
            return false;
        }
        return !isRateLimit(e);
    }

    public static boolean isRateLimit(Throwable cause) {
        if (!(cause instanceof HttpClientErrorException e)) {
            return false;
        }
        int status = e.getStatusCode().value();
        if (status == 429) {
            return true;
        }
        HttpHeaders headers = e.getResponseHeaders();
        if (status != 403 || headers == null) {
            return false;
        }
        String remaining = headers.getFirst("X-RateLimit-Remaining");
        if ("0".equals(remaining)) {
            return true;
        }
        // GitHub secondary rate limits return 403 with Retry-After; plain X-RateLimit-Reset
        // accompanies most responses and is not, on its own, evidence of exhaustion.
        return headers.getFirst("Retry-After") != null;
    }

    public static ProviderUnavailableException rateLimited(String provider, Throwable cause) {
        return new ProviderUnavailableException(
                provider + " rate limit reached; retry after the provider rate-limit window resets", cause);
    }

    public static ProviderUnavailableException forbidden(String provider, String permission, Throwable cause) {
        return new ProviderUnavailableException(
                provider + " returned 403 Forbidden for " + permission
                        + ". Check the credential's provider permissions or whether the provider rate limit was exhausted",
                cause);
    }

    public static ProviderUnavailableException permissionDenied(String provider, String permission, Throwable cause) {
        return new ProviderUnavailableException(
                provider + " permission denied. Please ensure the repository credential has " + permission, cause);
    }
}
