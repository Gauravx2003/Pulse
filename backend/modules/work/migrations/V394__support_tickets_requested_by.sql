-- V394 support tickets: self-picked again, and "Assigned by" oneself no more (Jira mapping version 13). V393 made every
-- Jira ticket "Assigned by" its giver, so a ticket its assignee gave to themselves read "Assigned by <themselves>". Now:
--   * moved from unassigned to the assignee by the assignee's own changelog entry: Self-picked;
--   * any other ticket the assignee gave themselves (created assigned to themselves, or taken over from someone): plain
--     "Assigned" for now. Whether it is "Requested by" its Reporter or Self-picked depends on the Jira Reporter, which
--     Pulse does not store: the full read that mapping version 13 starts writes it from Jira.
-- A ticket someone else gave keeps "Assigned by" them. Seed rows and Pulse's own ticket_work are untouched.
WITH last_given AS (
    SELECT DISTINCT ON (t.id) t.id,
           e.actor_account_id AS giver,
           coalesce(e.from_value, '') = '' AS from_unassigned
    FROM support_tickets t
    JOIN issues i ON i.source = t.source AND i.external_id = t.external_id AND i.issue_type = 'Support'
    JOIN issue_events e ON e.issue_id = i.id AND e.kind = 'assignee_change' AND e.to_value = t.person_account_id
    WHERE t.source = 'jira' AND t.person_account_id IS NOT NULL
    ORDER BY t.id, e.occurred_at DESC
)
UPDATE support_tickets t
SET self_picked = coalesce(g.from_unassigned AND g.giver = t.person_account_id, false),
    how_taken = CASE WHEN coalesce(g.from_unassigned AND g.giver = t.person_account_id, false) THEN 'Self-picked'
                     ELSE 'Assigned' END,
    assigned_by = NULL
FROM support_tickets s
LEFT JOIN last_given g ON g.id = s.id
WHERE s.id = t.id
  AND t.source = 'jira'
  AND t.person_account_id IS NOT NULL
  AND t.assigned_by = t.person_account_id;
