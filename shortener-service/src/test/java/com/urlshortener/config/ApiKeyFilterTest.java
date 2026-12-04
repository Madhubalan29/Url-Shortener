package com.urlshortener.config;

import com.urlshortener.config.SecurityConfig.ApiKeyFilter;
import com.urlshortener.model.ApiKey;
import com.urlshortener.repository.ApiKeyRepository;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("ApiKeyFilter — auth-bypass regression tests")
class ApiKeyFilterTest {

    private ApiKeyRepository repo;
    private ApiKeyFilter filter;

    @BeforeEach
    void setUp() {
        repo = mock(ApiKeyRepository.class);
        filter = new ApiKeyFilter(repo);
    }

    private MockHttpServletRequest get(String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        req.setServletPath(uri);
        return req;
    }

    @Test
    @DisplayName("A path containing `..` must not be treated as the docs allow-list")
    void dotDotSegmentIsNotPublic() throws Exception {
        // `/api/docs/../v1/urls/abc` — if the filter looked at the raw string it
        // would match startsWith("/api/docs") and skip the auth check. The fix
        // decodes + rejects any `..` segment so the request falls into the
        // normal auth path and is rejected with 401 (no API key set).
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/docs/../v1/urls/abc");
        req.setServletPath("/api/docs/../v1/urls/abc");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilterInternal(req, res, chain);

        assertEquals(401, res.getStatus(), "`..` traversal must not slip past the auth check");
        verify(chain, never()).doFilter(any(), any());
        verify(repo, never()).findByApiKeyAndIsActiveTrue(anyString());
    }

    @Test
    @DisplayName("`/api/docsmalicious` must NOT be treated as docs (prefix-match without `/`)")
    void adjacentPrefixIsNotPublic() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilterInternal(get("/api/docsmalicious"), res, chain);

        assertEquals(401, res.getStatus(), "`/api/docsXYZ` must not inherit `/api/docs`'s allowance");
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("`/api/docs` itself and `/api/docs/...` are allowed without a key")
    void docsEndpointsStayPublic() throws Exception {
        for (String path : new String[]{"/api/docs", "/api/docs/", "/api/docs/anything", "/api/swagger-ui/index.html"}) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            FilterChain chain = new MockFilterChain();
            filter.doFilterInternal(get(path), res, chain);
            assertEquals(200, res.getStatus(), "docs path should pass through: " + path);
        }
    }

    @Test
    @DisplayName("A real request without an API key is 401, with a valid one it is admitted")
    void keyRequiredForProtectedPath() throws Exception {
        // No key
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        FilterChain chain1 = mock(FilterChain.class);
        filter.doFilterInternal(get("/api/v1/urls/abc"), res1, chain1);
        assertEquals(401, res1.getStatus());

        // Valid key
        ApiKey key = ApiKey.builder().id(UUID.randomUUID()).apiKey("k1").isActive(true).build();
        when(repo.findByApiKeyAndIsActiveTrue("k1")).thenReturn(Optional.of(key));

        MockHttpServletRequest withKey = get("/api/v1/urls/abc");
        withKey.addHeader("X-API-Key", "k1");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        FilterChain chain2 = new MockFilterChain();
        filter.doFilterInternal(withKey, res2, chain2);

        assertEquals(200, res2.getStatus());
        assertSame(key, withKey.getAttribute("resolvedApiKey"));
    }
}
