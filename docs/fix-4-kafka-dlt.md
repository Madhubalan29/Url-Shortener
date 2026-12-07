# Fix 4 — no lost clicks (branch `fix/4-kafka-dlt`)

Branches off `main`.

## What was wrong

- The consumer's `consumeClickEvent` wrapped the whole body in a `try/catch (Exception)` and swallowed. A failed event was lost forever, and a half-finished `@Transactional` could commit only the first write.
- A malformed message (bad JSON / trusted-package violation) stalled the partition before our code ever ran — the deserializer blew up inside the consumer's poll loop.
- The producer used `acks=1` and only logged failures. `max.block.ms` defaults to 60s, so a Kafka outage stalled the redirect hot path for a minute.
- There was no dead-letter topic.

## What changed

1. **Dead-letter topic.** `KafkaConfig.clickEventsDeadLetterTopic` declares `url-clicks.DLT` (3 partitions, replica 1, matching the main topic). Declared on the shortener side so the topic exists before any consumer-side bean tries to send to it.
2. **ErrorHandlingDeserializer** wraps `JsonDeserializer` in `KafkaConsumerConfig`. A broken record no longer crashes the poll loop; the listener receives a `null` payload with a deserialization-exception header.
3. **`DefaultErrorHandler` + `DeadLetterPublishingRecoverer`** with an exponential back-off (1s → 2s → 4s, max 3 attempts). `DeserializationException` is marked non-retryable so bad bytes go to the DLT on the first pass without burning retry budget. The recoverer uses a dedicated byte[]→byte[] `KafkaTemplate` so poison payloads are published to the DLT unchanged.
4. **Producer durability.** `KafkaConfig.producerFactory` now:
   - `acks=all` (single-broker compose → effectively `acks=1`; prod should set `replication.factor=3` and `min.insync.replicas=2` for real durability).
   - `enable.idempotence=true` to suppress retry-duplicates.
   - `max.block.ms=2000` so a dead Kafka returns `TimeoutException` in 2 s instead of stalling the redirect for 60 s.
   - `delivery.timeout.ms=5000`, `retries=3`.
5. **Producer failure counting.** `AnalyticsProducer` increments `sendFailures` on both async callback failure AND a synchronous throw from `kafkaTemplate.send` (the `max.block.ms` path throws sync). Exposed via `getSendFailureCount()` for Fix 6 to wire into Micrometer.
6. **Consumer swallow-all removed.** `ClickEventConsumer.consumeClickEvent` now lets exceptions propagate; the `@Transactional` + `DefaultErrorHandler` chain deals with them. The method's javadoc explicitly calls out why the old pattern was wrong (partial-commit risk, no visibility).
7. **Replay script.** `analytics-consumer/.../replay/ReplayFromDlt` is a `@Profile("replay")` `ApplicationRunner` that drains `url-clicks.DLT` back into `url-clicks` byte-for-byte. Run with `--spring.profiles.active=replay`. Uses the same byte[] template the recoverer writes to.

## Tests

- **Unit tests (surefire):** shortener 26/26 pass, consumer compiles clean (no unit tests exist for the new paths yet — adding them would require spring-kafka-test + EmbeddedKafka, deferred to Fix 6's Testcontainers module).
- **What should be verified against a running stack (Fix 6):**
  - A malformed payload lands on `url-clicks.DLT` and later good messages continue processing on the same partition.
  - A DB write that fails twice then succeeds results in one row (idempotent producer + 3-attempt back-off).
  - With Kafka down, 50 `/{shortCode}` redirects still answer promptly (`max.block.ms=2000`; the redirect latency SLO should stay sub-second).

## Three things I'm least sure about

1. **`acks=all` with one broker.** The compose stack runs a single Kafka broker, so `min.insync.replicas` effectively equals 1 and `acks=all` is no stronger than `acks=1` in this environment. Flagged in the config comment and README. Production needs replication factor 3.
2. **`DefaultErrorHandler` behaviour on `null` payload.** With ErrorHandlingDeserializer, the listener method gets a `ClickEvent` with no state (or `null`?). Current `ClickEventConsumer.consumeClickEvent` would NPE on `event.getShortCode()` → non-retryable `DeserializationException` already parked the record on the DLT, so this never actually runs — but worth checking in the IT test.
3. **Replay-script idempotency.** On its own, re-running `ReplayFromDlt` would resend every DLT record. Combined with Fix 5's `event_id` dedup the consumer collapses duplicates, but that only exists on Fix 5's branch; this branch's replay is currently *at-least-once*. Call out in the README once both land.
