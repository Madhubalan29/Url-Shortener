package com.urlshortener.service;

import com.urlshortener.dto.ShortenRequest;
import com.urlshortener.dto.ShortenResponse;
import com.urlshortener.exception.ConflictException;
import com.urlshortener.model.UrlMapping;
import com.urlshortener.repository.UrlMappingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Core URL shortening service.
 *
 * Changes in Fix 2:
 *   - Insert-or-conflict via native ON CONFLICT instead of exists-then-save.
 *   - Alias validation + reserved-words list (api/swagger/v3/health).
 *   - Cache writes and evictions are scheduled for AFTER commit so a
 *     rolled-back transaction can't leave a cache entry for a row that
 *     doesn't exist, and a concurrent read during delete can't re-populate
 *     from an about-to-be-stale row (comment notes this narrows the
 *     window, doesn't eliminate it).
 *   - Cache TTL on read-through is min(1 hour, time-left-until-expiry);
 *     already-expired rows are not cached.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UrlService {

    private static final Pattern ALIAS_PATTERN = Pattern.compile("^[A-Za-z0-9]{3,10}$");

    // Paths and words we route at the proxy layer or that are self-referential
    // API endpoints. If someone could register `api` or `health` as an alias
    // they could shadow the whole API.
    private static final Set<String> RESERVED_ALIASES = Set.of(
            "api", "swagger", "v3", "health", "actuator", "static",
            "favicon", "robots", "sitemap"
    );

    private static final Duration MAX_CACHE_TTL = Duration.ofHours(1);
    private static final int CODE_GEN_MAX_ATTEMPTS = 10;

    private final UrlMappingRepository urlMappingRepository;
    private final CacheService cacheService;
    private final AnalyticsProducer analyticsProducer;

    @Value("${app.base-url}")
    private String baseUrl;

    @Value("${app.short-code-length}")
    private int shortCodeLength;

    @Value("${app.default-ttl-days}")
    private int defaultTtlDays;

    /**
     * Create a new shortened URL.
     */
    @Transactional
    public ShortenResponse shortenUrl(ShortenRequest request, UUID apiKeyId) {
        Instant now = Instant.now();
        int ttlDays = request.getTtlDays() != null ? request.getTtlDays() : defaultTtlDays;
        Instant expiresAt = now.plus(ttlDays, ChronoUnit.DAYS);

        String shortCode;
        if (request.getCustomAlias() != null && !request.getCustomAlias().isBlank()) {
            shortCode = request.getCustomAlias().trim();
            validateAlias(shortCode);
            int inserted = urlMappingRepository.insertIfAbsent(
                    shortCode, request.getLongUrl(), now, expiresAt, apiKeyId);
            if (inserted == 0) {
                // Lost the race, OR the alias was taken earlier. Caller sees 409.
                throw new ConflictException("Custom alias '" + shortCode + "' is already taken");
            }
        } else {
            shortCode = insertWithRandomCode(request.getLongUrl(), now, expiresAt, apiKeyId);
        }

        log.info("Created short URL: {} -> {}", shortCode, request.getLongUrl());

        // Cache AFTER commit. If the transaction rolls back the Redis write
        // doesn't happen, so Redis can't hold a key for a row that isn't
        // there. Cache TTL is capped so an expiry change later isn't held
        // by a stale cache entry for 24 hours.
        Duration cacheTtl = cacheTtlFor(expiresAt, now);
        String finalShortCode = shortCode;
        String finalLongUrl = request.getLongUrl();
        afterCommit(() -> cacheService.cacheUrl(finalShortCode, finalLongUrl, cacheTtl));

        return toResponse(UrlMapping.builder()
                .shortCode(shortCode)
                .longUrl(request.getLongUrl())
                .createdAt(now)
                .expiresAt(expiresAt)
                .clickCount(0L)
                .isActive(true)
                .apiKeyId(apiKeyId)
                .build());
    }

    /**
     * Resolve a short code to the original URL. HOT PATH.
     */
    public Optional<String> resolveUrl(String shortCode) {
        String cachedUrl = cacheService.getCachedUrl(shortCode);
        if (cachedUrl != null) {
            return Optional.of(cachedUrl);
        }

        Optional<UrlMapping> mappingOpt = urlMappingRepository.findByShortCodeAndIsActiveTrue(shortCode);
        if (mappingOpt.isEmpty()) {
            return Optional.empty();
        }
        UrlMapping mapping = mappingOpt.get();
        if (mapping.isExpired()) {
            log.info("URL expired: {}", shortCode);
            return Optional.empty();
        }

        // Read-through cache: TTL capped at 1h AND at time-until-expiry, so
        // a link expiring in 10s is not held for an hour. Already-expired
        // rows handled above never reach this cache write.
        Duration ttl = cacheTtlFor(mapping.getExpiresAt(), Instant.now());
        if (!ttl.isZero() && !ttl.isNegative()) {
            cacheService.cacheUrl(shortCode, mapping.getLongUrl(), ttl);
        }
        return Optional.of(mapping.getLongUrl());
    }

    public void recordClick(String shortCode, String ipAddress, String userAgent, String referrer) {
        analyticsProducer.publishClickEvent(shortCode, ipAddress, userAgent, referrer);
    }

    /**
     * Get URL details — ownership-scoped. Returns empty for codes the caller
     * doesn't own OR codes that don't exist. The caller's controller returns
     * 404 for both cases, which matters: if we returned 403 for "exists but
     * not yours" an attacker could enumerate the system's short codes with
     * a single valid key. Blocking that enumeration is worth the
     * indistinguishable-from-missing UX.
     */
    public Optional<ShortenResponse> getUrlDetailsForOwner(String shortCode, UUID apiKeyId) {
        return urlMappingRepository.findByShortCodeAndIsActiveTrue(shortCode)
                .filter(m -> m.getApiKeyId() != null && m.getApiKeyId().equals(apiKeyId))
                .map(this::toResponse);
    }

    /** Package-private: does this short code belong to this api key? */
    public boolean isOwnedBy(String shortCode, UUID apiKeyId) {
        return urlMappingRepository.findByShortCodeAndIsActiveTrue(shortCode)
                .map(m -> m.getApiKeyId() != null && m.getApiKeyId().equals(apiKeyId))
                .orElse(false);
    }

    /**
     * List all URLs for an API key (paginated).
     */
    public Page<ShortenResponse> listUrls(UUID apiKeyId, Pageable pageable) {
        return urlMappingRepository
                .findByApiKeyIdAndIsActiveTrueOrderByCreatedAtDesc(apiKeyId, pageable)
                .map(this::toResponse);
    }

    public Optional<ShortenResponse> getUrlDetails(String shortCode) {
        return urlMappingRepository.findByShortCodeAndIsActiveTrue(shortCode)
                .map(this::toResponse);
    }

    /**
     * Deactivate a URL. Cache eviction is scheduled AFTER commit so a
     * concurrent reader that loaded the row during this transaction can
     * no longer re-cache it from a snapshot we're about to invalidate.
     *
     * NB: this narrows the stale-cache window but does not eliminate it.
     * A reader that ran its DB SELECT between our SELECT and our COMMIT
     * can still write the stale value into Redis after our eviction.
     * The 1-hour cache TTL caps the blast radius.
     */
    @Transactional
    public boolean deactivateUrl(String shortCode, UUID apiKeyId) {
        Optional<UrlMapping> mappingOpt = urlMappingRepository.findByShortCodeAndIsActiveTrue(shortCode);
        if (mappingOpt.isEmpty()) {
            return false;
        }
        UrlMapping mapping = mappingOpt.get();
        if (!mapping.getApiKeyId().equals(apiKeyId)) {
            throw new SecurityException("You do not own this URL");
        }
        mapping.setIsActive(false);
        urlMappingRepository.save(mapping);
        afterCommit(() -> cacheService.evictUrl(shortCode));
        log.info("Deactivated URL: {}", shortCode);
        return true;
    }

    @Scheduled(fixedRate = 3600000)
    @Transactional
    public void cleanupExpiredUrls() {
        int count = urlMappingRepository.deactivateExpiredUrls(Instant.now());
        if (count > 0) {
            log.info("Deactivated {} expired URLs", count);
        }
    }

    // ─── Private helpers ──────────────────────────────────

    private void validateAlias(String alias) {
        if (!ALIAS_PATTERN.matcher(alias).matches()) {
            throw new IllegalArgumentException(
                    "customAlias must be 3-10 characters, letters and digits only");
        }
        if (RESERVED_ALIASES.contains(alias.toLowerCase())) {
            throw new IllegalArgumentException("'" + alias + "' is reserved");
        }
    }

    private String insertWithRandomCode(String longUrl, Instant now, Instant expiresAt, UUID apiKeyId) {
        java.security.SecureRandom random = new java.security.SecureRandom();
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
        for (int i = 0; i < CODE_GEN_MAX_ATTEMPTS; i++) {
            StringBuilder sb = new StringBuilder(shortCodeLength);
            for (int j = 0; j < shortCodeLength; j++) {
                sb.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String code = sb.toString();
            int inserted = urlMappingRepository.insertIfAbsent(
                    code, longUrl, now, expiresAt, apiKeyId);
            if (inserted == 1) {
                return code;
            }
            log.warn("Short code collision detected: {}, retrying...", code);
        }
        throw new ConflictException(
                "Failed to generate unique short code after " + CODE_GEN_MAX_ATTEMPTS + " attempts");
    }

    /**
     * Cache TTL = min(MAX_CACHE_TTL, time-until-expiry). Returns zero
     * (caller should skip caching) if already expired or no expiry.
     */
    static Duration cacheTtlFor(Instant expiresAt, Instant now) {
        if (expiresAt == null) {
            return MAX_CACHE_TTL;
        }
        Duration remaining = Duration.between(now, expiresAt);
        if (remaining.isZero() || remaining.isNegative()) {
            return Duration.ZERO;
        }
        return remaining.compareTo(MAX_CACHE_TTL) < 0 ? remaining : MAX_CACHE_TTL;
    }

    /**
     * Run `action` after the surrounding transaction commits. If called
     * outside a transaction (e.g. from a unit test without @Transactional)
     * the action runs immediately so behaviour stays sensible either way.
     */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private ShortenResponse toResponse(UrlMapping mapping) {
        return ShortenResponse.builder()
                .shortCode(mapping.getShortCode())
                .shortUrl(baseUrl + "/" + mapping.getShortCode())
                .longUrl(mapping.getLongUrl())
                .createdAt(mapping.getCreatedAt())
                .expiresAt(mapping.getExpiresAt())
                .clickCount(mapping.getClickCount())
                .build();
    }
}
