-- The demo TFS row (S140) syncs every 15 minutes, TFS's default (change tfs-live-connector, task 8.1; see V142).
-- S140 inserts it without a sync mode, so it took the column default 'webhooks_hourly'.
UPDATE integration_settings SET sync_mode = 'quarter_hourly' WHERE tool = 'tfs' AND sync_mode = 'webhooks_hourly';
