# Fix 1 — access holes (branch `fix/1-access-holes`)

Branches off `main`, not off Fix 0, so this file is on its own path to
avoid a textual conflict with `docs/FIX_NOTES.md` from Fix 0. When both
fixes are merged, consider consolidating into a single file.

## Baseline for this branch

- Shortener tests on `main` (post-`mvn clean`): **26/26** (10 `UrlServiceTest`, 16 `Base62EncoderTest`).
- `Base62Encoder` is still present on `main`; it's deleted in Fix 0, not here.
- API keys are stored as raw strings in `api_keys.api_key` — a DB dump leaks every live key.
- `UrlController.getUrlDetails(shortCode)` and `AnalyticsController.getAnalytics(shortCode)` do no ownership check; any valid key can read any short code's details and analytics.
- `AuthController.revokeApiKey(id)` does no ownership check; any valid key can revoke any other key.
- `AuthController.createApiKey` is unauthenticated with no rate limit of any kind.
- `UrlController.shortenUrl` rate-limits by `apiKey.getApiKey()` (the raw key) as the Redis bucket name.

## 1.1 — Ownership check on `GET /api/v1/urls/{shortCode}`

- **Problem.** Any valid key could read any short code's details. Besides leaking the long URL, it let a single valid key enumerate every code on the system by brute-forcing 7-char strings.
- **Change.** `UrlController.getUrlDetails` now resolves the caller from the request attribute, and `UrlService.getUrlDetailsForOwner(shortCode, apiKeyId)` returns `Optional.empty()` both when the code doesn't exist **and** when it exists but belongs to someone else. The controller maps that to **404**, not 403 — deliberately indistinguishable, so an attacker can't learn whether a probed code exists.
- **Tests.** `UrlServiceOwnershipTest.detailsHiddenFromOtherOwner`, `detailsMissingLooksTheSameAsNotOwned`.
- **Interview framing.** This is an IDOR fix (Insecure Direct Object Reference). The nuance worth saying out loud: 403 gives up information, 404 is the privacy-preserving answer for a *read* on a resource whose existence is itself sensitive. For a *mutation* (delete) we pick 403, because by then the attacker has to know the id to try; see 1.5.

## 1.2 — Ownership check on `GET /api/v1/analytics/{shortCode}`

- **Problem.** Same IDOR shape as 1.1 but for click analytics — leaking a URL's traffic numbers to whoever asks.
- **Change.** `AnalyticsController.getAnalytics` now consults `UrlService.isOwnedBy(shortCode, apiKeyId)` before invoking the analytics service. Non-owner (or non-existent code) → 404.
- **Tests.** The ownership predicate `isOwnedBy` is covered by `UrlServiceOwnershipTest.isOwnedByAnswersBoth` and `isOwnedByUnknown`. The controller flow is thin and checked by the predicate tests.

## 1.3 — `listUrls` already scoped; left alone

- Verified: `UrlController.listUrls` → `UrlService.listUrls(apiKey.getId(), …)` → `UrlMappingRepository.findByApiKeyIdAndIsActiveTrueOrderByCreatedAtDesc`. No cross-tenant exposure. No code change; documented so future me doesn't tear it apart looking for a bug.

## 1.4 — Revoke only your own key (`DELETE /api/v1/auth/keys/{id}`)

- **Problem.** Any valid key could revoke any other key.
- **Change.** `AuthController.revokeApiKey` reads `resolvedApiKey`, compares `caller.getId()` against the path `{id}`, and returns **403** otherwise. Only owners reach `findById` + `setIsActive(false)`.
- **Why 403 here, not 404?** The id isn't a secret about someone else's data — a user always knows their own id, and the attacker only tries their own id when probing. Acknowledging "this id exists but isn't yours" costs no privacy relative to "this id doesn't exist," and giving the honest answer is kinder to the legitimate operator who typed the wrong id.
- **Test.** `AuthControllerRevokeTest.revokeOtherKeyIsForbidden` + `revokeOwnKeyWorks`.

## 1.5 — Rate-limit key creation per client IP

- **Problem.** `POST /api/v1/auth/keys` was unauthenticated AND unlimited — a script could create thousands of rows an hour.
- **Change.** `AuthController.createApiKey` now goes through `RateLimiterService.isAllowed("ip:createkey:<ip>", 5, 3600)`. A 6th request within an hour gets **429 + `Retry-After`**.
- **Where the IP comes from.** STRICTLY `X-Real-IP`, which Nginx sets and overwrites on every hop. `X-Forwarded-For` is deliberately **not** consulted — the caller can forge that. If `X-Real-IP` isn't present we fall back to `request.getRemoteAddr()`, which is only useful for a direct connection.
- **Direct-port bypass.** `docker-compose.yml` still publishes `8080:8080`, so a caller can bypass Nginx and hit the Java service directly with their own `X-Real-IP` header. That's a real hole. The right fix is to unpublish the Java port in a prod compose file (use `expose:` instead of `ports:`). Flagged here and left for Fix 6; local-dev `curl http://localhost:8080/...` still works today.
- **Test.** `AuthControllerRevokeTest.sixthKeyCreateFromSameIpBlocked` + `rateLimitBucketIsNginxRealIp` (which asserts a forged `X-Forwarded-For` is ignored).

## 1.6 — Hash API keys at rest (Flyway V3)

- **Problem.** Keys stored as `varchar(64) api_key`. A DB dump = account takeover.
- **Change.** `V3__hash_api_keys.sql`:
  1. `ALTER TABLE api_keys ADD COLUMN key_hash CHAR(64);`
  2. `CREATE EXTENSION IF NOT EXISTS pgcrypto;`
  3. `UPDATE api_keys SET key_hash = encode(digest(api_key, 'sha256'), 'hex') WHERE key_hash IS NULL;` — backfill, so old keys keep working.
  4. `ALTER … SET NOT NULL` + drop old constraint + new unique constraint and partial index on `key_hash`.
  5. Drop the plain `api_key` column.
- **Entity.** `ApiKey.apiKey` → `ApiKey.keyHash`, mapped to `key_hash`.
- **Repository.** `findByApiKeyAndIsActiveTrue(raw)` → `findByKeyHashAndIsActiveTrue(hash)`.
- **Filter.** `SecurityConfig.ApiKeyFilter` now `sha256`s the incoming header via the new `ApiKeyHasher` and looks up by hash.
- **Create flow.** `AuthController.createApiKey` generates a raw `usk_<uuid>`, hashes it, saves only the hash, and returns the raw key in the response body **once**.
- **SHA-256, not bcrypt/argon2.** Keys are 122-bit random UUIDs, so an attacker with a DB dump cannot shortcut to the raw key regardless of KDF cost. Meanwhile the hash runs on **every authenticated request** — a slow KDF would be a self-DoS. The test `ApiKeyHasherTest.shapeMatchesMigration` asserts the Java output matches Postgres' `encode(digest(..),'hex')` so lookup actually hits.

## 1.7 — Rate-limiter keyed by id, not raw key

- **Problem.** `UrlController.shortenUrl` passed `apiKey.getApiKey()` (the raw key) as the Redis bucket name. Raw secrets in Redis key names leak through `redis-cli --scan`, `MONITOR`, memory dumps.
- **Change.** `rateLimiterService.isAllowed(apiKey.getId().toString(), apiKey.getRateLimit())`. Also swapped `DefaultRedisScript` to a static final (same change as Fix 0.7 — intentional overlap, since this branch is off `main`).
- **Also removed.** The unused `isAllowed(String)` and `getRemainingRequests(String)` overloads; the rest of the service was never calling them.

## Open items I deliberately did not do this branch

- **"After migration, no row contains a raw key" test.** Needs a Testcontainers Postgres fixture that runs V1 → V2 → V3 and queries `information_schema.columns`. This branch keeps tests Mockito-only so Fix 1 doesn't drag in the Testcontainers dependency ahead of Fix 3 (which must have it). A Testcontainers integration-test module is on Fix 6.
- **Unpublishing shortener port in compose.** Called out above (1.5); Fix 6.
- **The old `..`-traversal fix in `SecurityConfig`** is **not** in this branch — it lives in Fix 0. When both branches merge, `SecurityConfig.java` needs a 3-way merge: pull in the exact-vs-prefix match from Fix 0, add the hash-on-lookup from Fix 1.

## Test counts (real `mvn clean test -DskipITs` runs on this branch)

- `shortener-service`: **37/37 pass** — 10 `UrlServiceTest` (unchanged), 16 `Base62EncoderTest` (present because Fix 0 removes it, not this branch), 4 new `UrlServiceOwnershipTest`, 4 new `AuthControllerRevokeTest`, 3 new `ApiKeyHasherTest`.
- `analytics-consumer`: unchanged on this branch (still 0 tests; this fix didn't touch the consumer).
