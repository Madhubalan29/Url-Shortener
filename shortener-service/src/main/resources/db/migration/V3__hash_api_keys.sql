-- ============================================================
-- V3: hash API keys at rest.
--
-- Before V3 the `api_key` column stored the raw key the caller sends on
-- every request, so a DB dump leaked every live key. V3 stores sha256(raw)
-- instead; lookup hashes the incoming header and matches. The raw key is
-- only ever shown to the user at creation time.
--
-- Migration shape:
--   1. Add key_hash column (nullable so the backfill can write it).
--   2. Backfill key_hash = encode(sha256(api_key::bytea), 'hex') for every
--      existing row — old keys keep working because their hash matches.
--   3. Make key_hash NOT NULL + UNIQUE + indexed.
--   4. Drop the plain api_key column and its index/constraint.
--
-- All steps live in one Flyway migration so a half-applied upgrade can't
-- leave the table with both columns populated.
-- ============================================================

ALTER TABLE api_keys
    ADD COLUMN key_hash CHAR(64);

-- Backfill using pgcrypto's digest(); encode to lowercase hex.
-- pgcrypto ships with Postgres since 9.x; CREATE EXTENSION is idempotent.
CREATE EXTENSION IF NOT EXISTS pgcrypto;

UPDATE api_keys
   SET key_hash = encode(digest(api_key, 'sha256'), 'hex')
 WHERE key_hash IS NULL;

ALTER TABLE api_keys
    ALTER COLUMN key_hash SET NOT NULL;

-- The old V2 unique constraint and index are on api_key; drop them before
-- removing the column, then add the new ones on key_hash.
ALTER TABLE api_keys DROP CONSTRAINT IF EXISTS uq_api_key;
DROP INDEX IF EXISTS idx_api_keys_key;

ALTER TABLE api_keys
    ADD CONSTRAINT uq_api_keys_key_hash UNIQUE (key_hash);

CREATE INDEX idx_api_keys_key_hash ON api_keys (key_hash) WHERE is_active = TRUE;

ALTER TABLE api_keys DROP COLUMN api_key;
