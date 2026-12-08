-- Effort data quality (Who gives unplanned work, Review extra-mile points): the detected rows saved before the
-- detection learned to tell a self-added item, skip a 0 h one and name one requester once.
-- Reads people and extra_items only, so it applies on a Phase 1 database too.

-- 1. An Added mid-sprint item with no work on it is noise in the review queue: pending ones go (a Helped on another's
--    issue item stays at 0 h: a helper rarely logs time on someone else's ticket). A later detection
--    saves it again once hours are logged or tracked on it; a decided item is never touched.
DELETE FROM extra_items
WHERE kind = 'midsprint' AND state = 'pending' AND hours = 0;

-- 2. An Added mid-sprint item the person put into the sprint themself was given by nobody: "Self-added", which the
--    requester ranking leaves out, in place of "<their own name> · teammate".
UPDATE extra_items x
SET requested_by = 'Self-added', updated_at = now(), version = x.version + 1
FROM people p
WHERE p.id = x.person_id
  AND x.kind = 'midsprint'
  AND lower(split_part(x.requested_by, ' · ', 1)) = lower(p.name);

--    Likewise a Took over item the person reassigned to themself: "Self-picked", also left out of the ranking.
UPDATE extra_items x
SET requested_by = 'Self-picked', updated_at = now(), version = x.version + 1
FROM people p
WHERE p.id = x.person_id
  AND x.kind = 'takeover'
  AND lower(split_part(x.requested_by, ' · ', 1)) = lower(p.name);

-- 3. Helped on another's issue named the assignee by first name ("Asha · teammate"): the one person whose full
--    name starts with it, so the ranking shows one row per person.
UPDATE extra_items x
SET requested_by = m.name || substr(x.requested_by, length(split_part(x.requested_by, ' · ', 1)) + 1),
    updated_at = now(), version = x.version + 1
FROM (SELECT y.id, min(p.name) AS name
      FROM extra_items y JOIN people p ON lower(p.name) LIKE lower(split_part(y.requested_by, ' · ', 1)) || ' %'
      WHERE y.kind = 'help' AND split_part(y.requested_by, ' · ', 1) !~ '\s'
      GROUP BY y.id
      HAVING count(DISTINCT p.id) = 1) m
WHERE m.id = x.id;

-- 4. A Jira account not linked to a person kept its lowercase display name ("ravi joshi · teammate"): capitals,
--    as the detection now writes it.
UPDATE extra_items x
SET requested_by = initcap(split_part(x.requested_by, ' · ', 1))
                       || substr(x.requested_by, length(split_part(x.requested_by, ' · ', 1)) + 1),
    updated_at = now(), version = x.version + 1
WHERE x.requested_by LIKE '% · %'
  AND split_part(x.requested_by, ' · ', 1) = lower(split_part(x.requested_by, ' · ', 1))
  AND split_part(x.requested_by, ' · ', 1) ~ '[a-z]';
