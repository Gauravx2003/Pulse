-- V297 live issue "waiting on others" (Track 2, change jira-open-issue-flags). Additive only: one column with a
-- default, and the V293 read view re-created with that column appended last (CREATE OR REPLACE keeps every
-- existing column, name and position). Seed rows are never waiting.

-- True while the issue sits in a tool status where the next step is someone else's (Jira: "In QA", "Waiting",
-- set by the connector's Waiting statuses). Such an issue keeps its Pulse status (In Progress) but is never
-- flagged Stale: the assignee is not the one holding it up.
ALTER TABLE issues ADD COLUMN waiting boolean NOT NULL DEFAULT false;

CREATE OR REPLACE VIEW issues_with_assignee AS
SELECT i.id, i.key, i.summary, i.issue_type, i.status,
       CASE WHEN i.assignee_account_id IS NULL THEN i.assignee_id
            WHEN a.is_bot THEN NULL
            ELSE a.person_id END AS assignee_id,
       i.sprint_id, i.release_id, i.story_points, i.estimate_hours, i.spent_hours, i.remaining_hours,
       i.due_on, i.started_on, i.resolved_on, i.carried_over, i.reopened, i.was_stale,
       i.source, i.external_id, i.synced_at, i.created_at, i.updated_at, i.version,
       i.html_url, i.assignee_account_id,
       i.description,
       i.waiting
FROM issues i
LEFT JOIN external_accounts a ON a.tool = i.source AND a.tool_account_id = i.assignee_account_id;
-- The app role keeps reading the view: CREATE OR REPLACE keeps its grants.
