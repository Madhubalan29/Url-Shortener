# Fix notes

One short section per fix. Audience: future me, interviewers, and anyone
reading the branch for review. Numbers below come from commands I actually
ran; anything I could not verify is called out explicitly.

## Baseline (before any fix)

- `mvn test` in `shortener-service` only ran after `mvn clean` and
  `JAVA_HOME=C:\Program Files\Java\jdk-21`. The previous `target/` held
  Java-8 class files from the environment's default `java` (Corretto 8),
  and Spring Boot 3.3.5 bytecode is version 61 (Java 17+); Surefire died
  during JUnit discovery with `ClassFormatError: Invalid method Code length 0 in class file com/urlshortener/dto/ShortenRequest`. After clean + JDK 21: **26/26 pass** (10 `UrlServiceTest`, 16 `Base62EncoderTest`).
- `mvn test` in `analytics-consumer`: **0 tests existed** (no `src/test` tree). Build succeeded trivially.
- `docker compose up --build`: attempted. The host already lacked `docker` on PATH, but Docker Desktop at `C:\Program Files\Docker\Docker\resources\bin\docker.exe` reported `Server Version: 29.4.3`. The actual `compose up -d --build` run spent the whole window pulling Postgres/Redis/Kafka/Nginx images and the background task failed with exit 1 before any container had started. I did not reattempt in this session, so the live-stack probes below are documented as **unverified from a running stack** — the file-level reasoning is still there, but a human should run `curl -i localhost/health` etc. after a successful `compose up`.
- Stray `0.30.0/` directory at repo root (untracked). Left alone — likely leftover from a shell `pip install "<pkg> >= 0.30.0"` that got mis-parsed as a redirect.

---

## Fix 0 (branch: `fix/0-quick-wins`)

### 0.1 — Nginx `/health` was shadowed by the short-code regex location

- **Problem.** `nginx/nginx.conf` had `location /health { ... }` *after* `location ~ "^/([a-zA-Z0-9]{1,10})$"`. Nginx matches regex locations before plain-prefix ones (nginx docs §"location directive"), so `GET /health` was 1–10 alphanumerics and would be routed to the Java service, not Nginx's canned 200.
- **Change.** Moved health to an **exact-match** `location = /health { ... }` (highest priority among static locations) and placed it before the regex block. Also removed the stale `/swagger-ui/` and `/v3/api-docs` locations — the app serves docs under `/api/docs` and `/api/swagger-ui`, so those two blocks matched nothing. Added a comment noting that any future one-segment SPA route (`/login`, `/signup`) would also be captured by the short-code regex and 404 against the Java service; the mitigation is to put SPA routes under a prefix such as `/app/*`.
- **Proof.** `curl -i localhost/health` against the running stack — **not run this session** (see Baseline). Reviewed the nginx matching rules in the config file; the code change is the proof. Interview framing: nginx's location priority is `=` > `^~` > longest regex > longest prefix, so a plain prefix location can be silently overridden by a regex unless you lock it with `=` (exact) or `^~` (prefix wins over regex).

### 0.2 — Possible `..` auth bypass in `ApiKeyFilter`

- **Problem.** `SecurityConfig.ApiKeyFilter` used `request.getRequestURI()` directly and allowed anything starting with `/api/docs` or `/api/swagger-ui` through unauthenticated. Two attack shapes: `GET /api/docs/../v1/urls/<code>` (if the raw URI reached the filter) and `GET /api/docsmalicious` (adjacent prefix — `startsWith("/api/docs")` is true). Tomcat normally normalises `..` before the servlet sees it, but relying on that is fragile across container upgrades and Spring configurations.
- **Change.** Filter now uses `servletPath + pathInfo` (the normalised view the servlet container built), URL-decodes once via Spring's `UriUtils.decode`, and rejects any path containing `..` or `//` before even looking at the allow-list. The allow-list is now a `Set<String>` of exact paths (`/api/docs`, `/api/swagger-ui`) plus explicit prefix-with-slash variants (`/api/docs/`, `/api/docs.`, etc.), so `/api/docsmalicious` falls through to the auth check.
- **Test.** `shortener-service/src/test/java/com/urlshortener/config/ApiKeyFilterTest.java` — four cases: `..` traversal → 401; adjacent-prefix `/api/docsmalicious` → 401; real docs paths still 200; protected path 401 without key / admitted with a real key.
- **Result.** 4/4 pass as part of `mvn test` (14/14 total in shortener-service).
- **Interview framing.** Never trust the raw URI for an allow-list. Two things conspire against you: path traversal (`..`) and prefix-overflow (`/api/docsmalicious`). The fix is to decode once, reject traversal, then match exact-or-slash-delimited-prefix.

### 0.3 — Frontend: API key reveal, header health badge, honest stat labels

- **Problem.** `App.jsx#handleCreateKey` set `apiKey` immediately, re-rendering into the dashboard view, so the one-time "Your API Key — save it, it won't be shown again!" block never appeared. Header's "System Online" badge was a static string. The stat cards claimed "Active URLs" and "Total Clicks" over the *first page of 20 URLs*, so a user with 500 URLs would read "20 / Total Clicks: 12" and think they'd lost data.
- **Change.** `App.jsx` now stages `newKeyData` without storing or activating it; the user sees the raw key, a Copy button, and an explicit "I've saved it — continue" confirm button before the dashboard loads. `Header.jsx` polls `/health` (or `${VITE_API_URL}/actuator/health`) every 15 s and renders `online` / `offline` / `checking…` with its own CSS class so dot colour can follow. `StatsCards.jsx` now labels numbers as "URLs loaded (this page)" and "Clicks on loaded URLs", and the "Top Country" tile is **removed** rather than showing "—" while no GeoIP lookup exists.
- **Proof.** UI changes — I cannot verify in a browser this session (no running stack). Reviewer should `npm run dev` and walk the setup → dashboard flow once.
- **Safer-choice note.** For the "Top Country" tile I chose to hide rather than leave the "—" placeholder; the chart in `AnalyticsChart.jsx` is likewise hidden when `country` is null/"unknown" for every row. Fix 0.9 keeps GeoIP in the backlog — see below.
- **Interview framing.** Showing a secret once is a security UX pattern: the system has it, the user has it, nobody else does. Switching screens before the user has it is a silent data-loss bug.

### 0.4 — Secrets committed in `application.yml`

- **Problem.** `shortener_secret_123` lived in both `application.yml` files and in `docker-compose.yml`'s default. Anyone who cloned the repo got valid dev creds, and any production boot that forgot to set the env var silently used the dev password.
- **Change.** Both `application.yml` files now have `password: ${SPRING_DATASOURCE_PASSWORD}` — no default, so Spring Boot fails property resolution at startup. `docker-compose.yml` similarly uses `${POSTGRES_PASSWORD:?POSTGRES_PASSWORD must be set in .env}` so `docker compose up` errors out loudly rather than booting with the old literal. `.env.example` now says `POSTGRES_PASSWORD=change_me`.
- **Action for Madhu:** **rotate `shortener_secret_123` anywhere it was used** — any shared dev DB, Render/hosted deployments, teammates' machines. Git history still contains the string; a full scrub would need `git filter-repo` or similar, and it's up to you whether this repo is public-enough to justify that.
- **Interview framing.** "Secrets in source" is one of the OWASP top-10. The fix has two parts: remove the default, AND force a loud failure rather than a quiet one so you find out at deploy time rather than when the dev password shows up in prod access logs.

### 0.5 — Dead / misleading config and unused code

- `analytics-consumer/application.yml` listed `spring.kafka.consumer.*` and `app.batch.*` blocks that the hand-built `DefaultKafkaConsumerFactory` in `KafkaConsumerConfig` **ignores** (Spring Boot defers to the bean when one is provided). Removed both. Added a comment pointing future me at `KafkaConsumerConfig` as the single source of truth for consumer tuning. `bootstrap-servers` and `consumer.group-id` stay in YAML because the Java file reads them via `@Value`.
- `AnalyticsConsumerApplication` had `@EnableScheduling` but nothing in the consumer is `@Scheduled`. Removed, with a one-liner comment so the next reviewer doesn't re-add it reflexively.
- Removed unused `TimeUnit` imports in `CacheService` and `RateLimiterService`. Removed the unused `urlMappingRepository` field from `AnalyticsService` (shortener side; it was never read).

### 0.6 — Actuator health switches turned on

- **Problem.** Both services had `management.health.{db,kafka,redis}.enabled: false`. The actuator endpoint therefore always said `UP`, which made Docker `healthcheck`s and any Render/K8s probe worthless — you cannot alert on a healthchecksig that cannot fail.
- **Change.** Shortener: `db` + `redis` health **on**. Spring Boot's `KafkaHealthIndicator` auto-registers whenever `spring-kafka` is on the classpath; there is **no** `management.health.kafka.enabled` key in the actuator schema, so I did not add one (my first attempt tripped the YAML schema warning — kept the removal with a comment explaining the auto-registration). Consumer: `db` on; it doesn't use Redis and the auto-registered Kafka indicator covers Kafka. Both services now expose `health,info` only.
- `docker-compose.yml` now has `healthcheck:` blocks on both Java services using `wget -q -O - http://localhost:$PORT/actuator/health | grep -q '"status":"UP"'` (wget comes from BusyBox in the Alpine JRE base image).
- **Safer-choice note.** The previous commit that turned these off referenced "Render health check timeouts". If that returns, prefer raising Render's initial-delay over disabling the probes — a probe that cannot fail is an outage detector that cannot detect.
- **Interview framing.** Liveness without failure modes is theatre; make sure your probe actually reads a dependency.

### 0.7 — `RateLimiterService` built a new `DefaultRedisScript` per call

- **Problem.** `new DefaultRedisScript<>(RATE_LIMIT_SCRIPT, Long.class)` ran inside `isAllowed`. That object keeps the script's SHA cache internally, so allocating a fresh one on every call also throws away that cache and makes the first `EVAL` in each call re-send the script body.
- **Change.** Hoisted to `private static final DefaultRedisScript<Long> RATE_LIMIT_REDIS_SCRIPT = ...` and have `execute` reuse it. Behaviour identical; one allocation ever, SHA cached. Kept the Lua source as a separate constant so the script's logic still reads top-to-bottom. Also noted in a comment that this is a **fixed-window counter** today, which Fix 3 replaces with a real token bucket.
- **Interview framing.** `DefaultRedisScript` is stateful on purpose — moving it to a constant turns `SCRIPT LOAD + EVALSHA` back into the cheap case. The cost before the fix is one extra `EVAL` (sends the whole script) per instance per JVM lifetime, not per call — but there's zero reason to pay it twice.

### 0.8 — `parseDeviceType` branch ordering

- **Problem.** The old code was `if mobile || android || iphone` → then `tablet` → then `bot` → else `desktop`. Googlebot's `User-Agent` on the mobile crawler contains "Mobile", so it was labelled `mobile` instead of `bot`. iPads do not contain "tablet" (they say "iPad"), and Android tablets usually drop the "Mobile" token — both fell through to `desktop`.
- **Change.** New order: `bot → tablet → mobile → desktop`, with "ipad" and `android && !mobile` added to the tablet branch. Method made package-private + static so the test can call it without a Spring context.
- **Test.** `ClickEventConsumerDeviceParseTest` runs 15 cases (one bot UA per common bot family including Googlebot-Mobile; two tablet shapes; two mobile shapes; three desktop shapes; null/blank/whitespace for `unknown`). **15/15 pass.**
- **Interview framing.** User-Agent parsing is not for the faint of heart; the point of the test is that the UA string "contains the word 'Mobile'" doesn't mean "is a phone". For production, use a maintained library (UADetector, Browscap) rather than string contains.

### 0.9 — Country analytics was always "unknown"

- **Problem.** Nothing in the pipeline populates `ClickAnalytics.country`. The frontend was rendering a chart titled "Top Countries" containing a single `Unknown` bar, which looks broken.
- **Decision.** **Hide, don't fake.** Both the stat tile ("Top Country") and the chart card now disappear until there's non-"unknown" data. I did not implement a real GeoIP lookup this round — MaxMind GeoLite2 requires a licence acceptance and a DB file (~75 MB) that I can't commit, and adding the lookup properly belongs with Fix 2's `recordClick` changes (that's where the IP is in hand). Captured in the FIX_NOTES backlog below.
- **Interview framing.** Faking a value to make a chart non-empty is the wrong shape of help. Hide the UI until there is real data; keep the feature flag honest.

### 0.10 — Delete `Base62Encoder` and its test; correct the README

- **Problem.** `Base62Encoder` was referenced only by its own test. Live short codes are generated inline in `UrlService.generateUniqueShortCode()` using `SecureRandom` + a 62-char alphabet, so the "Base62 of a sequential id" claim in the README was false. A README inviting an interviewer to ask about Base62-of-id → "actually it's random" is a worse starting point than just describing what we do.
- **Change.** Deleted `util/Base62Encoder.java` and `test/util/Base62EncoderTest.java`. Dropped the import from `UrlService`. Rewrote the README's "Why Base62 over UUID?" section to describe random 7-char codes over `[0-9a-zA-Z]` and said so in `UrlService`'s javadoc too.
- **Interview framing.** Random short codes trade one attribute (sequential-id compressibility) for another (unguessability). Both are fine; the only wrong answer is a README that doesn't match the code.

### 0.11 — Weak `encodePaddedNoOp` test

- Resolved by 0.10 (deleted along with `Base62EncoderTest`). The assertion `length() >= 3` could not fail — padding only *adds* characters.

---

## Open items that touch Fix 0's surface but belong to later fixes

- **Shortener on `8080:8080` is reachable around Nginx.** This is intentional for `docker compose up` on a dev box, but a prod deploy should either drop the published port or front it with Nginx + a bind-mount firewall. Fix 1.3 revisits this when it moves API-key creation to an IP-rate-limited endpoint.
- **Lombok 1.18.44.** The parent BOM manages Lombok at 1.18.34; both poms override to `1.18.44`. That version string was never published to Maven Central, so either the local `~/.m2` has a snapshot or it's resolving to 1.18.44-SNAPSHOT somehow. Did not touch it in this branch — that's a dependency risk discussion, not a Fix 0 line item — but flagging it here.
- **Lost click try/catch in `ClickEventConsumer`.** Kept the swallow-all `try/catch` in this branch because removing it without Fix 4's `DefaultErrorHandler` + DLT in place would make a single bad event stall a partition. Comment in the file flags this.
- **GeoIP / country column.** Hidden in UI (Fix 0.9). Real lookup lives in a future branch — probably Fix 2-adjacent.
- **Baseline probes against a live stack** (nginx `/health`, `curl --path-as-is ...`). Could not verify because `docker compose up` spent the whole session pulling images and then failed. Reviewer should run them manually once the stack is up.

---

## Where the counts come from

- `shortener-service`: `mvn clean test -DskipITs` on branch `fix/0-quick-wins`, JDK 21 → `Tests run: 14, Failures: 0, Errors: 0, Skipped: 0`. 10 `UrlServiceTest` (unchanged) + 4 new `ApiKeyFilterTest`. Was 26 before (included 16 `Base62EncoderTest` deleted in 0.10).
- `analytics-consumer`: `mvn clean test` → `Tests run: 15, Failures: 0, Errors: 0, Skipped: 0`. 15 new `ClickEventConsumerDeviceParseTest` cases (was 0).
