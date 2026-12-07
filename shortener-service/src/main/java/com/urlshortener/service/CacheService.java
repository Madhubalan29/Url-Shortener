package com.urlshortener.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * Redis caching layer for URL mappings.
 *
 * Fix 2: the old no-TTL overload `cacheUrl(code, url)` used a fixed 24h TTL
 * regardless of when the link expired, so an expired link was still served
 * from Redis. All writes now require an explicit TTL — the caller
 * (`UrlService.cacheTtlFor`) decides based on remaining lifetime.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CacheService {

    private final StringRedisTemplate redisTemplate;

    private static final String URL_CACHE_PREFIX = "url:";

    public void cacheUrl(String shortCode, String longUrl, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            // Belt-and-braces: callers shouldn't pass a dead TTL, but if one
            // slips through we silently skip the write rather than call
            // Redis with EX 0.
            return;
        }
        String key = URL_CACHE_PREFIX + shortCode;
        try {
            redisTemplate.opsForValue().set(key, longUrl, ttl);
            log.debug("Cached URL mapping: {} -> {} (TTL: {})", shortCode, longUrl, ttl);
        } catch (Exception e) {
            log.warn("Failed to cache URL mapping for {}: {}", shortCode, e.getMessage());
        }
    }

    public String getCachedUrl(String shortCode) {
        String key = URL_CACHE_PREFIX + shortCode;
        try {
            String longUrl = redisTemplate.opsForValue().get(key);
            if (longUrl != null) {
                log.debug("Cache HIT for: {}", shortCode);
            } else {
                log.debug("Cache MISS for: {}", shortCode);
            }
            return longUrl;
        } catch (Exception e) {
            log.warn("Failed to read cache for {}: {}", shortCode, e.getMessage());
            return null;
        }
    }

    public void evictUrl(String shortCode) {
        String key = URL_CACHE_PREFIX + shortCode;
        try {
            redisTemplate.delete(key);
            log.debug("Evicted cache for: {}", shortCode);
        } catch (Exception e) {
            log.warn("Failed to evict cache for {}: {}", shortCode, e.getMessage());
        }
    }
}
