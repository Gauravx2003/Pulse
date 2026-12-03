-- S372 retires the demo's seeded culture signals (change culture-values-real-stack, task 5.4). S120 loaded the 12
-- parameters the prototype generates (Confluence, idea board, onboarding checklist, ...) into culture_signals with
-- is_simulated = true. Every culture parameter is now measured from Jira, TFS or Pulse, and nothing reads that table,
-- so the demo rows go. Seeds are forward-only: S120 stays as it was applied, and this later seed removes its rows.
DELETE FROM culture_signals WHERE is_simulated;
