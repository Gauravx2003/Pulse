-- A Jira support ticket is never self-picked (change bugs-support-live-redesign): the customer team tells a developer,
-- who creates or takes the ticket for it, so every ticket was given to its assignee. The rows V392 and the connector
-- wrote as "Self-picked" become "Assigned by" the assignee, the giver they named. Seed rows keep their meaning, and a
-- ticket taken from the queue in Pulse (ticket_work) is still self-picked.
UPDATE support_tickets t
SET self_picked = false,
    how_taken = 'Assigned by ' || coalesce(
        (SELECT coalesce(a.display_name, p.name, a.login) FROM external_accounts a
         LEFT JOIN people p ON p.id = a.person_id
         WHERE a.tool = t.source AND a.tool_account_id = t.person_account_id
         LIMIT 1),
        t.person_account_id, 'Jira'),
    assigned_by = t.person_account_id
WHERE t.source = 'jira'
  AND (t.self_picked OR t.how_taken ~* '^self-picked');
