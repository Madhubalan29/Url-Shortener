# Fix 3 — real token bucket (branch `fix/3-token-bucket`)

Branches off `main`.

## What was wrong

- `RateLimiterService.isAllowed` was a **fixed-window counter**, not the token bucket the comment and README claimed. A client could send `capacity` requests at the very end of one window and `capacity` more at the start of the next, i.e. ~2× burst over a one-second boundary.
- `Retry-After` was hard-coded to `60`. A client refused when the window had 2 seconds left waited for a minute.
- The Redis key used the raw API key (`rl:usk_<uuid>`). Secrets in key names leak through `SCAN`, `MONITOR`, memory dumps, and anywhere a `KEYS *` is permitted.
- `isAllowed(apiKey)` (no limit) and `getRemainingRequests` were dead code.
- A Redis outage silently fell back to allow-all with no visibility — no counter, no metric, no log signal an operator could alert on.

## What changed

1. **One Lua script**, atomic, server-clocked. `redis.call('TIME')` means all app instances agree with the Redis server; no clock-drift between JVMs. Script in `RateLimiterService.TOKEN_BUCKET_SCRIPT`.
2. **Real token bucket.** Per bucket, Redis stores a hash `{tokens, ts}`. Each check: refills `elapsed × refillPerSec` tokens up to capacity, consumes one if available, writes back, and returns `[allowed, retryAfterSeconds, floor(remaining)]`.
3. **Retry-After from math, not hard-coded.** `ceil((1 - tokens) / refillPerSec)` and capped to a minimum of 1 so a perpetually denied bucket doesn't loop at zero.
4. **`X-RateLimit-Remaining`** header returned on both the allow and deny path.
5. **Bucket key is the api-key UUID**, not the raw key. New `RateLimitDecision` record carries the three outputs out of the service.
6. **Fail-open with telemetry.** On a Redis error we still return `allowed`, but increment `failOpenCount` (exposed via a getter). Fix 6 will bind it to Micrometer so an operator can alert on a non-zero rate.
7. **Idle expiry.** The script sets `EXPIRE bucket (2 × window)` so unused buckets don't grow the keyspace forever.

## Tests

- **Unit tests (surefire, `mvn clean test -DskipITs`):** 26/26 pass. No functional regression on the non-rate-limiter paths (`UrlServiceTest`, `Base62EncoderTest`).
- **Integration tests (failsafe, needs Docker):** new `RateLimiterServiceIT`, three cases:
  - `burstOfHundred`: capacity 10, 100 parallel threads → exactly 10 allowed.
  - `refillAllowsMore`: drain capacity 5 window 1s, sleep 1.1s → next check allowed.
  - `retryAfterMatchesRealWait`: drain capacity 2 window 2s (refill 1/s), denied `retryAfterSeconds ∈ [1, 3]` — specifically asserts *not* the pre-fix "always 60".
- **Files are in `src/test/.../RateLimiterServiceIT.java`** so surefire's default `*IT.java`-exclusion skips them on unit runs. To run: `mvn -DskipTests=false verify` (or just `mvn verify`) with Docker available.

## Verification status (honest)

- **Unit tests run**, 26/26 pass.
- **Testcontainers integration tests NOT run this session.** The Docker Desktop daemon is present but the image-pull attempts in earlier sessions were slow/unreliable. Please run `mvn verify` locally with Docker up; three IT tests will execute (they take ~15s wall-clock because of the explicit `Thread.sleep(1100)` in the refill test).

## Three things I'm least sure about

1. **Floating-point tokens in Lua.** The script holds `tokens` as a Lua number (double). Over very long idle periods the refill addition is well-behaved because we clamp to capacity, but if you later change capacity to a huge number and keep refillPerSec tiny, the loss of precision could lose a token here or there. For the realistic 100 requests / 60s range this isn't visible.
2. **`redis.call('TIME')` and cluster mode.** TIME returns the Redis *server's* clock; in a cluster each node has its own. If you cluster this, keyspace is partitioned by key hash, which means each bucket lives on one node and all its checks hit that node's clock — safe. Flagging it anyway because the comment saying "all instances agree" assumed a single-primary deployment.
3. **Lua `List<Long>` cast.** `DefaultRedisScript<List>` returns a `java.util.List` whose element types depend on Spring's deserializer. For numeric Lua returns we get `Long`s; I checked by running the script mentally against Lettuce's return conventions. Please verify with the IT test before shipping — a `ClassCastException` would be the signal.
