-- V301 the active sprint set in Pulse (change jira-future-sprints, "Active sprint override"). Additive only.
-- Some Jira teams never start a sprint or give it dates: they plan issues into it and agree verbally which one
-- runs. An Admin or Manager then marks that sprint active in Pulse with a start and end date.
--
-- Setting it writes the chosen window into starts_on, work_ends_on and ends_on as well, so every reader of sprint
-- dates sees one window, and keeps it in manual_start_date and manual_end_date. The Jira connector leaves the
-- three date columns alone while Jira has no dates for the sprint, so a sync keeps the window; once Jira gives the
-- sprint its own dates they win. PeriodCalendar reads a sprint with is_manual_active as Jira state 'active', so a
-- sync writing state 'future' never demotes it. At most one sprint is manually active.

ALTER TABLE sprints ADD COLUMN is_manual_active boolean NOT NULL DEFAULT false;

ALTER TABLE sprints ADD COLUMN manual_start_date date;

-- the last working day of the window, as work_ends_on
ALTER TABLE sprints ADD COLUMN manual_end_date date;

-- the user who last set or cleared the override, and when (updated_at changes with every sync, so it cannot say)
ALTER TABLE sprints ADD COLUMN updated_by uuid REFERENCES users (id) ON DELETE SET NULL;

ALTER TABLE sprints ADD COLUMN manual_updated_at timestamptz;

ALTER TABLE sprints ADD CONSTRAINT sprints_manual_window
    CHECK ((manual_start_date IS NULL) = (manual_end_date IS NULL) AND (manual_end_date IS NULL OR manual_end_date >= manual_start_date));

ALTER TABLE sprints ADD CONSTRAINT sprints_manual_active_has_window
    CHECK (NOT is_manual_active OR manual_start_date IS NOT NULL);

CREATE UNIQUE INDEX sprints_one_manual_active ON sprints ((true)) WHERE is_manual_active;
