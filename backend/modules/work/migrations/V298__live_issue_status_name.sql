-- V298 the tool's own status name of a live issue (Track 2, change jira-open-issue-flags). Additive only: one
-- nullable column, and the V297 read view re-created with that column appended last (CREATE OR REPLACE keeps
-- every existing column, name and position). Seed rows have none and stay null.

-- Jira's status name as the team sees it ("In QA", "Waiting", "Open"). Pulse still works on its own four
-- statuses (status), mapped from the Jira status category; this column is shown beside them only.
ALTER TABLE issues ADD COLUMN status_name text;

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
       i.waiting,
       i.status_name
FROM issues i
LEFT JOIN external_accounts a ON a.tool = i.source AND a.tool_account_id = i.assignee_account_id;
-- The app role keeps reading the view: CREATE OR REPLACE keeps its grants.
