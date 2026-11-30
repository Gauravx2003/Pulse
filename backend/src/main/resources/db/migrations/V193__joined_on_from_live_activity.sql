-- Employees added in Pulse (users screen or users CSV import) got the day they were added as their joining
-- date, and every day before it counts as "not here yet" in work figures, so the Jira history their linked
-- accounts bring stayed hidden. Those defaulted dates move back to the first day of linked live activity:
-- the earliest work interval start, worklog day or own (non-bot) issue event, in the company's time zone,
-- as ExternalAccountRepository.pullBackJoinedOn does on every link from now on.
--
-- Only profiles created by the app whose date is still their creation day (or empty) change, and only to an
-- earlier day; seeded profiles and dates someone set are left alone. The live views come from V290-V299:
-- on a new database, where this runs before them, there is no live activity and nothing to do.
DO $$
BEGIN
    IF to_regclass('issue_work_intervals_with_person') IS NULL
       OR to_regclass('worklogs_with_person') IS NULL
       OR to_regclass('issue_events_with_actor') IS NULL THEN
        RETURN;
    END IF;

    WITH first AS (
        SELECT p.id, least(
            (SELECT min(timezone('Asia/Kolkata', w.starts_at))::date FROM issue_work_intervals_with_person w WHERE w.person_id = p.id),
            (SELECT min(w.work_date) FROM worklogs_with_person w WHERE w.person_id = p.id),
            (SELECT min(timezone('Asia/Kolkata', e.occurred_at))::date FROM issue_events_with_actor e
             WHERE e.actor_id = p.id AND NOT e.is_bot)) AS d
        FROM people p
        WHERE p.source = 'app'
          AND (p.joined_on IS NULL OR p.joined_on = timezone('Asia/Kolkata', p.created_at)::date)
          AND EXISTS (SELECT 1 FROM external_accounts ea WHERE ea.person_id = p.id)
    )
    UPDATE people p SET joined_on = f.d, updated_at = now(), version = p.version + 1
    FROM first f
    WHERE p.id = f.id AND f.d IS NOT NULL AND (p.joined_on IS NULL OR p.joined_on > f.d);
END $$;
