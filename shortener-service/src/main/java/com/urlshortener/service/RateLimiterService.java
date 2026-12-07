package com.urlshortener.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Token-bucket rate limiter in Redis, via a single atomic Lua script.
 *
 * The previous implementation was a fixed-window counter: a client could
 * send `capacity` requests at the end of one window and `capacity` more
 * at the start of the next, i.e. 2× burst over a one-second boundary.
 * It also hard-coded Retry-After to 60, and used the raw API key as the
 * Redis key name (secrets in plaintext leak through SCAN / MONITOR).
 *
 * This version:
 *   - Reads `tokens` and `last_refill` from one Redis hash per bucket.
 *   - Computes elapsed time via `redis.call('TIME')` so all app instances
 *     agree with the server clock — no drift across JVMs.
 *   - Adds elapsed × refillPerSec tokens up to capacity.
 *   - If tokens ≥ 1, deducts one and returns allowed=1.
 *   - Otherwise returns allowed=0 and `ceil((1 - tokens) / refillPerSec)`
 *     as the integer Retry-After seconds.
 *   - Sets a bucket expiry (2 × full-refill duration) so idle keys age out.
 *
 * Callers must pass an opaque bucket key (api-key UUID, ip:... namespace).
 * Raw API keys MUST NOT appear in `bucketKey`.
 *
 * Failure policy: fail-open for availability, but count failures via a
 * metric accessor so an operator can alert on Redis outages without the
 * redirect path grinding to a halt. (Fix 6 wires this into Micrometer.)
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RateLimiterService {

    private static final String BUCKET_PREFIX = "rl:tb:";

    private final StringRedisTemplate redisTemplate;

    @Value("${app.rate-limit.requests}")
    private int defaultCapacity;

    @Value("${app.rate-limit.window-seconds}")
    private int defaultWindowSeconds;

    /**
     * Lua script — runs atomically on the server. Does not use KEYS/ARGV
     * conventions beyond what's needed so the script is easier to test.
     *
     *   KEYS[1] = bucket key (hash)
     *   ARGV[1] = capacity           (integer tokens)
     *   ARGV[2] = refillPerSec       (float tokens / second)
     *   ARGV[3] = idleTtlSeconds     (integer)
     *
     * Returns: {allowed(0|1), retryAfterSeconds, floor(remaining)}
     */
    static final String TOKEN_BUCKET_SCRIPT =
        "local key = KEYS[1] " +
        "local capacity = tonumber(ARGV[1]) " +
        "local refill = tonumber(ARGV[2]) " +
        "local ttl = tonumber(ARGV[3]) " +
        "local t = redis.call('TIME') " +
        "local now = tonumber(t[1]) + tonumber(t[2]) / 1e6 " +
        "local data = redis.call('HMGET', key, 'tokens', 'ts') " +
        "local tokens = tonumber(data[1]) " +
        "local last   = tonumber(data[2]) " +
        "if tokens == nil then tokens = capacity end " +
        "if last   == nil then last = now end " +
        "local elapsed = math.max(0, now - last) " +
        "tokens = math.min(capacity, tokens + elapsed * refill) " +
        "local allowed = 0 " +
        "local retry   = 0 " +
        "if tokens >= 1.0 then " +
        "  tokens = tokens - 1.0 " +
        "  allowed = 1 " +
        "else " +
        "  retry = math.ceil((1.0 - tokens) / refill) " +
        "  if retry < 1 then retry = 1 end " +
        "end " +
        "redis.call('HSET', key, 'tokens', tokens, 'ts', now) " +
        "redis.call('EXPIRE', key, ttl) " +
        "return { allowed, retry, math.floor(tokens) }";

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
    static final DefaultRedisScript<List> SCRIPT =
        new DefaultRedisScript<>(TOKEN_BUCKET_SCRIPT, List.class);

    // Fail-open failure counter, readable by Micrometer binding (Fix 6).
    private final AtomicLong failOpenCount = new AtomicLong(0);

    /**
     * Standard check for per-api-key use. Uses the service-wide default
     * window to compute refillPerSec = capacity / window.
     */
    public RateLimitDecision check(String bucketKey, int capacity) {
        return check(bucketKey, capacity, defaultWindowSeconds);
    }

    /**
     * Check and consume one token.
     *
     * @param bucketKey   opaque id (e.g. api-key UUID). NEVER the raw key.
     * @param capacity    bucket capacity in tokens
     * @param windowSecs  the window the capacity covers (used to derive the
     *                    refill rate, = capacity / windowSecs tokens/sec)
     */
    public RateLimitDecision check(String bucketKey, int capacity, int windowSecs) {
        if (capacity <= 0 || windowSecs <= 0) {
            // Mis-configured; fail open rather than block the request.
            log.warn("Rate limiter called with capacity={} windowSecs={}; passing through", capacity, windowSecs);
            return RateLimitDecision.allowed(capacity);
        }
        double refillPerSec = (double) capacity / (double) windowSecs;
        int idleTtl = Math.max(windowSecs * 2, 60);

        try {
            @SuppressWarnings("unchecked")
            List<Long> result = (List<Long>) (List<?>) redisTemplate.execute(
                    SCRIPT,
                    Collections.singletonList(BUCKET_PREFIX + bucketKey),
                    String.valueOf(capacity),
                    String.valueOf(refillPerSec),
                    String.valueOf(idleTtl)
            );
            if (result == null || result.size() < 3) {
                failOpenCount.incrementAndGet();
                log.warn("Rate limiter: unexpected Lua return for {} — passing", bucketKey);
                return RateLimitDecision.allowed(capacity);
            }
            long allowed = result.get(0);
            long retry   = result.get(1);
            long remain  = result.get(2);
            if (allowed == 1L) {
                return RateLimitDecision.allowed(remain);
            }
            return RateLimitDecision.denied(retry);
        } catch (Exception e) {
            failOpenCount.incrementAndGet();
            log.warn("Rate limiter error for {}: {} — fail-open (count={})",
                    bucketKey, e.getMessage(), failOpenCount.get());
            return RateLimitDecision.allowed(capacity);
        }
    }

    /** Count of fail-open events since start; for metrics / alerting. */
    public long getFailOpenCount() {
        return failOpenCount.get();
    }
}
