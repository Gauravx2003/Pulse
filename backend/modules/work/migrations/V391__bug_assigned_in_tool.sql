-- V391 whether a bug has an assignee at all (Phase 2 range, after V390, whose views it rebuilds). A live bug's assignee can be
-- a Jira user no person is linked to (someone outside the imported team): assignee_id is then null, yet the bug is
-- being fixed. Bugs & support offers only bugs nobody has, in Jira or in Pulse, to pick up. Columns are only added at
-- the end, so both views keep every column readers use.

CREATE OR REPLACE VIEW bugs_with_people AS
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
       b.source, b.external_id, b.synced_at,
       b.assignee_account_id
FROM bugs b
LEFT JOIN external_accounts a ON a.tool = b.source AND a.tool_account_id = b.assignee_account_id
LEFT JOIN external_accounts f ON f.tool = b.source AND f.tool_account_id = b.fixed_by_account_id
LEFT JOIN LATERAL (SELECT i.assignee_id FROM issues_with_assignee i
                   WHERE i.key = b.caused_by_key
                   ORDER BY (i.source = b.source) DESC, i.updated_at DESC LIMIT 1) c ON b.caused_by_key IS NOT NULL
WHERE b.source = 'seed'
   OR NOT EXISTS (SELECT 1 FROM issues i
                  WHERE i.source = b.source AND i.external_id = b.external_id AND i.issue_type <> 'Bug');

-- As V390, plus assigned: someone has the bug, a person in Pulse or any user in the tool.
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
       b.reopen_count, b.html_url,
       (w.assignee_id IS NOT NULL OR b.assignee_id IS NOT NULL OR b.assignee_account_id IS NOT NULL) AS assigned
FROM bugs_with_people b
LEFT JOIN bug_work w ON w.bug_id = b.id;
