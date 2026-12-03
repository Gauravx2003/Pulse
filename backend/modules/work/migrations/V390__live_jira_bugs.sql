-- V390 live Jira bugs (Phase 2 range x90-x99: it needs external_accounts, V190, and issues_with_assignee, V290). Additive only: raw tool columns on bugs, a read view that resolves them, bugs_current
-- rebuilt on that view (same columns, two added at the end), and a one-off back-fill from Jira issues already synced.
-- Every Jira issue of type Bug (never a sub-task) is also a bugs row, written by the Jira connector through
-- IngestService (mapping version 11), so it keeps counting as sprint work in issues. Pulse's own decisions (Take it,
-- Pick up, disputes and their Keep / Remove) stay in bug_work and bug_disputes, keyed by the bug's id, which the
-- upsert by (source, external_id) never changes: a sync never overwrites them.

-- Written by the live connector (Jira usernames, matched to a person at read time through external_accounts, as
-- issues.assignee_account_id in V290):
--   assignee_account_id  who is fixing it now
--   fixed_by_account_id  who fixed it: the assignee of a Done bug, null for one Aborted
--   caused_by_key        the key of the issue the bug "is caused by" (Jira issue link); its assignee is the code owner
--   self_assigned        the changelog shows the current assignee assigning the bug to themselves
--   reopen_count         moves out of Done or Resolved, or into Reopened (the Jira hygiene "Reopened" rule)
--   html_url             the bug in Jira
ALTER TABLE bugs
    ADD COLUMN assignee_account_id text,
    ADD COLUMN fixed_by_account_id text,
    ADD COLUMN caused_by_key       text,
    ADD COLUMN self_assigned       boolean NOT NULL DEFAULT false,
    ADD COLUMN reopen_count        integer NOT NULL DEFAULT 0 CHECK (reopen_count >= 0),
    ADD COLUMN html_url            text;

-- Bugs with their people resolved. A row without tool accounts or link (every seed row) keeps its stored ids. A live
-- row takes the people linked to its accounts (a bot or unmatched account gives null), and its code owner is the
-- person the "caused by" issue is assigned to: with no link, nobody (Pulse never guesses an owner). A live bug whose
-- issue is no longer of type Bug in the same tool is left out.
CREATE VIEW bugs_with_people AS
SELECT b.id, b.key, b.title, b.severity, b.status, b.environment,
       CASE WHEN b.caused_by_key IS NULL THEN b.origin_person_id ELSE c.assignee_id END AS origin_person_id,
       b.origin_ref, b.attribution_method,
       CASE WHEN b.caused_by_key IS NULL THEN b.caused_by_person_id ELSE c.assignee_id END AS caused_by_person_id,
       b.blame_person_id, b.found_by,
       CASE WHEN b.assignee_account_id IS NULL THEN b.assignee_id
            WHEN a.is_bot THEN NULL
            ELSE a.person_id END AS assignee_id,
       CASE WHEN b.fixed_by_account_id IS NULL THEN b.fixed_by_id
            WHEN f.is_bot THEN NULL
            ELSE f.person_id END AS fixed_by_id,
       b.proactive, b.self_assigned, b.reported_on, b.resolved_on, b.reopen_count, b.html_url,
       b.source, b.external_id, b.synced_at
FROM bugs b
LEFT JOIN external_accounts a ON a.tool = b.source AND a.tool_account_id = b.assignee_account_id
LEFT JOIN external_accounts f ON f.tool = b.source AND f.tool_account_id = b.fixed_by_account_id
LEFT JOIN LATERAL (SELECT i.assignee_id FROM issues_with_assignee i
                   WHERE i.key = b.caused_by_key
                   ORDER BY (i.source = b.source) DESC, i.updated_at DESC LIMIT 1) c ON b.caused_by_key IS NOT NULL
WHERE b.source = 'seed'
   OR NOT EXISTS (SELECT 1 FROM issues i
                  WHERE i.source = b.source AND i.external_id = b.external_id AND i.issue_type <> 'Bug');

-- As V240, read from bugs_with_people. A live bug is also proactive when its fixer (or, while open, its assignee)
-- assigned it to themselves and it is traced to someone else's code; a Pick up in Pulse still decides when there is one.
CREATE OR REPLACE VIEW bugs_current AS
SELECT b.id, b.key, b.title, b.severity,
       CASE WHEN b.status = 'Resolved' OR w.status IS NULL THEN b.status ELSE w.status END AS status,
       b.environment,
       CASE WHEN EXISTS (SELECT 1 FROM bug_disputes d WHERE d.bug_id = b.id AND d.decision = 'remove')
            THEN NULL ELSE b.origin_person_id END AS origin_person_id,
       b.origin_person_id AS attributed_person_id,
       b.origin_ref, b.attribution_method, b.caused_by_person_id, b.blame_person_id, b.found_by,
       coalesce(w.assignee_id, b.assignee_id) AS assignee_id,
       CASE WHEN b.status <> 'Resolved' AND w.status = 'Resolved' THEN w.assignee_id ELSE b.fixed_by_id END AS fixed_by_id,
       coalesce(w.proactive,
                b.proactive OR (b.self_assigned AND b.origin_person_id IS NOT NULL
                                AND coalesce(b.fixed_by_id, b.assignee_id) <> b.origin_person_id)) AS proactive,
       b.reported_on,
       CASE WHEN b.status = 'Resolved' THEN b.resolved_on ELSE coalesce(w.resolved_on, b.resolved_on) END AS resolved_on,
       (SELECT d.id FROM bug_disputes d WHERE d.bug_id = b.id AND d.decision IS NULL) AS open_dispute_id,
       b.source, b.external_id, b.synced_at,
       b.reopen_count, b.html_url
FROM bugs_with_people b
LEFT JOIN bug_work w ON w.bug_id = b.id;
-- The app role reads both views through V100's default privileges, as with bugs_current (V240).

-- ---------------------------------------------------------------- back-fill
-- Bugs from the Jira issues synced before mapping version 11, so Bugs & support shows them before the next sync.
-- The stored changelog gives status, dates, people, reopens, the self-assignment, the "is caused by" links and the
-- last priority and labels change. A priority or label set when the issue was created left no change, so it reads
-- Medium and Staging until the full sync that version 11 starts, which writes the issue's own values over these rows.
WITH reopens AS (
    SELECT e.issue_id, count(*)::int AS n
    FROM issue_events e
    WHERE e.kind = 'transition' AND lower(e.field) = 'status'
      AND lower(coalesce(e.from_value, '')) IS DISTINCT FROM lower(coalesce(e.to_value, ''))
      AND (lower(e.to_value) = 'reopened'
           OR (lower(e.from_value) IN ('done', 'resolved') AND lower(coalesce(e.to_value, '')) NOT IN ('done', 'resolved', 'aborted')))
    GROUP BY e.issue_id
),
links AS (
    SELECT DISTINCT ON (e.issue_id) e.issue_id,
           substring(e.to_value FROM '(?i)is caused by ([A-Z][A-Z0-9_]*-[0-9]+)') AS cause
    FROM issue_events e
    WHERE lower(e.field) = 'link' AND e.to_value ~* 'is caused by [A-Z][A-Z0-9_]*-[0-9]+'
      AND NOT EXISTS (SELECT 1 FROM issue_events r
                      WHERE r.issue_id = e.issue_id AND lower(r.field) = 'link' AND r.occurred_at > e.occurred_at
                        AND r.from_value = e.to_value AND r.to_value IS NULL)
    ORDER BY e.issue_id, e.occurred_at
),
last_change AS (
    SELECT DISTINCT ON (e.issue_id, lower(e.field)) e.issue_id, lower(e.field) AS field, e.to_value
    FROM issue_events e
    WHERE lower(e.field) IN ('priority', 'labels')
    ORDER BY e.issue_id, lower(e.field), e.occurred_at DESC
),
created AS (
    SELECT DISTINCT ON (e.issue_id) e.issue_id, e.actor_name,
           (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date AS day
    FROM issue_events e
    WHERE e.kind = 'created'
    ORDER BY e.issue_id, e.occurred_at
),
rows AS (
    SELECT i.key, i.summary, i.status, i.status_name, i.assignee_account_id, i.html_url, i.synced_at, i.external_id,
           coalesce(c.day, i.started_on, i.resolved_on, (i.created_at AT TIME ZONE 'Asia/Kolkata')::date) AS reported,
           i.resolved_on, c.actor_name, l.cause, coalesce(r.n, 0) AS reopens,
           (SELECT p.to_value FROM last_change p WHERE p.issue_id = i.id AND p.field = 'priority') AS priority,
           (SELECT t.to_value FROM last_change t WHERE t.issue_id = i.id AND t.field = 'labels') AS labels,
           EXISTS (SELECT 1 FROM issue_events s
                   WHERE s.issue_id = i.id AND s.kind = 'assignee_change'
                     AND s.to_value = i.assignee_account_id AND s.actor_account_id = i.assignee_account_id) AS self_assigned
    FROM issues i
    LEFT JOIN created c ON c.issue_id = i.id
    LEFT JOIN links l ON l.issue_id = i.id
    LEFT JOIN reopens r ON r.issue_id = i.id
    WHERE i.source = 'jira' AND i.issue_type = 'Bug'
)
INSERT INTO bugs (key, title, severity, status, environment, origin_ref, attribution_method, found_by,
                  assignee_account_id, fixed_by_account_id, caused_by_key, self_assigned, reopen_count, html_url,
                  reported_on, resolved_on, source, external_id, synced_at)
SELECT x.key, x.summary,
       CASE WHEN lower(x.priority) IN ('blocker', 'critical', 'highest', 'high') THEN 'High'
            WHEN lower(x.priority) IN ('low', 'lowest', 'minor', 'trivial') THEN 'Low'
            ELSE 'Medium' END,
       CASE WHEN x.status = 'Done' THEN 'Resolved' WHEN x.status = 'To Do' THEN 'Open' ELSE 'In Progress' END,
       CASE WHEN x.labels ~* '(^|\s)prod(\s|$)' THEN 'Production' ELSE 'Staging' END,
       CASE WHEN x.cause IS NULL THEN NULL ELSE 'Caused by ' || x.cause END,
       CASE WHEN x.cause IS NULL THEN NULL ELSE 'caused_by_link' END,
       x.actor_name, x.assignee_account_id,
       CASE WHEN x.status = 'Done' AND lower(coalesce(x.status_name, '')) <> 'aborted' THEN x.assignee_account_id END,
       x.cause, x.self_assigned, x.reopens, x.html_url, x.reported,
       CASE WHEN x.status = 'Done' THEN greatest(coalesce(x.resolved_on, x.reported), x.reported) END,
       'jira', x.external_id, x.synced_at
FROM rows x
WHERE x.external_id IS NOT NULL
ON CONFLICT (source, external_id) DO NOTHING;

-- Reopens of the issues already synced (mapping version 11 writes them from then on): the reopen rate and
-- "Bugs fixed without reopening" read issues.reopened.
UPDATE issues i SET reopened = true, updated_at = now(), version = i.version + 1
WHERE i.source = 'jira' AND NOT i.reopened
  AND EXISTS (SELECT 1 FROM issue_events e
              WHERE e.issue_id = i.id AND e.kind = 'transition' AND lower(e.field) = 'status'
                AND (lower(e.to_value) = 'reopened'
                     OR (lower(e.from_value) IN ('done', 'resolved')
                         AND lower(coalesce(e.to_value, '')) NOT IN ('done', 'resolved', 'aborted'))));
