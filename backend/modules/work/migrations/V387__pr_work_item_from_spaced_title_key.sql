-- PR work items saved before the TFS mapping read a spaced Jira key in the title ("ABC - 123"): the title had no
-- key then, so the description or source branch gave one (a CWE id, another issue) or none. The work item is
-- the title's first key, as TfsMapper.workItemKey reads it now: hyphen with optional spaces or tabs, saved
-- without them. Rows already holding that key are left alone; a PR whose title has no key keeps its own.
-- Reads pull_requests' title and work_item_key only (V200), so it applies on a Phase 1 database too.
UPDATE pull_requests p
SET work_item_key = t.k[1] || '-' || t.k[2], updated_at = now(), version = p.version + 1
FROM (SELECT id, regexp_match(title, '\y([A-Z][A-Z0-9]+)[ \t]*-[ \t]*([0-9]+)\y') AS k FROM pull_requests) t
WHERE t.id = p.id
  AND t.k IS NOT NULL
  AND p.work_item_key IS DISTINCT FROM t.k[1] || '-' || t.k[2];
