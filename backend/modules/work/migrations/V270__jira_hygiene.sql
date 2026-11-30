-- V270 Jira hygiene: stored end-date slippage and hygiene violations (Track 2, task 3.1, change
-- jira-hygiene-and-slippage, design.md decision 2). Additive only: two new tables, no existing column,
-- constraint or row changes. Nothing is back-filled here: HygieneRefresh fills both tables from the stored
-- Jira changelog on its first run (the work.jira-hygiene-refresh job, or after the next Jira sync).
-- V270 sits below the V29x live migrations on purpose (the next free slot in the Track 2 range); it needs
-- only issues (V200), people and users (V100), so it applies in any order after them.

-- One row per issue that has an End Time (Dev): the per-issue summary read by the issue drawer and the
-- Jira violations section. Replaced by every refresh (a row is rewritten only when a value changed, and
-- deleted once the issue no longer has a summary). Dates are the End Time (Dev) instants as parsed in
-- Asia/Kolkata. The push list itself is read from issue_events, not stored here.
--   push_count / days_pushed    pushes that are not ignored, and their calendar days
--   late / silent_push_count    pushes that are not ignored and were late / silent
--   ignored_push_count          pushes ignored as a year typo or as part of a bulk-update burst
--   refreshed_at                when the refresh last wrote the row (it skips unchanged rows)
CREATE TABLE issue_slippage (
    issue_id            uuid        PRIMARY KEY REFERENCES issues (id) ON DELETE CASCADE,
    original_dev_end    timestamptz,
    current_dev_end     timestamptz,
    push_count          integer     NOT NULL DEFAULT 0 CHECK (push_count >= 0),
    days_pushed         integer     NOT NULL DEFAULT 0 CHECK (days_pushed >= 0),
    late_push_count     integer     NOT NULL DEFAULT 0 CHECK (late_push_count >= 0),
    silent_push_count   integer     NOT NULL DEFAULT 0 CHECK (silent_push_count >= 0),
    ignored_push_count  integer     NOT NULL DEFAULT 0 CHECK (ignored_push_count >= 0),
    last_push_at        timestamptz,
    refreshed_at        timestamptz NOT NULL DEFAULT now()
);

-- One row per detected occurrence of a hygiene rule, and its manager review. The refresh upserts by
-- occurrence_key and never writes the review columns, so a re-detection keeps the review:
--   occurrence_key  'rule:<event external id>' for changelog rules, 'wip_excess:<person id>:<first day>' for WIP
--   issue_id        null for wip_excess (a run spans several issues; detail.keys lists them)
--   person_id       the matched assignee at the moment of the change (attribution)
--   actor_account_id the Jira account that made the change (the modifier of a push)
--   day             the Asia/Kolkata day of occurred_at (the first day of a WIP run)
--   detail          push: {from, to, days, late, silent, pushNo, comment}; WIP: {firstDay, lastDay, peak, keys}
--   ignored_reason  typo or burst: listed with its reason, counts toward nothing
--   review_status   open until a manager marks it legit or keeps it flagged
--   detected        false once a reviewed row is no longer detected: kept, and hidden everywhere
--                   (an open row that is no longer detected is deleted instead)
--   version         optimistic lock of the review (409 on a stale version)
CREATE TABLE jira_violations (
    id                uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    rule              text        NOT NULL
                      CHECK (rule IN ('end_push', 'start_missing', 'end_missing', 'todo_done', 'reopened',
                                      'qa_send_back', 'blocked_no_comment', 'wip_excess')),
    occurrence_key    text        NOT NULL,
    issue_id          uuid        REFERENCES issues (id) ON DELETE CASCADE,
    person_id         uuid        NOT NULL REFERENCES people (id) ON DELETE CASCADE,
    actor_account_id  text,
    occurred_at       timestamptz NOT NULL,
    day               date        NOT NULL,
    detail            jsonb       NOT NULL DEFAULT '{}'::jsonb,
    ignored_reason    text        CHECK (ignored_reason IN ('typo', 'burst')),
    review_status     text        NOT NULL DEFAULT 'open'
                      CHECK (review_status IN ('open', 'legit', 'flagged')),
    review_note       text        CHECK (char_length(review_note) <= 500),
    reviewed_by       uuid        REFERENCES users (id) ON DELETE SET NULL,
    reviewed_at       timestamptz,
    detected          boolean     NOT NULL DEFAULT true,
    version           integer     NOT NULL DEFAULT 1,
    refreshed_at      timestamptz NOT NULL DEFAULT now(),
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT jira_violations_occurrence_uq UNIQUE (occurrence_key),
    CHECK (issue_id IS NOT NULL OR rule = 'wip_excess'),
    CHECK (review_status = 'open' OR reviewed_at IS NOT NULL)
);
-- The section and the formula read a person's rows by day; the drawer reads an issue's rows.
CREATE INDEX jira_violations_person_day_idx ON jira_violations (person_id, day);
CREATE INDEX jira_violations_issue_idx ON jira_violations (issue_id) WHERE issue_id IS NOT NULL;
-- The app role reads and writes both tables through the default privileges of V100.
