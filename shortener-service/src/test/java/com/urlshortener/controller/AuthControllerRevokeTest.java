package com.urlshortener.controller;

import com.urlshortener.model.ApiKey;
import com.urlshortener.repository.ApiKeyRepository;
import com.urlshortener.service.RateLimiterService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("AuthController — revoke ownership and IP rate limit (Fix 1)")
class AuthControllerRevokeTest {

    private ApiKeyRepository repo;
    private RateLimiterService rl;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        repo = mock(ApiKeyRepository.class);
        rl = mock(RateLimiterService.class);
        controller = new AuthController(repo, rl);
    }

    @Test
    @DisplayName("Key B cannot revoke key A — responds 403 and does not touch the DB")
    void revokeOtherKeyIsForbidden() {
        UUID callerId = UUID.randomUUID();
        UUID targetId = UUID.randomUUID();
        ApiKey caller = ApiKey.builder().id(callerId).name("caller").isActive(true).build();

        HttpServletRequest req = requestWithCaller(caller);

        ResponseEntity<?> res = controller.revokeApiKey(targetId, req);

        assertEquals(403, res.getStatusCode().value());
        verify(repo, never()).findById(any());
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("Revoking your OWN key deactivates it and returns 204")
    void revokeOwnKeyWorks() {
        UUID id = UUID.randomUUID();
        ApiKey caller = ApiKey.builder().id(id).name("caller").isActive(true).build();
        when(repo.findById(id)).thenReturn(Optional.of(caller));

        ResponseEntity<?> res = controller.revokeApiKey(id, requestWithCaller(caller));

        assertEquals(204, res.getStatusCode().value());
        assertFalse(caller.getIsActive());
        verify(repo).save(caller);
    }

    @Test
    @DisplayName("6th key-create from same IP within the hour returns 429")
    void sixthKeyCreateFromSameIpBlocked() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/keys");
        req.addHeader("X-Real-IP", "198.51.100.42");

        // First 5 allowed, 6th blocked. The limiter is mocked so we don't need Redis.
        when(rl.isAllowed(eq("ip:createkey:198.51.100.42"), eq(5), eq(3600)))
            .thenReturn(true, true, true, true, true, false);
        when(repo.save(any(ApiKey.class))).thenAnswer(inv -> {
            ApiKey k = inv.getArgument(0);
            k.setId(UUID.randomUUID());
            return k;
        });

        int accepted = 0;
        for (int i = 0; i < 5; i++) {
            ResponseEntity<?> res = controller.createApiKey(Map.of("name", "n" + i), req);
            if (res.getStatusCode().value() == 201) accepted++;
        }
        assertEquals(5, accepted, "first 5 attempts should succeed");

        ResponseEntity<?> sixth = controller.createApiKey(Map.of("name", "n6"), req);
        assertEquals(429, sixth.getStatusCode().value());
        assertNotNull(sixth.getHeaders().getFirst("Retry-After"));
    }

    @Test
    @DisplayName("Rate-limit check uses the X-Real-IP header, not X-Forwarded-For")
    void rateLimitBucketIsNginxRealIp() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/auth/keys");
        req.setRemoteAddr("10.0.0.1");
        req.addHeader("X-Real-IP", "198.51.100.1");
        // A forged X-Forwarded-For MUST be ignored — this is the whole point.
        req.addHeader("X-Forwarded-For", "203.0.113.99, 198.51.100.1");

        when(rl.isAllowed(anyString(), anyInt(), anyInt())).thenReturn(false);

        controller.createApiKey(Map.of("name", "x"), req);

        verify(rl).isAllowed(eq("ip:createkey:198.51.100.1"), eq(5), eq(3600));
    }

    private HttpServletRequest requestWithCaller(ApiKey caller) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("resolvedApiKey", caller);
        return req;
    }
}
