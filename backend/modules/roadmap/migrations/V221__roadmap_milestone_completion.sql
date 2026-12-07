-- V221 Road map milestone completion (change roadmap-milestone-completion, design decision 1).
--
-- The Done request, the send-back and the completion live on the milestone row: there is at most one
-- open request per milestone, and the history is in the audit log. All new columns are nullable, so
-- existing rows and the previous jar are unaffected.
-- Grants: V100 default privileges already cover milestones.

ALTER TABLE milestones
    ADD COLUMN done_requested_by  uuid        REFERENCES users (id),
    ADD COLUMN done_requested_at  timestamptz,
    ADD COLUMN done_request_note  text,                      -- ≤500 chars, checked by the service
    ADD COLUMN sent_back_by       uuid        REFERENCES users (id),
    ADD COLUMN sent_back_at       timestamptz,
    ADD COLUMN sent_back_reason   text,                      -- ≥10 chars, checked by the service
    ADD COLUMN completed_by       uuid        REFERENCES users (id),
    ADD COLUMN completed_at       timestamptz;

-- Rows already done (seed data only) count as completed when they were last updated, by the manager
-- who confirmed them.
UPDATE milestones
   SET completed_at = updated_at,
       completed_by = confirmed_by
 WHERE stage = 'done';

-- A Done request exists only on a confirmed milestone that isn't done yet.
ALTER TABLE milestones
    ADD CONSTRAINT milestones_done_request_chk
    CHECK (done_requested_at IS NULL OR (status = 'confirmed' AND stage <> 'done'));

-- completed_* are set only on a done milestone. One-way on purpose: seed files run after every
-- migration, so a fresh database gets S220's done rows without completed_*; the service always sets
-- them when it completes a milestone.
ALTER TABLE milestones
    ADD CONSTRAINT milestones_completed_chk
    CHECK (stage = 'done' OR (completed_by IS NULL AND completed_at IS NULL));

-- Pending Done requests, for the Action center.
CREATE INDEX milestones_done_requested_idx ON milestones (person_id) WHERE done_requested_at IS NOT NULL;
