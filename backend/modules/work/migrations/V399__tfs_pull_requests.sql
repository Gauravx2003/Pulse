-- V399 TFS pull requests and commit days (change tfs-live-connector, task 1.2, design.md decision 2). Additive only:
-- new columns with defaults or nulls, and four read views. Seed rows keep every value they had.
--
-- The TFS live connector stores tool account ids on its rows, as the Jira connector does (V290, V298): nothing writes
-- a person at sync time. The *_with_people views resolve a row's person: the stored person column when it is set
-- (seed rows), else the person linked to its account in external_accounts, none for a bot. PR authors, reviewers and
-- commenters are TFS identities (tool 'tfs', the identity GUID); commit authors are commit e-mails (tool 'tfs-git',
-- lower case), two tools so a domain account id never meets an e-mail.

-- ---------------------------------------------------------------- pull requests
ALTER TABLE pull_requests ADD COLUMN is_draft boolean NOT NULL DEFAULT false;          -- listed, never scored
ALTER TABLE pull_requests ADD COLUMN size_approximate boolean NOT NULL DEFAULT false;  -- sized by file count
-- passed | failed | pending | na (no build policy on the target branch); null on seed rows, which keep build_passed
ALTER TABLE pull_requests ADD COLUMN build_state text CHECK (build_state IN ('passed', 'failed', 'pending', 'na'));
ALTER TABLE pull_requests ADD COLUMN author_account_id text;
ALTER TABLE pull_requests ADD COLUMN source_branch text;
ALTER TABLE pull_requests ADD COLUMN target_branch text;
-- the description's markdown headings, trimmed and lower case; null on seed rows (they keep has_summary & co.)
ALTER TABLE pull_requests ADD COLUMN description_headings text[];
-- the source commit the stored size was measured at: sizing reruns only when the PR's head moved
ALTER TABLE pull_requests ADD COLUMN size_commit_id text;

ALTER TABLE pr_reviews ADD COLUMN reviewer_account_id text;
ALTER TABLE pr_comments ADD COLUMN author_account_id text;
ALTER TABLE commit_days ADD COLUMN account_id text;

CREATE INDEX pull_requests_author_account_idx ON pull_requests (author_account_id) WHERE author_account_id IS NOT NULL;
CREATE INDEX pr_reviews_reviewer_account_idx ON pr_reviews (reviewer_account_id) WHERE reviewer_account_id IS NOT NULL;
CREATE INDEX pr_comments_author_account_idx ON pr_comments (author_account_id) WHERE author_account_id IS NOT NULL;
CREATE INDEX commit_days_account_idx ON commit_days (account_id, commit_date) WHERE account_id IS NOT NULL;

-- ---------------------------------------------------------------- read views
CREATE VIEW pull_requests_with_people AS
SELECT p.id, p.number, p.tool, p.repo, p.title, p.suggested_title,
       coalesce(p.author_id, CASE WHEN a.is_bot THEN NULL ELSE a.person_id END) AS author_id,
       p.work_item_key, p.status, p.opened_at, p.merged_at, p.lines_changed, p.files_changed,
       p.has_summary, p.has_testing, p.has_risk, p.build_passed, p.first_review_hours, p.url,
       p.source, p.external_id, p.synced_at, p.created_at, p.updated_at, p.version,
       p.is_draft, p.size_approximate, p.build_state, p.author_account_id, p.source_branch, p.target_branch,
       p.description_headings, p.size_commit_id
FROM pull_requests p
LEFT JOIN external_accounts a ON a.tool = 'tfs' AND a.tool_account_id = p.author_account_id;

CREATE VIEW pr_reviews_with_people AS
SELECT r.id, r.pull_request_id,
       coalesce(r.reviewer_id, CASE WHEN a.is_bot THEN NULL ELSE a.person_id END) AS reviewer_id,
       r.vote, r.reviewed_at, r.source, r.external_id, r.synced_at, r.created_at, r.updated_at, r.version,
       r.reviewer_account_id
FROM pr_reviews r
LEFT JOIN external_accounts a ON a.tool = 'tfs' AND a.tool_account_id = r.reviewer_account_id;

CREATE VIEW pr_comments_with_people AS
SELECT c.id, c.pull_request_id, c.review_id,
       coalesce(c.author_id, CASE WHEN a.is_bot THEN NULL ELSE a.person_id END) AS author_id,
       c.body, c.is_resolved, c.commented_at, c.source, c.external_id, c.synced_at, c.created_at, c.updated_at,
       c.version, c.author_account_id
FROM pr_comments c
LEFT JOIN external_accounts a ON a.tool = 'tfs' AND a.tool_account_id = c.author_account_id;

CREATE VIEW commit_days_with_people AS
SELECT d.id,
       coalesce(d.person_id, CASE WHEN a.is_bot THEN NULL ELSE a.person_id END) AS person_id,
       d.commit_date, d.commit_count, d.issue_keys, d.first_commit_at, d.last_commit_at,
       d.source, d.external_id, d.synced_at, d.created_at, d.updated_at, d.version, d.account_id
FROM commit_days d
LEFT JOIN external_accounts a ON a.tool = 'tfs-git' AND a.tool_account_id = d.account_id;
