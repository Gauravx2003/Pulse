-- V141 the 15-minute sync mode (change tfs-live-connector, task 2.3, design.md decision 6). Additive: one more allowed
-- value. quarter_hourly polls the tool every 15 minutes (job live.quarter-hourly-poll) and re-reads it nightly; the
-- hourly poll skips it. It is the default for TFS, whose server sends no webhooks to Pulse.
ALTER TABLE integration_settings DROP CONSTRAINT integration_settings_sync_mode_check;
ALTER TABLE integration_settings ADD CONSTRAINT integration_settings_sync_mode_check
    CHECK (sync_mode IN ('webhooks_hourly', 'hourly', 'nightly', 'quarter_hourly'));
