package com.urlshortener.controller;

import com.urlshortener.model.ApiKey;
import com.urlshortener.repository.ApiKeyRepository;
import com.urlshortener.service.RateLimiterService;
import com.urlshortener.util.ApiKeyHasher;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Authentication", description = "API key management")
public class AuthController {

    private final ApiKeyRepository apiKeyRepository;
    private final RateLimiterService rateLimiterService;

    // How many keys a single client IP may create per hour. Fives chosen as
    // generous enough for legitimate "I lost my key" retries while blocking
    // scripted abuse that would try to spray the DB.
    private static final int KEYS_PER_IP_PER_HOUR = 5;
    private static final int KEY_CREATE_WINDOW_SECONDS = 3600;

    /**
     * Create a new API key. Public (no header required) so new users can
     * bootstrap, but rate-limited per client IP to stop scripted abuse.
     * The raw key is returned in the response body ONCE — thereafter only
     * its sha256 hash lives in the DB.
     */
    @PostMapping("/keys")
    @Operation(summary = "Create API key", description = "Generate a new API key. IP-rate-limited.")
    public ResponseEntity<?> createApiKey(
            @RequestBody Map<String, String> request,
            HttpServletRequest httpRequest) {

        String ip = clientIp(httpRequest);

        // Rate-limit per client IP. The limiter key is namespaced so it can't
        // collide with the per-api-key limiter's keys.
        String limiterKey = "ip:createkey:" + ip;
        if (!rateLimiterService.isAllowed(limiterKey, KEYS_PER_IP_PER_HOUR, KEY_CREATE_WINDOW_SECONDS)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(KEY_CREATE_WINDOW_SECONDS))
                    .body(Map.of(
                            "status", 429,
                            "error", "Too Many Requests",
                            "message", "Too many key-creation attempts from this IP. Try again later."
                    ));
        }

        String name = request.getOrDefault("name", "Default");

        // Generate a secure random API key. UUID.randomUUID uses SecureRandom
        // so this is 122 bits of entropy — enough that an attacker can't
        // guess hashes by brute force.
        String rawKey = "usk_" + UUID.randomUUID().toString().replace("-", "");
        String keyHash = ApiKeyHasher.sha256Hex(rawKey);

        ApiKey apiKey = ApiKey.builder()
                .keyHash(keyHash)
                .name(name)
                .rateLimit(100)
                .createdAt(Instant.now())
                .isActive(true)
                .build();

        apiKey = apiKeyRepository.save(apiKey);
        log.info("Created API key '{}' for id={} ip={}", name, apiKey.getId(), ip);

        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "id", apiKey.getId(),
                "apiKey", rawKey,
                "name", apiKey.getName(),
                "rateLimit", apiKey.getRateLimit(),
                "message", "Store this API key securely. It will not be shown again."
        ));
    }

    /**
     * Revoke an API key. The caller may only revoke their own key — a 403
     * is returned for any other id. We use 403 rather than 404 here because
     * the id is not itself a secret (the user knows their own id), so
     * acknowledging "that id exists but isn't yours" costs nothing extra
     * while being more useful than a misleading 404.
     */
    @DeleteMapping("/keys/{id}")
    @Operation(summary = "Revoke API key", description = "Deactivate your own API key")
    public ResponseEntity<?> revokeApiKey(@PathVariable UUID id, HttpServletRequest request) {
        ApiKey caller = (ApiKey) request.getAttribute("resolvedApiKey");
        if (caller == null) {
            // The security filter should have set this; defensive 401 either way.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        if (!caller.getId().equals(id)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "status", 403,
                    "error", "Forbidden",
                    "message", "You can only revoke your own API key."
            ));
        }

        Optional<ApiKey> loaded = apiKeyRepository.findById(id);
        if (loaded.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ApiKey apiKey = loaded.get();
        apiKey.setIsActive(false);
        apiKeyRepository.save(apiKey);
        log.info("Revoked API key: {}", id);
        return ResponseEntity.noContent().build();
    }

    // ─── Helpers ──────────────────────────────────────────

    /**
     * Resolve the client IP for rate-limiting. STRICTLY from `X-Real-IP`,
     * which Nginx sets and overwrites on every hop. We never fall through
     * to `X-Forwarded-For` — the caller can forge that. When no `X-Real-IP`
     * is present we take the socket `remoteAddr`, which only works if the
     * app is reached directly (so a direct `localhost:8080` call cannot
     * spoof the IP, but the operator should still unpublish that port in
     * production — see docs/FIX_NOTES.md for the bypass risk).
     */
    private String clientIp(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
