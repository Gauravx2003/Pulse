-- V289 undated and future Jira sprints (Track 2, change jira-future-sprints).
-- Jira teams create a future sprint and plan issues into it before giving it dates. Until now the connector
-- dropped such a sprint (starts_on, work_ends_on and ends_on were NOT NULL) and its issues showed no sprint.
--
-- Additive for every existing row: the three date columns become nullable (seed and dated live sprints keep
-- their dates), and two nullable columns are added. A sprint has either all three dates or none.

ALTER TABLE sprints ALTER COLUMN starts_on DROP NOT NULL;
ALTER TABLE sprints ALTER COLUMN work_ends_on DROP NOT NULL;
ALTER TABLE sprints ALTER COLUMN ends_on DROP NOT NULL;

ALTER TABLE sprints ADD CONSTRAINT sprints_dates_all_or_none
    CHECK ((starts_on IS NULL) = (work_ends_on IS NULL) AND (work_ends_on IS NULL) = (ends_on IS NULL));

-- Jira's sprint state, lower case: active, future or closed. Null for seed sprints and for live rows written
-- before this version (the next sync fills it). PeriodCalendar never treats a sprint without dates as active.
ALTER TABLE sprints ADD COLUMN state text CHECK (state IN ('active', 'future', 'closed'));

-- The Jira board the sprint belongs to (its origin board), as Jira's id. Null when unknown.
ALTER TABLE sprints ADD COLUMN board_id text;
