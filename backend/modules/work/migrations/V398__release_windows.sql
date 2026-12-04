-- V398 releases keep only the dates Jira gives, and the view release_windows dates every release from its work
-- (change jira-fix-versions). Jira versions often have no start or release date and are never marked released;
-- inventing dates for them gave every such release one window from the first undated version to today. Now:
--   * releases.starts_on and ends_on may be null (a Jira version without that date), and a Jira row's dates are
--     cleared here: the full sync of mapping version 16 writes Jira's own dates back. archived is Jira's flag.
--   * release_windows: one row per release with the window its periods use. A stored date wins. A missing start or
--     end comes from the dated sprints holding the release's issues: from the sprint start of the 10th percentile
--     issue to the sprint end of the 90th percentile one, so a few stray issues do not stretch it. Without any dated
--     sprint it comes from the issues, when at least half are resolved: the start (else creation) of the 10th
--     percentile issue to the resolution of the 90th percentile resolved one. A start after the end is moved to the end. starts_on or ends_on is null
--     when nothing dates the release (a future version with no dated sprint yet); such a release is no period.
--   * sprint_keys: the sprints of the release. With both dates stored (the seed, a dated Jira version), every
--     sprint starting inside them, as before; otherwise the dated sprints holding 2 or more of its issues that
--     start inside its window. Oldest first.
ALTER TABLE releases ALTER COLUMN starts_on DROP NOT NULL;
ALTER TABLE releases ALTER COLUMN ends_on DROP NOT NULL;
ALTER TABLE releases ADD COLUMN archived boolean NOT NULL DEFAULT false;

UPDATE releases SET starts_on = NULL, ends_on = NULL WHERE source = 'jira';

CREATE VIEW release_windows AS
WITH by_sprint AS (
    SELECT i.release_id,
           percentile_disc(0.1) WITHIN GROUP (ORDER BY s.starts_on) AS first_on,
           percentile_disc(0.9) WITHIN GROUP (ORDER BY s.ends_on) AS last_on
    FROM issues i JOIN sprints s ON s.id = i.sprint_id
    WHERE i.release_id IS NOT NULL AND s.starts_on IS NOT NULL AND s.ends_on IS NOT NULL
    GROUP BY i.release_id
), by_issue AS (
    SELECT i.release_id,
           percentile_disc(0.1) WITHIN GROUP (ORDER BY coalesce(i.started_on, i.created_at::date)) AS first_on,
           percentile_disc(0.9) WITHIN GROUP (ORDER BY i.resolved_on) FILTER (WHERE i.resolved_on IS NOT NULL) AS last_on
    FROM issues i
    WHERE i.release_id IS NOT NULL
    GROUP BY i.release_id
    HAVING count(i.resolved_on) * 2 >= count(*)
), dated AS (
    SELECT r.id, r.key, r.name, r.release_date, r.status, r.archived, r.source, r.external_id,
           r.starts_on IS NOT NULL AND r.ends_on IS NOT NULL AS stored,
           coalesce(r.starts_on, bs.first_on, bi.first_on, r.release_date) AS starts_on,
           coalesce(r.ends_on, bs.last_on, bi.last_on) AS ends_on
    FROM releases r
    LEFT JOIN by_sprint bs ON bs.release_id = r.id
    LEFT JOIN by_issue bi ON bi.release_id = r.id AND bs.release_id IS NULL
)
SELECT d.id, d.key, d.name, d.release_date, d.status, d.archived, d.source, d.external_id,
       least(d.starts_on, d.ends_on) AS starts_on, d.ends_on,
       CASE
           WHEN d.ends_on IS NULL THEN ARRAY[]::text[]
           WHEN d.stored THEN ARRAY(SELECT s.key FROM sprints s
                                    WHERE s.starts_on BETWEEN d.starts_on AND d.ends_on ORDER BY s.starts_on, s.key)
           ELSE ARRAY(SELECT s.key FROM sprints s JOIN issues i ON i.sprint_id = s.id AND i.release_id = d.id
                      WHERE s.starts_on BETWEEN least(d.starts_on, d.ends_on) AND d.ends_on
                      GROUP BY s.key, s.starts_on HAVING count(*) >= 2 ORDER BY s.starts_on, s.key)
       END AS sprint_keys
FROM dated d;
