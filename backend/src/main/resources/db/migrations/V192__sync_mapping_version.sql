-- V192 the mapping version each live tool's stored rows were written with (Track 1). Additive only.
-- A connector raises LiveConnector.mappingVersion() when it changes what a tool record maps to (a new
-- column, another field read). The next sync then reads everything again instead of only what changed
-- since the cursor, and records the new version once that full read succeeds. Rows synced before this
-- migration count as version 1.
ALTER TABLE sync_state ADD COLUMN mapping_version integer NOT NULL DEFAULT 1;
