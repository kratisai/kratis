package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.config.AuthProperties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Guard matrix of the {@code ci_log} grant claims and purpose accessor. */
class JwtServiceTest {

    private JwtService jwtService() {
        AuthProperties properties = new AuthProperties();
        properties.setSecret("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        return new JwtService(properties);
    }

    @Test
    void grantRoundTripKeepsExecutionPrAndItem() {
        UUID executionId = UUID.randomUUID();
        JwtService.CiLogGrant grant =
                jwtService().parseCiLogGrant(jwtService().generateCiLogToken(executionId, 42L, "check:99"));

        assertThat(grant.executionId()).isEqualTo(executionId);
        assertThat(grant.prNumber()).isEqualTo(42L);
        assertThat(grant.itemId()).isEqualTo("check:99");
    }

    @Test
    void purposeClaimIsReadableAndRejectsForeignTokens() {
        JwtService service = jwtService();
        String purposeToken = service.generateCiLogToken(UUID.randomUUID(), 42L, "check:1");
        UUID userId = UUID.randomUUID();
        String userToken = service.generateAccessToken(userId, "user@example.com");

        assertThat(service.getTokenPurpose(purposeToken)).isEqualTo(JwtService.CI_LOG_PURPOSE);
        assertThat(service.getTokenPurpose(userToken)).isNull();
        assertThat(service.getTokenPurpose("tampered")).isNull();
    }

    @Test
    void userJwtNeverParsesAsCiLogGrant() {
        String userToken = jwtService().generateAccessToken(UUID.randomUUID(), "user@example.com");

        assertThat(jwtService().parseCiLogGrant(userToken)).isNull();
    }

    @Test
    void blankItemIdsNeverParseAsGrant() {
        UUID executionId = UUID.randomUUID();
        String blankItemToken = jwtService().generateCiLogToken(executionId, 42L, " ");

        assertThat(jwtService().parseCiLogGrant(blankItemToken)).isNull();
    }

    @Test
    void invalidTokensNeverParseAsGrant() {
        assertThat(jwtService().parseCiLogGrant("tampered")).isNull();
    }
}
