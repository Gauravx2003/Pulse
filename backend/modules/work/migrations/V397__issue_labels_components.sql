-- V397 Jira labels and components on issues (change culture-values-real-stack, task 1.1, design.md decision 5).
-- Additive only: two array columns with an empty default, and the V298 read view re-created with them appended
-- last (CREATE OR REPLACE keeps every existing column, name and position, and the app role's grants). Seed issues
-- have none and stay empty.

-- Written by the live Jira connector through IngestService: the issue's labels as Jira holds them, and the names of
-- its components. Read by the culture parameters "Early risks & blockers raised" (label risk), "Reusable templates
-- & test coverage" (labels template, automation), "Breadth across components & repos" and "Cross-component work".
ALTER TABLE issues ADD COLUMN labels text[] NOT NULL DEFAULT '{}';
ALTER TABLE issues ADD COLUMN components text[] NOT NULL DEFAULT '{}';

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
       i.status_name,
       i.labels,
       i.components
FROM issues i
LEFT JOIN external_accounts a ON a.tool = i.source AND a.tool_account_id = i.assignee_account_id;
