-- ============================================================
-- V4: idempotency key on click_analytics.
--
-- Kafka is at-least-once: after a rebalance or a consumer crash the
-- same click can be delivered twice, producing two rows and a
-- double-counted click. V4 adds a UUID event_id stamped by the
-- producer; the consumer INSERTs with ON CONFLICT (event_id) DO
-- NOTHING and only bumps click_count when a row was actually inserted.
--
-- Backfill: rows written before V4 don't have an event_id. We stamp
-- a random one so the UNIQUE index can be added; those rows are
-- grandfathered. New rows always carry the producer-supplied id.
-- ============================================================

ALTER TABLE click_analytics
    ADD COLUMN event_id UUID;

-- Backfill grandfathered rows. pgcrypto is already available since V3
-- (the shortener's prior migration enabled the extension); if someone
-- runs V4 on a fresh DB without V3, the explicit CREATE EXTENSION keeps
-- the migration self-contained.
CREATE EXTENSION IF NOT EXISTS pgcrypto;

UPDATE click_analytics
   SET event_id = gen_random_uuid()
 WHERE event_id IS NULL;

ALTER TABLE click_analytics
    ALTER COLUMN event_id SET NOT NULL;

ALTER TABLE click_analytics
    ADD CONSTRAINT uq_click_analytics_event_id UNIQUE (event_id);

-- Index exists implicitly for the UNIQUE constraint; no separate index.
