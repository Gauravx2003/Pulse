-- V299 the End field of a live work interval as written, kept as the deadline (Track 2, On-time delivery).
-- Additive only: one nullable column, and the V295 read view re-created with that column appended last
-- (CREATE OR REPLACE keeps every existing column, name and position). Seed rows have none and stay null.

-- The End field (End Time (Dev) / End Time (QA)) as set in Jira, null when it is empty. ends_at can differ:
-- an issue resolved before its End ends its interval at the resolution (end_source 'resolution'), and then
-- only this column tells whether there was a deadline at all. Written even when the Start field is empty.
ALTER TABLE issue_work_intervals ADD COLUMN deadline_at timestamptz;

CREATE OR REPLACE VIEW issue_work_intervals_with_person AS
SELECT iv.id, iv.issue_id, iv.kind, iv.starts_at, iv.ends_at, iv.end_source,
       CASE WHEN a.is_bot THEN NULL
            ELSE a.person_id END AS person_id,
       iv.source, iv.external_id, iv.synced_at, iv.created_at, iv.updated_at, iv.version,
       iv.account_id,
       iv.deadline_at
FROM issue_work_intervals iv
LEFT JOIN external_accounts a ON a.tool = iv.source AND a.tool_account_id = iv.account_id;
