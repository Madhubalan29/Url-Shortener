package com.urlshortener.config;

import com.urlshortener.model.ApiKey;
import com.urlshortener.repository.ApiKeyRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;

/**
 * API key authentication filter.
 *
 * - Redirect endpoint (GET /{shortCode}) is PUBLIC — no auth needed
 * - All /api/* endpoints require a valid X-API-Key header, EXCEPT the small
 *   set of docs paths and the key-bootstrap endpoint listed below
 * - The resolved ApiKey entity is stored as a request attribute
 */
@Configuration
@RequiredArgsConstructor
public class SecurityConfig {

    private final ApiKeyRepository apiKeyRepository;

    @Bean
    public FilterRegistrationBean<ApiKeyFilter> apiKeyFilterRegistration() {
        FilterRegistrationBean<ApiKeyFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new ApiKeyFilter(apiKeyRepository));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(1);
        return registration;
    }

    public static class ApiKeyFilter extends OncePerRequestFilter {

        private final ApiKeyRepository apiKeyRepository;

        // Exact paths allowed without an API key. NB: `/api/docs` with no suffix
        // returns the OpenAPI JSON; the prefixed variants below cover the UI.
        private static final Set<String> PUBLIC_EXACT = Set.of(
                "/api/docs",
                "/api/swagger-ui"
        );

        // Prefixes allowed without an API key. Trailing slash is required so
        // `/api/docsmalicious` can't piggy-back on a `/api/docs` allowance.
        private static final String[] PUBLIC_PREFIXES = {
                "/api/docs/",
                "/api/docs.",
                "/api/swagger-ui/",
                "/api/swagger-ui."
        };

        public ApiKeyFilter(ApiKeyRepository apiKeyRepository) {
            this.apiKeyRepository = apiKeyRepository;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                        FilterChain filterChain) throws ServletException, IOException {

            String path = normalisedPath(request);
            if (isPublicPath(path)) {
                filterChain.doFilter(request, response);
                return;
            }

            // Allow API key creation endpoint without auth (bootstrap).
            if ("/api/v1/auth/keys".equals(path) && "POST".equalsIgnoreCase(request.getMethod())) {
                filterChain.doFilter(request, response);
                return;
            }

            String apiKeyHeader = request.getHeader("X-API-Key");
            if (apiKeyHeader == null || apiKeyHeader.isBlank()) {
                writeUnauthorized(response, "Missing X-API-Key header");
                return;
            }

            Optional<ApiKey> apiKeyOpt = apiKeyRepository.findByApiKeyAndIsActiveTrue(apiKeyHeader);
            if (apiKeyOpt.isEmpty()) {
                writeUnauthorized(response, "Invalid or inactive API key");
                return;
            }

            request.setAttribute("resolvedApiKey", apiKeyOpt.get());
            filterChain.doFilter(request, response);
        }

        /**
         * Resolve the request path we check against, after collapsing any `..`
         * or `//` segments. Using the raw request URI directly is unsafe:
         * `/api/docs/../v1/urls/x` would start with `/api/docs` but actually
         * targets `/api/v1/urls/x`. We rely on the servlet container's
         * normalised view and, as a belt-and-braces, reject requests whose
         * raw URI contains `..` segments after URL-decoding.
         */
        private String normalisedPath(HttpServletRequest request) {
            String servletPath = request.getServletPath();
            String pathInfo = request.getPathInfo();
            String path = (servletPath == null ? "" : servletPath)
                    + (pathInfo == null ? "" : pathInfo);
            if (path.isEmpty()) {
                path = request.getRequestURI();
            }
            // Decode so an encoded `%2e%2e` cannot slip past the `..` check.
            String decoded = UriUtils.decode(path, StandardCharsets.UTF_8);
            if (decoded.contains("..") || decoded.contains("//")) {
                return "/__rejected__"; // falls through to auth check → 401
            }
            return decoded;
        }

        private boolean isPublicPath(String path) {
            if (PUBLIC_EXACT.contains(path)) {
                return true;
            }
            for (String prefix : PUBLIC_PREFIXES) {
                if (path.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private void writeUnauthorized(HttpServletResponse response, String message) throws IOException {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"" + message + "\"}"
            );
        }
    }
}
