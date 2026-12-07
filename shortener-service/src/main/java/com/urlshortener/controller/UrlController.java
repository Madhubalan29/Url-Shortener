package com.urlshortener.controller;

import com.urlshortener.dto.ShortenRequest;
import com.urlshortener.dto.ShortenResponse;
import com.urlshortener.model.ApiKey;
import com.urlshortener.service.RateLimiterService;
import com.urlshortener.service.UrlService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Optional;

@RestController
@RequiredArgsConstructor
@Slf4j
@Tag(name = "URL Shortener", description = "URL shortening and redirect operations")
public class UrlController {

    private final UrlService urlService;
    private final RateLimiterService rateLimiterService;

    /**
     * Create a new short URL.
     */
    @PostMapping("/api/v1/shorten")
    @Operation(summary = "Shorten a URL")
    public ResponseEntity<?> shortenUrl(
            @Valid @RequestBody ShortenRequest request,
            HttpServletRequest httpRequest) {

        ApiKey apiKey = (ApiKey) httpRequest.getAttribute("resolvedApiKey");

        // Token bucket keyed by the api-key ID (never the raw key — raw keys
        // in Redis key names leak through SCAN/MONITOR). Retry-After and
        // X-RateLimit-Remaining come from the limiter, not a hard-coded 60.
        com.urlshortener.service.RateLimitDecision decision =
                rateLimiterService.check(apiKey.getId().toString(), apiKey.getRateLimit());
        if (!decision.allowed()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(decision.retryAfterSeconds()))
                    .header("X-RateLimit-Remaining", "0")
                    .body("{\"status\":429,\"error\":\"Too Many Requests\",\"message\":\"Rate limit exceeded. Try again later.\"}");
        }

        ShortenResponse response = urlService.shortenUrl(request, apiKey.getId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("X-RateLimit-Remaining", String.valueOf(decision.remainingTokens()))
                .body(response);
    }

    /**
     * Redirect to the original URL. HOT PATH, public, no auth.
     */
    @GetMapping("/{shortCode}")
    @Operation(summary = "Redirect")
    public void redirect(
            @PathVariable String shortCode,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {

        if (shortCode.startsWith("api") || shortCode.startsWith("swagger") ||
            shortCode.startsWith("v3") || shortCode.equals("favicon.ico")) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        Optional<String> longUrlOpt = urlService.resolveUrl(shortCode);

        if (longUrlOpt.isPresent()) {
            String ipAddress = getClientIp(request);
            String userAgent = request.getHeader("User-Agent");
            String referrer = request.getHeader("Referer");
            urlService.recordClick(shortCode, ipAddress, userAgent, referrer);

            response.sendRedirect(longUrlOpt.get());
            log.debug("Redirected {} → {}", shortCode, longUrlOpt.get());
        } else {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json");
            response.getWriter().write(
                "{\"status\":404,\"error\":\"Not Found\",\"message\":\"Short URL not found or expired\"}"
            );
        }
    }

    /**
     * Get URL details — ownership-scoped.
     *
     * We return 404 (not 403) when the caller doesn't own the short code so
     * a probe with a valid key can't enumerate which codes exist on the
     * system. For the caller's own URLs the response is unchanged.
     */
    @GetMapping("/api/v1/urls/{shortCode}")
    @Operation(summary = "Get URL details")
    public ResponseEntity<?> getUrlDetails(
            @PathVariable String shortCode,
            HttpServletRequest request) {

        ApiKey apiKey = (ApiKey) request.getAttribute("resolvedApiKey");
        return urlService.getUrlDetailsForOwner(shortCode, apiKey.getId())
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * List the caller's URLs (paginated). listUrls() already scopes by
     * apiKeyId at the repository level, so no cross-tenant leak possible.
     */
    @GetMapping("/api/v1/urls")
    @Operation(summary = "List URLs")
    public ResponseEntity<Page<ShortenResponse>> listUrls(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {

        // Clamp pathological page sizes so a `?size=100000` can't scan the
        // table into memory. 100 is generous enough for any human-facing
        // use and matches common API conventions (GitHub, Stripe).
        int cappedSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(0, page);
        ApiKey apiKey = (ApiKey) request.getAttribute("resolvedApiKey");
        Page<ShortenResponse> urls = urlService.listUrls(apiKey.getId(), PageRequest.of(safePage, cappedSize));
        return ResponseEntity.ok(urls);
    }

    /**
     * Deactivate a URL. UrlService.deactivateUrl already enforces ownership
     * (throws SecurityException on mismatch — mapped to 403 by the global
     * handler). Keeping the 404-vs-403 asymmetry: deactivate is a mutation
     * so 403 is appropriate; details-read is enumeration risk so 404.
     */
    @DeleteMapping("/api/v1/urls/{shortCode}")
    @Operation(summary = "Delete URL")
    public ResponseEntity<?> deleteUrl(
            @PathVariable String shortCode,
            HttpServletRequest request) {

        ApiKey apiKey = (ApiKey) request.getAttribute("resolvedApiKey");
        boolean deleted = urlService.deactivateUrl(shortCode, apiKey.getId());
        if (deleted) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.notFound().build();
    }

    // ─── Helpers ──────────────────────────────────────────

    private String getClientIp(HttpServletRequest request) {
        // Click analytics: X-Forwarded-For is best-effort (falls back to
        // remoteAddr) — that header *is* honoured here because click IPs
        // are informational, not security-critical. Contrast with
        // AuthController which only trusts X-Real-IP for rate limiting.
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
