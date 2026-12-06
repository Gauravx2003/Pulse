-- V389 build runs (change tfs-build-attribution-and-pr-cleanup, task 1.1, design.md decision 1). Additive only.
--
-- Build failure evidence captured by the TFS connector at sync time, before the tool's retention deletes it: one
-- build_runs row per build (PR builds from their Build policy evaluation, scheduled and CI builds on the shared
-- branches), its failed timeline records and its failed tests. The three are ingest tables, written only through
-- IngestService. build_disputes holds Pulse's own Dispute / Keep / Remove decisions, kept apart and keyed by the
-- build's external id, so a sync never overwrites them.
--
-- Numbered V389, in the work module's live range (x89-x99), because the range ends at V399: on a fresh database
-- this runs before V390-V399, and on one that already has V399 the runner applies it out of order. It therefore
-- depends only on V190 (external_accounts) and V200 (pull_requests), never on V399's columns.
-- pull_requests.build_state is unchanged: "Not run before merge" is 'pending' on a Completed PR, judged in calc
-- (design.md decisions 1 and 4).
-- Grants: V100 set default privileges, so pulse_app gets DML on these tables and reads the view.

-- ---------------------------------------------------------------- build runs
CREATE TABLE build_runs (
    id                       uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    definition_id            text        NOT NULL,
    definition_name          text,
    -- why the build ran; manual builds are never stored
    reason                   text        NOT NULL
                             CHECK (reason IN ('pullRequest', 'schedule', 'individualCI', 'batchedCI')),
    branch                   text,                                 -- refs/heads/<name> (refs/pull/... for PR builds)
    commit_id                text,
    repository_id            text,                                 -- for the on-demand commit-range read
    -- null while the build runs, and for a build already deleted when first seen (preview only)
    result                   text        CHECK (result IN ('none', 'succeeded', 'partiallySucceeded', 'failed', 'canceled')),
    started_at               timestamptz,
    finished_at              timestamptz,
    -- BuildFailureClassifier's verdict; null while the build has not failed. UI: Test, Build/script,
    -- Infra/timeout, Canceled, No evidence
    category                 text        CHECK (category IN ('test', 'build_script', 'infra', 'canceled', 'unknown')),
    preview                  jsonb,                                -- the policy evaluation's buildOutputPreview
    detail_captured          boolean     NOT NULL DEFAULT false,   -- timeline and test runs were read
    tests_truncated          boolean     NOT NULL DEFAULT false,   -- more failed tests than the 200 stored
    requested_for_account_id text,                                 -- TFS identity id; resolved by the view below
    url                      text,
    pull_request_id          uuid        REFERENCES pull_requests (id) ON DELETE CASCADE,  -- null for nightly / CI
    -- the Build policy evaluation behind a PR build; null for nightly / CI builds
    policy_blocking          boolean,
    evaluation_status        text        CHECK (evaluation_status IN ('queued', 'running', 'approved', 'rejected',
                                                                      'notApplicable', 'broken')),
    evaluation_stale         boolean     NOT NULL DEFAULT false,   -- expired, or the build is not current
    source                   text        NOT NULL DEFAULT 'seed',
    external_id              text,                                 -- tfs|<buildId>
    synced_at                timestamptz,
    created_at               timestamptz NOT NULL DEFAULT now(),
    updated_at               timestamptz NOT NULL DEFAULT now(),
    version                  integer     NOT NULL DEFAULT 1,
    CHECK (finished_at IS NULL OR started_at IS NULL OR finished_at >= started_at),
    CHECK ((reason = 'pullRequest') OR (pull_request_id IS NULL AND policy_blocking IS NULL AND evaluation_status IS NULL))
);
CREATE UNIQUE INDEX build_runs_source_external_uq ON build_runs (source, external_id);
CREATE INDEX build_runs_pull_request_idx ON build_runs (pull_request_id) WHERE pull_request_id IS NOT NULL;
CREATE INDEX build_runs_definition_branch_idx ON build_runs (definition_id, branch, started_at)
    WHERE reason <> 'pullRequest';
CREATE INDEX build_runs_requested_for_idx ON build_runs (requested_for_account_id)
    WHERE requested_for_account_id IS NOT NULL;

-- Failed timeline records only (a stage, job or task with result failed or canceled); succeeded steps are not kept.
CREATE TABLE build_failed_steps (
    id               uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    build_run_id     uuid        NOT NULL REFERENCES build_runs (id) ON DELETE CASCADE,
    record_type      text        NOT NULL CHECK (record_type IN ('Stage', 'Job', 'Task')),
    name             text        NOT NULL,
    result           text,
    parent_record_id text,                                         -- timeline parent, to nest task under job under stage
    -- up to 5 error messages, each truncated to 500 characters by the connector
    errors           text[]      NOT NULL DEFAULT '{}' CHECK (cardinality(errors) <= 5),
    source           text        NOT NULL DEFAULT 'seed',
    external_id      text,                                         -- tfs|<buildId>|<recordId>
    synced_at        timestamptz,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    version          integer     NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX build_failed_steps_source_external_uq ON build_failed_steps (source, external_id);
CREATE INDEX build_failed_steps_build_idx ON build_failed_steps (build_run_id);

-- Failed test results, at most 200 per build (build_runs.tests_truncated marks the rest).
CREATE TABLE build_test_failures (
    id                  uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    build_run_id        uuid        NOT NULL REFERENCES build_runs (id) ON DELETE CASCADE,
    test_run_name       text,
    automated_test_name text        NOT NULL,
    error_message       text        CHECK (char_length(error_message) <= 1000),
    source              text        NOT NULL DEFAULT 'seed',
    external_id         text,                                      -- tfs|<buildId>|<runId>|<resultId>
    synced_at           timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    version             integer     NOT NULL DEFAULT 1
);
CREATE UNIQUE INDEX build_test_failures_source_external_uq ON build_test_failures (source, external_id);
CREATE INDEX build_test_failures_build_idx ON build_test_failures (build_run_id);
CREATE INDEX build_test_failures_test_idx ON build_test_failures (automated_test_name);

-- ---------------------------------------------------------------- decisions (app-owned, never ingested)
-- One row per build. A dispute (raised_*) opens it; a manager's Keep or Remove decides it, with or without a dispute,
-- and a later decision replaces the earlier one (each change is audited by the service).
CREATE TABLE build_disputes (
    id                uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    build_source      text        NOT NULL DEFAULT 'tfs',
    build_external_id text        NOT NULL,                        -- build_runs.external_id; survives resyncs
    state             text        NOT NULL CHECK (state IN ('open', 'kept', 'removed')),
    removed_as        text        CHECK (removed_as IN ('infra', 'canceled', 'flaky')),
    raised_by         uuid        REFERENCES users (id),           -- null when a manager decided without a dispute
    raised_at         timestamptz,
    reason            text        CHECK (char_length(btrim(reason)) >= 10),
    decided_by        uuid        REFERENCES users (id),
    decided_at        timestamptz,
    decision_reason   text        CHECK (char_length(btrim(decision_reason)) >= 10),
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    version           integer     NOT NULL DEFAULT 1,
    UNIQUE (build_source, build_external_id),
    CHECK ((state = 'removed') = (removed_as IS NOT NULL)),
    CHECK ((raised_by IS NULL) = (raised_at IS NULL) AND (raised_by IS NULL) = (reason IS NULL)),
    CHECK (state <> 'open' OR raised_by IS NOT NULL),
    CHECK ((state = 'open') = (decided_by IS NULL)
           AND (decided_by IS NULL) = (decided_at IS NULL)
           AND (decided_by IS NULL) = (decision_reason IS NULL))
);
CREATE INDEX build_disputes_open_idx ON build_disputes (state) WHERE state = 'open';

-- ---------------------------------------------------------------- read view
-- The person who requested the build: the TFS identity linked in external_accounts, none for a bot or an unlinked
-- account. Nightly regressions never read it (design.md decision 5).
CREATE VIEW build_runs_with_people AS
SELECT b.id, b.definition_id, b.definition_name, b.reason, b.branch, b.commit_id, b.repository_id, b.result,
       b.started_at, b.finished_at, b.category, b.preview, b.detail_captured, b.tests_truncated,
       b.requested_for_account_id,
       CASE WHEN a.is_bot THEN NULL ELSE a.person_id END AS requested_for_id,
       b.url, b.pull_request_id, b.policy_blocking, b.evaluation_status, b.evaluation_stale,
       b.source, b.external_id, b.synced_at, b.created_at, b.updated_at, b.version
FROM build_runs b
LEFT JOIN external_accounts a ON a.tool = 'tfs' AND a.tool_account_id = b.requested_for_account_id;
