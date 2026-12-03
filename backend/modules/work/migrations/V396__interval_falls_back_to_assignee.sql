-- V396 a live work interval whose Jira account is not linked to a Pulse person counts for the issue's current assignee
-- (Phase 2 range, after V299 and V298, whose views it reads). A Dev window is credited to the account assigned when it
-- started; an issue triaged under one account and handed to a developer kept its hours on an account nobody owns, so the
-- hours were lost. Now: a linked account keeps its person; a bot keeps none; an account that is set but not linked (not
-- in external_accounts, or there with no person) falls back to the issue's current assignee as issues_with_assignee
-- resolves it (a linked, non-bot account). An interval without an account still counts for nobody.
-- CREATE OR REPLACE keeps every column, name and position of V299, and the app role's grants.
CREATE OR REPLACE VIEW issue_work_intervals_with_person AS
SELECT iv.id, iv.issue_id, iv.kind, iv.starts_at, iv.ends_at, iv.end_source,
       CASE WHEN a.is_bot THEN NULL
            WHEN a.person_id IS NOT NULL THEN a.person_id
            WHEN iv.account_id IS NOT NULL THEN i.assignee_id
            ELSE NULL END AS person_id,
       iv.source, iv.external_id, iv.synced_at, iv.created_at, iv.updated_at, iv.version,
       iv.account_id,
       iv.deadline_at
FROM issue_work_intervals iv
LEFT JOIN external_accounts a ON a.tool = iv.source AND a.tool_account_id = iv.account_id
LEFT JOIN issues_with_assignee i ON i.id = iv.issue_id;
