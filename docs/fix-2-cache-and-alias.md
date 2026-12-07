# Fix 2 — cache and alias bugs (branch `fix/2-cache-and-alias`)

Branches off `main`. Separate doc per branch to keep merges clean.

## What was wrong

- Read-through cache wrote a 24h TTL even when the link expired sooner, so an expired link kept serving from Redis until the entry aged out.
- `deactivateUrl` evicted inside the transaction. A reader mid-flight could re-cache the pre-delete snapshot after our eviction.
- `shortenUrl` cached before the transaction committed. A rollback left Redis with a key for a row that didn't exist.
- Alias creation was check-then-insert. Two parallel requests both passed the check; one won the DB unique index and the loser threw `DataIntegrityViolationException` → surfaced as 500.
- Alias had no format validation; anybody could claim `api` or `health` and shadow real routes.
- `size` on `GET /api/v1/urls` was unbounded — `?size=100000` would scan.
- `@URL` accepted `file:`, `ftp:`, `javascript:` and giant strings; huge `ttlDays` only failed when Postgres's timestamp range rejected the insert, as a 500.

## What changed

1. **Expiry-aware cache TTL.** `UrlService.cacheTtlFor(expiresAt, now)` returns `min(1h, remaining)` or `Duration.ZERO` if already expired. Both `shortenUrl` and `resolveUrl` go through it. `CacheService.cacheUrl` now requires a TTL — the no-TTL overload is gone. Callers that pass `ZERO` or null silently skip the write.
2. **After-commit cache ops.** `UrlService` schedules the cache write (create) and the cache evict (deactivate) via `TransactionSynchronizationManager.registerSynchronization { afterCommit }`. A rollback leaves Redis untouched. The window for a concurrent reader re-caching stale data is narrower (not zero — the FIX_NOTES on this one calls that out explicitly: the 1h TTL covers the rest).
3. **Race-safe alias insert.** `UrlMappingRepository.insertIfAbsent(...)` is a native `INSERT ... ON CONFLICT (short_code) DO NOTHING` returning affected rows. Alias → 0 rows throws `ConflictException` (→ 409). Random code → 0 rows retries up to 10 times then 409. No `catch DataIntegrityViolationException` inside the transaction (that would mark it rollback-only in JPA).
4. **Alias validation.** `^[A-Za-z0-9]{3,10}$` + a reserved-words list (`api`, `swagger`, `v3`, `health`, `actuator`, `static`, `favicon`, `robots`, `sitemap`). Bad format or reserved word → `IllegalArgumentException` → 400.
5. **Page size capped.** `listUrls` clamps `size` to `[1, 100]` and `page` to `>= 0` before building the `PageRequest`.
6. **URL and TTL validation.** `ShortenRequest` now has `@Pattern(^https?://.+)` + `@Size(max=2048)` + `@Min(1)` + `@Max(3650)` on `ttlDays`. Failures surface as 400 via `GlobalExceptionHandler`'s `MethodArgumentNotValidException` handler.
7. **New `ConflictException` → 409** handled in `GlobalExceptionHandler`.

## Tests (Mockito, `mvn clean test -DskipITs`): 29/29 pass in `shortener-service`

- `UrlServiceTest.resolveUrl_cacheMiss_dbHit` — old test rewritten: now asserts the cache TTL is `Duration.ofHours(1)` when expiry is 2h away.
- `UrlServiceTest.resolveUrl_cacheMiss_ttlCappedByExpiry` — new: expiry 10s away → cache TTL must be < 1 minute.
- `UrlServiceTest.shortenUrl_customAlias` — now exercises `insertIfAbsent → 1`.
- `UrlServiceTest.shortenUrl_duplicateAlias` — `insertIfAbsent → 0` throws `ConflictException`.
- `UrlServiceTest.shortenUrl_reservedAliasRejected` — api / swagger / v3 / health all → 400.
- `UrlServiceTest.shortenUrl_aliasBadChars` — "bad-alias" → 400.

## Deliberately not in this branch (needs Docker)

- **20-thread race test ("exactly one 201, nineteen 409")** needs a real Postgres instance to prove ON CONFLICT settles the race. Shape of the test: Testcontainers Postgres + `CompletableFuture.allOf` 20 shorten attempts for the same alias; assert exactly one success. Fix 6 adds the Testcontainers test module.
- **2s-TTL link stops redirecting after 3s even after a cache hit** needs real Redis (to observe actual TTL). Belongs to the same Fix 6 module.
- **`file:` / `javascript:` / 3000-char URL → 400** are covered by the Bean Validation annotations but only verified end-to-end when a `@WebMvcTest` or Testcontainers test runs. The annotation presence is reviewable from the DTO file.

## Three things I'm least sure about

1. **`insertIfAbsent` as `@Modifying(clearAutomatically = true)`.** This clears the persistence context after the insert, which is what we want so a subsequent `findBy...` sees fresh data; but it also detaches any entities the caller was tracking. We build the response from a hand-rolled `UrlMapping` after the insert, so it doesn't hit the context — safe. If future callers add a `findByShortCode` after a `shortenUrl` call in the same transaction, confirm it still works.
2. **After-commit eviction narrows but does not eliminate the stale-cache window.** A reader that completed its DB SELECT before our COMMIT can still write the stale value into Redis after our `evictUrl`. The 1h cache cap is the fallback. Making this bulletproof would need either a version counter in the cache value or pub/sub invalidation — out of scope here.
3. **`@Pattern` + `@URL`** are both applied. Hibernate's `@URL` validator is a bit liberal (it accepts `https://a` without a TLD). If that matters to your demo, add a stricter regex or drop `@URL`.
