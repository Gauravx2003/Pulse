-- V392 bugs and support for the team's real workflow (change bugs-support-live-redesign, design.md decisions 1, 2, 3 and 5;
-- Phase 2 range x90-x99, after V390/V391, whose views it rebuilds, and after V190 on a Phase 1 database). Additive only:
-- columns with defaults, the two bug views re-created with columns appended last, a support read view, and a one-off
-- back-fill from the Jira issues and changelog already synced. V390 and V391 are applied and stay as they are.

-- Written by the Jira connector from mapping version 12 (and by the back-fill below until then):
--   resolution   Jira's resolution name ("Done", "Duplicate", ...), null while unresolved
--   fixed        resolved with a fix: not Aborted and not a non-fix resolution (Cannot Reproduce, Duplicate, ...)
--   self_picked  the fixer moved the bug from unassigned to themselves (their own changelog entry)
ALTER TABLE bugs
    ADD COLUMN resolution  text,
    ADD COLUMN fixed       boolean NOT NULL DEFAULT false,
    ADD COLUMN self_picked boolean NOT NULL DEFAULT false;

-- Jira Support issues as support tickets (people travel as tool accounts, as for bugs in V390):
--   person_account_id  the assignee's Jira username, matched to a person at read time through external_accounts
--   assigned_by        the Jira username of whoever gave the ticket to its assignee (null when self-picked)
--   html_url           the ticket in Jira
--   self_picked        the assignee took it themselves, or created it assigned to themselves
--   sprint_planned     in the assignee's sprint at that sprint's start (end of its first day), already assigned to them
ALTER TABLE support_tickets
    ADD COLUMN person_account_id text,
    ADD COLUMN assigned_by       text,
    ADD COLUMN html_url          text,
    ADD COLUMN self_picked       boolean NOT NULL DEFAULT false,
    ADD COLUMN sprint_planned    boolean NOT NULL DEFAULT false;

-- Seeded bugs keep their meaning: a resolved bug with a fixer was fixed, and a proactive one was self-picked. A database
-- seeded from now on gets both from the seed mapper (BugsModule).
UPDATE bugs SET fixed = (status = 'Resolved' AND fixed_by_id IS NOT NULL), self_picked = proactive
WHERE source = 'seed';

-- As V391, with fixed and self_picked appended. A bug that was not fixed has no fixer, whatever the tool row says.
CREATE OR REPLACE VIEW bugs_with_people AS
SELECT b.id, b.key, b.title, b.severity, b.status, b.environment,
       CASE WHEN b.caused_by_key IS NULL THEN b.origin_person_id ELSE c.assignee_id END AS origin_person_id,
       b.origin_ref, b.attribution_method,
       CASE WHEN b.caused_by_key IS NULL THEN b.caused_by_person_id ELSE c.assignee_id END AS caused_by_person_id,
       b.blame_person_id, b.found_by,
       CASE WHEN b.assignee_account_id IS NULL THEN b.assignee_id
            WHEN a.is_bot THEN NULL
            ELSE a.person_id END AS assignee_id,
       CASE WHEN NOT b.fixed THEN NULL
            WHEN b.fixed_by_account_id IS NULL THEN b.fixed_by_id
            WHEN f.is_bot THEN NULL
            ELSE f.person_id END AS fixed_by_id,
       b.proactive, b.self_assigned, b.reported_on, b.resolved_on, b.reopen_count, b.html_url,
       b.source, b.external_id, b.synced_at,
       b.assignee_account_id,
       b.fixed, b.self_picked
FROM bugs b
LEFT JOIN external_accounts a ON a.tool = b.source AND a.tool_account_id = b.assignee_account_id
LEFT JOIN external_accounts f ON f.tool = b.source AND f.tool_account_id = b.fixed_by_account_id
LEFT JOIN LATERAL (SELECT i.assignee_id FROM issues_with_assignee i
                   WHERE i.key = b.caused_by_key
                   ORDER BY (i.source = b.source) DESC, i.updated_at DESC LIMIT 1) c ON b.caused_by_key IS NOT NULL
WHERE b.source = 'seed'
   OR NOT EXISTS (SELECT 1 FROM issues i
                  WHERE i.source = b.source AND i.external_id = b.external_id AND i.issue_type <> 'Bug');

-- As V391, with fixed and self_picked appended. Proactive is now "self-picked": a Pick up in Pulse decides when there is
-- one, else the tool's changelog. A bug marked resolved in Pulse was fixed by the person who had it.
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
       coalesce(w.proactive, b.self_picked) AS proactive,
       b.reported_on,
       CASE WHEN b.status = 'Resolved' THEN b.resolved_on ELSE coalesce(w.resolved_on, b.resolved_on) END AS resolved_on,
       (SELECT d.id FROM bug_disputes d WHERE d.bug_id = b.id AND d.decision IS NULL) AS open_dispute_id,
       b.source, b.external_id, b.synced_at,
       b.reopen_count, b.html_url,
       (w.assignee_id IS NOT NULL OR b.assignee_id IS NOT NULL OR b.assignee_account_id IS NOT NULL) AS assigned,
       (b.fixed OR (b.status <> 'Resolved' AND w.status = 'Resolved')) AS fixed,
       coalesce(w.proactive, b.self_picked) AS self_picked
FROM bugs_with_people b
LEFT JOIN bug_work w ON w.bug_id = b.id;

-- Support tickets with their person resolved, as bugs_with_people (V390): a row without an account (every seed row)
-- keeps its stored person; a live row takes the person linked to its account (a bot or unmatched account gives null).
-- A live ticket whose issue is no longer of type Support in the same tool is left out.
CREATE VIEW support_tickets_with_people AS
SELECT t.id, t.key, t.title, t.customer, t.priority,
       CASE WHEN t.person_account_id IS NULL THEN t.person_id
            WHEN a.is_bot THEN NULL
            ELSE a.person_id END AS person_id,
       t.how_taken, t.hours, t.status, t.opened_on, t.resolved_on, t.csat, t.resolution_note,
       t.source, t.external_id, t.synced_at,
       t.person_account_id, t.assigned_by, t.html_url, t.self_picked, t.sprint_planned
FROM support_tickets t
LEFT JOIN external_accounts a ON a.tool = t.source AND a.tool_account_id = t.person_account_id
WHERE t.source = 'seed'
   OR NOT EXISTS (SELECT 1 FROM issues i
                  WHERE i.source = t.source AND i.external_id = t.external_id AND i.issue_type <> 'Support');

-- As V240, read from support_tickets_with_people, with the new columns appended. A ticket taken in Pulse is
-- self-picked when it was taken from the queue; assigned says someone has it, a person in Pulse or any user in the tool.
CREATE OR REPLACE VIEW support_tickets_current AS
SELECT t.id, t.key, t.title, t.customer, t.priority,
       coalesce(w.person_id, t.person_id) AS person_id,
       coalesce(w.how_taken, t.how_taken) AS how_taken,
       CASE WHEN t.status = 'Resolved' THEN t.hours ELSE coalesce(w.hours, t.hours) END AS hours,
       CASE WHEN t.status = 'Resolved' OR w.status IS NULL THEN t.status ELSE w.status END AS status,
       t.opened_on,
       CASE WHEN t.status = 'Resolved' THEN t.resolved_on ELSE coalesce(w.resolved_on, t.resolved_on) END AS resolved_on,
       t.csat,
       coalesce(w.resolution_note, t.resolution_note) AS resolution_note,
       t.source, t.external_id, t.synced_at,
       t.html_url,
       coalesce(w.how_taken ~* '^self-picked', t.self_picked) AS self_picked,
       t.sprint_planned,
       t.person_account_id,
       (w.person_id IS NOT NULL OR t.person_id IS NOT NULL OR t.person_account_id IS NOT NULL) AS assigned
FROM support_tickets_with_people t
LEFT JOIN ticket_work w ON w.ticket_id = t.id;
-- The app role reads the new view through V100's default privileges; CREATE OR REPLACE keeps the others' grants.

-- ---------------------------------------------------------------- back-fill
-- From the Jira issues and changelog already synced, so Bugs & support is right before the full read that mapping
-- version 12 starts, which then writes the connector's own values over these rows.

-- Bugs (written by V390 or mapping version 11): the resolution is the last change of the resolution field; a bug is fixed
-- when it is resolved, not Aborted and not closed with a non-fix resolution, and only a fixed bug keeps its fixer. It is
-- self-picked when its fixer's own changelog entry moved it from unassigned to themselves.
WITH resolutions AS (
    SELECT DISTINCT ON (e.issue_id) e.issue_id, nullif(btrim(e.to_value), '') AS resolution
    FROM issue_events e
    WHERE lower(e.field) = 'resolution'
    ORDER BY e.issue_id, e.occurred_at DESC
),
facts AS (
    SELECT b.id, r.resolution,
           (b.status = 'Resolved'
            AND lower(coalesce(i.status_name, '')) <> 'aborted'
            AND lower(replace(coalesce(r.resolution, ''), '’', '''')) NOT IN
                ('cannot reproduce', 'duplicate', 'won''t fix', 'won''t do', 'not a bug', 'rejected', 'incomplete'))
           AS fixed,
           b.fixed_by_account_id, i.id AS issue_id
    FROM bugs b
    JOIN issues i ON i.source = b.source AND i.external_id = b.external_id AND i.issue_type = 'Bug'
    LEFT JOIN resolutions r ON r.issue_id = i.id
    WHERE b.source = 'jira'
)
UPDATE bugs b
SET resolution = f.resolution,
    fixed = f.fixed,
    fixed_by_account_id = CASE WHEN f.fixed THEN f.fixed_by_account_id END,
    self_picked = f.fixed AND EXISTS (SELECT 1 FROM issue_events e
                                      WHERE e.issue_id = f.issue_id AND e.kind = 'assignee_change'
                                        AND coalesce(e.from_value, '') = ''
                                        AND e.to_value = f.fixed_by_account_id
                                        AND e.actor_account_id = f.fixed_by_account_id),
    updated_at = now(),
    version = b.version + 1
FROM facts f
WHERE f.id = b.id;

-- Support tickets: every Jira Support issue (sub-tasks have their own type). The customer is the summary before the first
-- "|", unless blank, longer than 60 characters or a generic label; priority as bug severity (High, Medium or Low);
-- Resolved once Done or Aborted; hours from Jira's logged time, else null (read time falls back to work intervals).
-- How taken: the last assignee change to the current assignee says who gave it; with none, it was created assigned to
-- them, so its creator did. It is self-picked when that is the assignee themselves, from unassigned or at creation.
-- Sprint planned: in its sprint at the end of that sprint's first day (the mid-sprint boundary, EffortFormulas) and
-- already assigned to its current assignee then; the state at that moment is the last change before it, else the
-- "from" side of the first change after it, else the issue's current value.
WITH created AS (
    SELECT DISTINCT ON (e.issue_id) e.issue_id, e.actor_account_id, e.actor_name, e.occurred_at,
           (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date AS day
    FROM issue_events e
    WHERE e.kind = 'created'
    ORDER BY e.issue_id, e.occurred_at
),
last_priority AS (
    SELECT DISTINCT ON (e.issue_id) e.issue_id, e.to_value AS priority
    FROM issue_events e
    WHERE lower(e.field) = 'priority'
    ORDER BY e.issue_id, e.occurred_at DESC
),
support AS (
    SELECT i.id, i.key, i.summary, i.status, i.assignee_account_id, i.html_url, i.synced_at, i.external_id,
           i.resolved_on, i.spent_hours, i.created_at, c.actor_account_id AS creator, c.actor_name AS creator_name,
           coalesce(c.occurred_at, i.created_at) AS created_at_tool,
           coalesce(c.day, i.started_on, i.resolved_on, (i.created_at AT TIME ZONE 'Asia/Kolkata')::date) AS opened,
           p.priority,
           nullif(btrim(split_part(i.summary, '|', 1)), '') AS prefix,
           position('|' IN i.summary) > 0 AS has_pipe,
           s.key AS sprint_key,
           CASE WHEN s.starts_on IS NOT NULL
                THEN ((s.starts_on + 1)::timestamp AT TIME ZONE 'Asia/Kolkata') END AS planned_by
    FROM issues i
    LEFT JOIN created c ON c.issue_id = i.id
    LEFT JOIN last_priority p ON p.issue_id = i.id
    LEFT JOIN sprints s ON s.id = i.sprint_id
    WHERE i.source = 'jira' AND i.issue_type = 'Support' AND i.external_id IS NOT NULL
),
taken AS (
    SELECT x.*,
           (SELECT e.actor_account_id FROM issue_events e
            WHERE e.issue_id = x.id AND e.kind = 'assignee_change' AND e.to_value = x.assignee_account_id
            ORDER BY e.occurred_at DESC LIMIT 1) AS giver,
           (SELECT e.actor_name FROM issue_events e
            WHERE e.issue_id = x.id AND e.kind = 'assignee_change' AND e.to_value = x.assignee_account_id
            ORDER BY e.occurred_at DESC LIMIT 1) AS giver_name,
           (SELECT coalesce(e.from_value, '') = '' FROM issue_events e
            WHERE e.issue_id = x.id AND e.kind = 'assignee_change' AND e.to_value = x.assignee_account_id
            ORDER BY e.occurred_at DESC LIMIT 1) AS from_empty,
           coalesce((SELECT coalesce(e.to_value, '') FROM issue_events e
                     WHERE e.issue_id = x.id AND e.kind = 'sprint_change' AND e.occurred_at < x.planned_by
                     ORDER BY e.occurred_at DESC LIMIT 1),
                    (SELECT coalesce(e.from_value, '') FROM issue_events e
                     WHERE e.issue_id = x.id AND e.kind = 'sprint_change' AND e.occurred_at >= x.planned_by
                     ORDER BY e.occurred_at LIMIT 1),
                    x.sprint_key) AS sprint_then,
           coalesce((SELECT coalesce(e.to_value, '') FROM issue_events e
                     WHERE e.issue_id = x.id AND e.kind = 'assignee_change' AND e.occurred_at < x.planned_by
                     ORDER BY e.occurred_at DESC LIMIT 1),
                    (SELECT coalesce(e.from_value, '') FROM issue_events e
                     WHERE e.issue_id = x.id AND e.kind = 'assignee_change' AND e.occurred_at >= x.planned_by
                     ORDER BY e.occurred_at LIMIT 1),
                    x.assignee_account_id) AS assignee_then
    FROM support x
),
rows AS (
    SELECT t.*,
           CASE WHEN t.assignee_account_id IS NULL THEN NULL
                WHEN t.giver IS NOT NULL THEN t.giver
                ELSE t.creator END AS given_by,
           CASE WHEN t.assignee_account_id IS NULL THEN NULL
                WHEN t.giver IS NOT NULL THEN t.giver_name
                ELSE t.creator_name END AS given_by_name,
           CASE WHEN t.assignee_account_id IS NULL THEN false
                WHEN t.giver IS NOT NULL THEN coalesce(t.from_empty AND t.giver = t.assignee_account_id, false)
                ELSE coalesce(t.creator = t.assignee_account_id, false) END AS picked
    FROM taken t
)
INSERT INTO support_tickets (key, title, customer, priority, how_taken, hours, status, opened_on, resolved_on,
                             person_account_id, assigned_by, html_url, self_picked, sprint_planned,
                             source, external_id, synced_at)
SELECT r.key, r.summary,
       CASE WHEN NOT r.has_pipe OR r.prefix IS NULL OR char_length(r.prefix) > 60
                 OR r.prefix ~* '^(support( call)?|(client|customer) calls?\y.*)$' THEN NULL
            ELSE r.prefix END,
       CASE WHEN lower(r.priority) IN ('blocker', 'critical', 'highest', 'high') THEN 'High'
            WHEN lower(r.priority) IN ('low', 'lowest', 'minor', 'trivial') THEN 'Low'
            ELSE 'Medium' END,
       CASE WHEN r.assignee_account_id IS NULL THEN NULL
            WHEN r.picked THEN 'Self-picked'
            ELSE 'Assigned by ' || coalesce(r.given_by_name, r.given_by, 'Jira') END,
       nullif(r.spent_hours, 0),
       CASE WHEN r.status = 'Done' THEN 'Resolved' ELSE 'Open' END,
       r.opened,
       CASE WHEN r.status = 'Done' THEN greatest(coalesce(r.resolved_on, r.opened), r.opened) END,
       r.assignee_account_id,
       CASE WHEN r.picked THEN NULL ELSE r.given_by END,
       r.html_url, r.picked,
       coalesce(r.assignee_account_id IS NOT NULL AND r.planned_by IS NOT NULL
                AND r.created_at_tool < r.planned_by
                AND r.sprint_then = r.sprint_key
                AND r.assignee_then = r.assignee_account_id, false),
       'jira', r.external_id, r.synced_at
FROM rows r
ON CONFLICT (source, external_id) DO NOTHING;
