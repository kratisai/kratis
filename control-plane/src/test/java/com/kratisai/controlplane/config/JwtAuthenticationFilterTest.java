package com.kratisai.controlplane.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.kratisai.controlplane.service.JwtService;
import jakarta.servlet.FilterChain;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Guards the ci_log shape: single-purpose tokens must never authenticate user REST routes, while
 * ordinary user JWTs keep authenticating.
 */
@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    private static final String JWT_SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Mock
    private FilterChain filterChain;

    private JwtService jwtService;
    private JwtAuthenticationFilter filter;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @BeforeEach
    void setUp() {
        AuthProperties properties = new AuthProperties();
        properties.setSecret(JWT_SECRET);
        jwtService = new JwtService(properties);
        filter = new JwtAuthenticationFilter(jwtService);
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsCiLogTokensWithoutAuthenticating() throws Exception {
        String token = jwtService.generateCiLogToken(UUID.randomUUID(), 42L, "check:99");

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(requestWithToken(token), response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertChainRan();
    }

    @Test
    void authenticatesUserJwtWithPrincipal() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.generateAccessToken(userId, "user@example.com");

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(requestWithToken(token), response, filterChain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals(
                userId, SecurityContextHolder.getContext().getAuthentication().getPrincipal());
        assertChainRan();
    }

    @Test
    void skipsAuthenticationWithoutBearerHeader() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest(), response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertChainRan();
    }

    @Test
    void rejectsTamperedTokenSilently() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(requestWithToken("tampered"), response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertFalse(response.isCommitted());
    }

    private MockHttpServletRequest requestWithToken(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }

    private void assertChainRan() throws Exception {
        org.mockito.Mockito.verify(filterChain)
                .doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
