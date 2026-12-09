-- S121 (change risk-appetite-rm-confirmation, task 6.1): the team does not use a Jira "risk" label, so the seeded
-- reported risks of S120 no longer name it as their source. S120 is applied and forward-only, so the label is changed
-- here. No culture parameter reads this key; Risk Appetite counts manager-confirmed candidates.

UPDATE culture_signals
SET source_label = 'Confirmed early risks · Q3'
WHERE param_key = 'risks_raised_in_planning' AND source_label = 'Jira label “risk” · Q3';
