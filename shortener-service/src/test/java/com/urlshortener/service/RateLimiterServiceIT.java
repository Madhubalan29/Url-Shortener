package com.urlshortener.service;

import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for the real token-bucket limiter.
 *
 * Requires Docker on PATH. If not available Testcontainers fails the test
 * fast with its own readable "Could not find a valid Docker environment"
 * message — intentional; the point is to prove the Lua script behaves as
 * advertised, which can only be done against real Redis.
 */
@Testcontainers
@DisplayName("RateLimiterService — real Redis via Testcontainers")
class RateLimiterServiceIT {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    private RateLimiterService limiter;
    private LettuceConnectionFactory cf;

    @BeforeEach
    void setUp() {
        cf = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        cf.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(cf);
        limiter = new RateLimiterService(template);
        ReflectionTestUtils.setField(limiter, "defaultCapacity", 10);
        ReflectionTestUtils.setField(limiter, "defaultWindowSeconds", 10);
    }

    @AfterEach
    void tearDown() {
        if (cf != null) cf.destroy();
    }

    @Test
    @DisplayName("Capacity 10, 100 parallel requests: exactly 10 allowed")
    void burstOfHundred() throws Exception {
        int parallel = 100;
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(parallel);

        String bucket = "it-burst-" + System.nanoTime();
        for (int i = 0; i < parallel; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (limiter.check(bucket, 10, 10).allowed()) {
                        allowed.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS), "requests should finish within 15s");
        pool.shutdown();

        assertEquals(10, allowed.get(),
                "token bucket of capacity 10 must allow exactly 10 of the burst");
    }

    @Test
    @DisplayName("After one refill interval more tokens become available")
    void refillAllowsMore() throws Exception {
        String bucket = "it-refill-" + System.nanoTime();
        // Drain the bucket (capacity 5, window 1s → refills 5/sec).
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.check(bucket, 5, 1).allowed(), "pre-drain " + i);
        }
        assertFalse(limiter.check(bucket, 5, 1).allowed(), "6th in the same tick should be denied");

        // Wait just over one second: a full refill should have landed.
        Thread.sleep(1_100);

        assertTrue(limiter.check(bucket, 5, 1).allowed(),
                "after a ~1s wait with refill=5/sec, a request should pass again");
    }

    @Test
    @DisplayName("Retry-After seconds is close to the real refill wait")
    void retryAfterMatchesRealWait() {
        String bucket = "it-retry-" + System.nanoTime();
        // capacity 2, window 2s → refill 1 token/sec. Drain:
        assertTrue(limiter.check(bucket, 2, 2).allowed());
        assertTrue(limiter.check(bucket, 2, 2).allowed());

        RateLimitDecision denied = limiter.check(bucket, 2, 2);
        assertFalse(denied.allowed());
        // We just drained to ~0 tokens. 1/refill = 1 second for the next token.
        // Allow some slack for scheduling jitter but not the pre-fix "always 60".
        assertTrue(denied.retryAfterSeconds() >= 1 && denied.retryAfterSeconds() <= 3,
                "retryAfterSeconds should be ~1s for refill=1/s, got " + denied.retryAfterSeconds());
    }
}
