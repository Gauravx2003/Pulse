-- V191 scheduled live sync and webhooks (Track 1, task 1.1, change jira-scheduled-sync-and-webhooks,
-- design.md decisions 1, 3 and 6). Additive only. DML grants to pulse_app come from V100's default privileges.

-- What started a sync. Rows written before this migration were all Sync now, so 'manual' is true for them.
ALTER TABLE sync_log
    ADD COLUMN trigger text NOT NULL DEFAULT 'manual'
        CONSTRAINT sync_log_trigger_ck CHECK (trigger IN ('manual', 'hourly', 'nightly', 'webhook'));

-- The per-tool webhook secret (32 random bytes, AES-256-GCM through SecretBox, like secret_*) and the time
-- of the last authentic webhook event. Regenerating replaces the secret; disconnect leaves these alone.
ALTER TABLE integration_connections
    ADD COLUMN webhook_secret_ciphertext bytea,                  -- null: no webhook secret generated
    ADD COLUMN webhook_secret_iv         bytea,                  -- 96-bit random IV per secret
    ADD COLUMN webhook_secret_last4      text,                   -- the only part of the secret returned again
    ADD COLUMN webhook_last_event_at     timestamptz,            -- last authentic event; null: none yet
    ADD CONSTRAINT integration_connections_webhook_secret_pair_ck
        CHECK ((webhook_secret_ciphertext IS NULL) = (webhook_secret_iv IS NULL)),
    ADD CONSTRAINT integration_connections_webhook_last4_ck
        CHECK (webhook_secret_last4 IS NULL OR char_length(webhook_secret_last4) <= 4);

-- One row per authentic webhook delivery, recorded once by (tool, event_id). The payload body is never
-- stored: only ids, the tool's event type and how it was handled. Purged after 30 days by PlatformJobs.
CREATE TABLE webhook_events (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    tool        text        NOT NULL,                            -- tile id: jira
    event_id    text        NOT NULL,                            -- the tool's delivery id, or a hash of the event
    type        text        NOT NULL,                            -- the tool's event name, e.g. jira:issue_updated
    received_at timestamptz NOT NULL DEFAULT now(),
    handling    text        NOT NULL
                CHECK (handling IN ('queued', 'ignored', 'duplicate')),
    CONSTRAINT webhook_events_tool_event_uq UNIQUE (tool, event_id)
);
CREATE INDEX webhook_events_tool_received_idx ON webhook_events (tool, received_at DESC);
