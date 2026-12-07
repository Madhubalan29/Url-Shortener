# Fix 5 — no double counting (branch `fix/5-dedup`)

Branches off `main`.

## What was wrong

- Kafka is at-least-once. After a consumer rebalance or crash the same click could be delivered twice → two rows in `click_analytics` → two increments on `url_mappings.click_count`.
- The consumer also issued one counter bump per event. A batch of 100 clicks for a single short code = 100 separate `UPDATE` statements.

## What changed

1. **`event_id` on `ClickEvent` (both producer and consumer copies).** Stamped by `AnalyticsProducer` with `UUID.randomUUID()` at *observation* time. A Kafka retry carries the same id, so redelivery doesn't look like a new click.
2. **Flyway V4.** Adds `event_id UUID NOT NULL UNIQUE` to `click_analytics`. Backfills pre-existing rows with `gen_random_uuid()` so the UNIQUE index can be enforced retroactively. `CREATE EXTENSION IF NOT EXISTS pgcrypto` is repeated here (Fix 1 also enables it) so V4 is self-contained.
3. **`ClickAnalyticsRepository.insertIfAbsent`** — native `INSERT ... ON CONFLICT (event_id) DO NOTHING` returning affected rows. Consumer calls this instead of `.save()`.
4. **Batch listener.** `ClickEventConsumer.consumeBatch(List<ClickEvent>)` replaces the per-event listener. It inserts each event idempotently, and bumps `url_mappings.click_count` only for events whose `insertIfAbsent` actually returned 1. Counts are summed per short code and applied as **one** `UPDATE` per code per batch — the hot path for popular codes is now `O(distinct codes)` writes, not `O(events)`.
5. **`setBatchListener(true)`** on the container factory.
6. **Single `@Transactional` per batch.** A batch failure retries the batch; `insertIfAbsent` + ON CONFLICT means the retry is idempotent for already-committed events — no double-insert, no double-count.

## Tests

- Both modules compile and the shortener's 26/26 unit tests still pass.
- No unit test added this branch — the dedup behaviour is DB-level and needs a real Postgres to prove. The two integration tests the spec asks for belong in Fix 6's Testcontainers module:
  - Publish the same event twice → exactly one row and `click_count == 1`.
  - Kill the consumer mid-batch, restart → totals equal unique events.

## Three things I'm least sure about

1. **`@KafkaListener` + `List<ClickEvent>` + `ErrorHandlingDeserializer`.** When batch mode is on and one record in the batch fails to deserialize, the whole batch arrives with a header pointing at the bad record. Our `consumeBatch` skips `null` payloads, but I haven't verified the exact shape — could be an empty batch, could be a batch with the good records plus a `null`. The IT test should pin this down.
2. **`clickedAt` type (Instant) through Jackson.** Jackson needs `jsr310` on both sides; the consumer pom already pulls `jackson-datatype-jsr310` so this is fine, but if someone removes that dep the deserializer blows up and the whole batch heads to the DLT. Noted.
3. **Backfill UUIDs on pre-existing rows don't match any producer-stamped id**, so if a Fix 5 producer ever happens to generate the same UUID (vanishingly unlikely, but) the collision could drop a legitimate click. The practical answer is "UUID collision is a bigger problem than this one specific insert".
