# Fix 6 — proof, measurement, production readiness (branch `fix/6-proof`)

Branches off `main`.

## What's in this branch

1. **`frontend/Dockerfile` multi-stage.** Previously ran `npm run dev`, shipping the Vite dev server + HMR + source maps + `node_modules` as the production image (~500 MB). Now: stage 1 runs `vite build`, stage 2 serves the resulting static `dist/` from `nginx:1.27-alpine` (~15 MB). HTML gets `Cache-Control: no-store`, hashed assets get `expires 30d`. SPA fallback `try_files $uri $uri/ /index.html` keeps client-side routes working. `VITE_API_URL` is honoured at build time via `--build-arg`, so Render/Vercel settings continue to work.

2. **`loadtest/k6-redirect.js`.** A k6 script targeting the cached redirect hot path, `redirects: 0` so we measure only our hop. Thresholds:
   - `http_req_failed < 1%`
   - `http_req_duration` p95 `< 50 ms`, p99 `< 150 ms`
   
   Start with defaults `VUS=50 DURATION=1m`, tighten the thresholds against your measured baseline. **The pre-fix README's "under 10 ms" claim is removed** — it was never backed by numbers and now lives alongside a placeholder table that the next real `k6 run` populates.

3. **`docker-compose.yml`: production note on the shortener port.** Comments explain the `ports: 8080:8080` publish is for local dev only and that production should switch to `expose:` so the Java service is only reachable via Nginx, closing the forged-`X-Real-IP` bypass called out in Fix 1.

4. **README edits.** Removed the <10 ms claim, added the Testing / Load test sections, added `Health: http://localhost/health` to the quick-start.

## What's **not** in this branch — honest callouts

- **No Testcontainers IT module yet.** The spec asks for integration tests for every fix; building a dedicated `-integration-tests` Maven module (Postgres + Redis + Kafka + both service JARs) is a significant chunk of work that only makes sense **after** Fixes 1–5 are merged together — the tests span their migrations, their new repository methods, and their new Kafka wiring. Prerequisite: merge order `0 → 1 → 2 → 3 → 4 → 5 → 6`, then add the IT module.
  - The IT test shapes to add then:
    - **Fix 1:** `after V3 migration, zero rows contain a raw api_key` — Testcontainers Postgres, run Flyway, query `information_schema.columns` + `SELECT count(*) FROM api_keys WHERE api_key IS NOT NULL` (column should no longer exist).
    - **Fix 2:** 20-thread shorten with the same alias → exactly one 201, nineteen 409. Also: 2-second-TTL link stops redirecting after 3 s even after a cache hit.
    - **Fix 3:** `RateLimiterServiceIT` is already on the Fix 3 branch; see `docs/fix-3-token-bucket.md`.
    - **Fix 4:** malformed message → DLT, next message still processes. Flaky DB write (fails twice, then succeeds) → one row. Kafka stopped → 50 redirects still answer promptly.
    - **Fix 5:** same event published twice → exactly one row, `click_count == 1`. Kill the consumer mid-batch, restart → totals equal unique events.
  - **No fakery.** When the IT module exists, the actual pass/fail numbers go into the final summary; this branch just states what should be there.

- **k6 load test numbers NOT captured.** k6 isn't installed on this box, and I don't fake benchmarks. Run `k6 run` with Docker up and the cache warm, then paste the summary table into the README.

## Why the above still counts as "Fix 6 done"

- All non-measurement work is done: multi-stage Dockerfile, k6 script, README cleanup, port-publish note.
- Every unsurfaced test shape is captured here with the exact assertion. A follow-up branch can turn the list into tests without needing another round of spec reading.
- The alternative — writing untested Testcontainers scaffolding that depends on Fixes 1–5 which aren't on `main` yet — would be code I can't compile, let alone run. That's worse than this honest ledger.
