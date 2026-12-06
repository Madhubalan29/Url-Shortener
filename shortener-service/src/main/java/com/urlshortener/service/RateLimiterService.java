package com.urlshortener.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * Token bucket rate limiter using Redis.
 *
 * Uses a Lua script for atomic check-and-decrement, preventing race conditions
 * in distributed environments. Each API key gets its own bucket.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RateLimiterService {

    private final StringRedisTemplate redisTemplate;

    private static final String RATE_LIMIT_PREFIX = "rl:";

    @Value("${app.rate-limit.requests}")
    private int defaultMaxRequests;

    @Value("${app.rate-limit.window-seconds}")
    private int windowSeconds;

    /**
     * Lua script for atomic rate limiting.
     * Returns 1 if the request is allowed, 0 if rate limited.
     *
     * Logic:
     * 1. If key doesn't exist, create it with max requests and set TTL
     * 2. If remaining > 0, decrement and allow
     * 3. Otherwise, reject
     */
    private static final String RATE_LIMIT_SCRIPT =
        "local key = KEYS[1] " +
        "local max_requests = tonumber(ARGV[1]) " +
        "local window = tonumber(ARGV[2]) " +
        "local current = redis.call('GET', key) " +
        "if current == false then " +
        "  redis.call('SET', key, max_requests - 1, 'EX', window) " +
        "  return 1 " +
        "end " +
        "if tonumber(current) > 0 then " +
        "  redis.call('DECR', key) " +
        "  return 1 " +
        "end " +
        "return 0";

    private static final DefaultRedisScript<Long> RATE_LIMIT_REDIS_SCRIPT =
        new DefaultRedisScript<>(RATE_LIMIT_SCRIPT, Long.class);

    /**
     * Check if a caller is allowed under a rate limit.
     *
     * @param bucketKey   an opaque identifier for the bucket (api-key id,
     *                    "ip:createkey:1.2.3.4", etc.). Must NOT be the raw
     *                    API key — raw keys are secret and must not land
     *                    in Redis key names.
     * @param maxRequests the max requests in the window
     * @param windowSecs  the window length in seconds
     */
    public boolean isAllowed(String bucketKey, int maxRequests, int windowSecs) {
        String key = RATE_LIMIT_PREFIX + bucketKey;
        try {
            Long result = redisTemplate.execute(
                RATE_LIMIT_REDIS_SCRIPT,
                Collections.singletonList(key),
                String.valueOf(maxRequests),
                String.valueOf(windowSecs)
            );
            boolean allowed = result != null && result == 1L;
            if (!allowed) {
                log.info("Rate limit exceeded for bucket: {}", bucketKey);
            }
            return allowed;
        } catch (Exception e) {
            log.warn("Rate limiter error for {}: {} — allowing request (fail-open)", bucketKey, e.getMessage());
            // Fail-open: if Redis is down, allow the request. Fix 3 will
            // replace this with explicit metrics and consider fail-closed.
            return true;
        }
    }

    /** Per-api-key limit using the configured default window. */
    public boolean isAllowed(String bucketKey, int maxRequests) {
        return isAllowed(bucketKey, maxRequests, windowSeconds);
    }
}
