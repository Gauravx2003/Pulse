-- V197 the trigger of a 15-minute sync run (change tfs-live-connector, task 2.3, design.md decision 6). Additive: one
-- more allowed value of sync_log.trigger, written by the job live.quarter-hourly-poll for tools in the quarter_hourly
-- sync mode.
ALTER TABLE sync_log DROP CONSTRAINT sync_log_trigger_ck;
ALTER TABLE sync_log ADD CONSTRAINT sync_log_trigger_ck
    CHECK (trigger IN ('manual', 'hourly', 'nightly', 'webhook', 'quarter_hourly'));
