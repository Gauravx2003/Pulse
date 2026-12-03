-- V395 a Jira bug whose summary starts with "PROD |" or "PROD:" (any case) was found in Production, as one labelled
-- prod is (JiraMapper.environment, PROD_PREFIX). The connector writes this from now on; this back-fills the bugs already
-- synced. Seed rows keep their environment.
UPDATE bugs
SET environment = 'Production',
    updated_at = now(),
    version = version + 1
WHERE source = 'jira'
  AND environment <> 'Production'
  AND title ~* '^\s*prod\s*[|:]';
