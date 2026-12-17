package com.kratisai.controlplane.service;

import com.kratisai.controlplane.config.AuthProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

@Service
public class JwtService {

    public static final String CI_LOG_PURPOSE = "ci_log";

    private static final Duration CI_LOG_TOKEN_TTL = Duration.ofSeconds(60);

    private final SecretKey signingKey;
    private final long accessTokenExpiration;
    private final long refreshTokenExpiration;

    public JwtService(AuthProperties authProperties) {
        this.signingKey = Keys.hmacShaKeyFor(authProperties.getSecret().getBytes(StandardCharsets.UTF_8));
        this.accessTokenExpiration = authProperties.getExpiration().toMillis();
        this.refreshTokenExpiration = authProperties.getRefreshExpiration().toMillis();
    }

    public String generateAccessToken(UUID userId, String email) {
        return generateToken(userId, email, accessTokenExpiration);
    }

    public String generateRefreshToken(UUID userId, String email) {
        return generateToken(userId, email, refreshTokenExpiration);
    }

    private String generateToken(UUID userId, String email, long expiration) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + expiration);

        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(userId.toString())
                .claim("email", email)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(signingKey)
                .compact();
    }

    public String generateAccessToken(UUID userId, String email, Map<String, Object> extraClaims) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + accessTokenExpiration);

        var builder = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(userId.toString())
                .claim("email", email)
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(signingKey);

        extraClaims.forEach(builder::claim);

        return builder.compact();
    }

    /**
     * Single-purpose download grant: no user subject, expires within a minute, and never valid on
     * user REST endpoints because the auth filter rejects purpose-scoped tokens.
     */
    public String generateCiLogToken(UUID executionId, long prNumber, String itemId) {
        Date now = new Date();
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(executionId.toString())
                .claim("purpose", CI_LOG_PURPOSE)
                .claim("prNumber", prNumber)
                .claim("itemId", itemId)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + CI_LOG_TOKEN_TTL.toMillis()))
                .signWith(signingKey)
                .compact();
    }

    /** A live ci_log grant pinned to the pull request and item it was minted from. */
    public record CiLogGrant(UUID executionId, long prNumber, String itemId) {}

    /** Returns the token's purpose claim, or null when absent/invalid. Used to reject purpose-scoped
     * tokens on user-facing routes. */
    public String getTokenPurpose(String token) {
        try {
            return parseClaims(token).get("purpose", String.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns the grant when the token is a live ci_log JWT for this service's key; otherwise null. */
    public CiLogGrant parseCiLogGrant(String token) {
        try {
            Claims claims = parseClaims(token);
            if (!CI_LOG_PURPOSE.equals(claims.get("purpose", String.class))) {
                return null;
            }
            String itemId = claims.get("itemId", String.class);
            Long prNumber = claims.get("prNumber", Long.class);
            if (itemId == null || itemId.isBlank() || prNumber == null || prNumber <= 0) {
                return null;
            }
            return new CiLogGrant(UUID.fromString(claims.getSubject()), prNumber, itemId);
        } catch (Exception e) {
            return null;
        }
    }

    public Claims parseClaims(String token) {
        return Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public boolean isTokenValid(String token) {
        try {
            Claims claims = parseClaims(token);
            return !claims.getExpiration().before(new Date());
        } catch (Exception e) {
            return false;
        }
    }

    public UUID getUserIdFromToken(String token) {
        Claims claims = parseClaims(token);
        return UUID.fromString(claims.getSubject());
    }

    public String getEmailFromToken(String token) {
        Claims claims = parseClaims(token);
        return claims.get("email", String.class);
    }

    public long getAccessTokenExpiration() {
        return accessTokenExpiration;
    }
}
