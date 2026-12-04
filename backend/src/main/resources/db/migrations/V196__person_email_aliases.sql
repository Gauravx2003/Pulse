-- V196 e-mail aliases of a person (Track 3 for Track 1's platform range, change tfs-live-connector, task 1.1,
-- design.md decision 7). Additive only: one new table and one new column with a default.
--
-- A person can commit under more than one e-mail (a work address and a personal Git address). HR (users.all) adds
-- and removes aliases; an employee may propose one for their own person, which HR approves or rejects. An approved
-- alias links the tool accounts that report that e-mail to the person, from the next read.
--
-- The e-mail is unique ignoring case, as users.email is (a unique index on lower(email), the repository's
-- convention, rather than the citext extension).
CREATE TABLE person_email_aliases (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    person_id   uuid        NOT NULL REFERENCES people (id) ON DELETE CASCADE,
    email       text        NOT NULL CHECK (length(email) BETWEEN 3 AND 254 AND position('@' IN email) > 1),
    status      text        NOT NULL DEFAULT 'proposed' CHECK (status IN ('proposed', 'approved', 'rejected')),
    proposed_by uuid        REFERENCES users (id) ON DELETE SET NULL,
    decided_by  uuid        REFERENCES users (id) ON DELETE SET NULL,
    decided_at  timestamptz,
    reason      text        CHECK (reason IS NULL OR length(reason) <= 500),
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    version     integer     NOT NULL DEFAULT 1,
    -- a proposal has no decision yet; an approved or rejected alias records who decided and when
    CHECK ((status = 'proposed') = (decided_at IS NULL))
);
CREATE UNIQUE INDEX person_email_aliases_email_uq ON person_email_aliases (lower(email));
CREATE INDEX person_email_aliases_person_idx ON person_email_aliases (person_id);
CREATE INDEX person_email_aliases_proposed_idx ON person_email_aliases (created_at) WHERE status = 'proposed';

-- Whether an approved alias made this account's link to a person. Rejecting or removing the alias unlinks only these
-- rows; a link an Admin set by hand (false) stays.
ALTER TABLE external_accounts ADD COLUMN linked_by_alias boolean NOT NULL DEFAULT false;
