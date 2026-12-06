-- V142 TFS syncs every 15 minutes by default (change tfs-live-connector, task 8.1, design.md decision 6). A TFS row
-- saved before V141 took the column default 'webhooks_hourly', so the connector's default 'quarter_hourly' never
-- applied. TFS sends no webhooks to Pulse, so 'webhooks_hourly' meant only an hourly poll for it. Data only: one
-- row at most, and an Admin's 'hourly' or 'nightly' choice is kept. S141 does the same for a fresh demo database,
-- whose seed rows are written after every migration.
UPDATE integration_settings SET sync_mode = 'quarter_hourly', updated_at = now(), version = version + 1
WHERE tool = 'tfs' AND sync_mode = 'webhooks_hourly';
