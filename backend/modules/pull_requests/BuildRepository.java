package com.pulse.modules.pull_requests;

import com.pulse.calc.work.PrFormulas;
import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Build evidence, decisions and Build health (change tfs-build-attribution-and-pr-cleanup, tasks 4.1 to 4.3): reads of
 * {@code build_runs}, {@code build_failed_steps}, {@code build_test_failures} and the PRs they belong to, and writes of
 * {@code build_disputes}. SQL only; the rules are {@link BuildService}'s.
 */
final class BuildRepository extends BaseRepository
{
    BuildRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * The PR's deciding build, {@code {source, externalId}}: of its blocking Build policies (its optional ones when it has
     * no blocking one), the latest. With {@code rejected}, only a rejected evaluation, the build the build check reads
     * ({@link PrFormulas#BUILD_JSON}); else whatever its result. Null when none was captured.
     */
    Future<JsonObject> decidingBuild(UUID prId, boolean rejected)
    {
        return queryOne("""
                SELECT b.source, b.external_id AS "externalId" FROM build_runs b
                WHERE b.pull_request_id = $1 AND (NOT $2 OR b.evaluation_status = 'rejected')
                  AND coalesce(b.policy_blocking, false) = coalesce((SELECT bool_or(x.policy_blocking) FROM build_runs x
                                                                     WHERE x.pull_request_id = $1), false)
                ORDER BY b.started_at DESC NULLS LAST, b.external_id DESC LIMIT 1""", Tuple.of(prId, rejected));
    }

    /**
     * A build with its failed steps (stage, job, task, errors, as the timeline nests them), failed tests and the
     * decision on it, with the names of who raised and decided it; null when it does not exist.
     */
    Future<JsonObject> evidence(String source, String externalId)
    {
        return queryOne("""
                SELECT b.id, b.external_id AS "externalId", b.definition_id AS "definitionId",
                       b.definition_name AS "definitionName", b.reason, b.branch, b.commit_id AS "commitId", b.result,
                       to_char(b.started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "startedAt",
                       to_char(b.finished_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "finishedAt",
                       b.category, b.preview, b.detail_captured AS "detailCaptured", b.tests_truncated AS "testsTruncated",
                       b.url, b.policy_blocking AS "policyBlocking", b.evaluation_status AS "evaluationStatus",
                       b.evaluation_stale AS "evaluationStale",
                       coalesce((SELECT json_agg(json_build_object('recordType', s.record_type, 'name', s.name, 'result', s.result,
                                                                   'parent', s.parent_record_id, 'id', s.external_id,
                                                                   'errors', to_json(s.errors))
                                                 ORDER BY CASE s.record_type WHEN 'Stage' THEN 0 WHEN 'Job' THEN 1 ELSE 2 END, s.name, s.id)
                                 FROM build_failed_steps s WHERE s.build_run_id = b.id), '[]'::json) AS "failedSteps",
                       coalesce((SELECT json_agg(json_build_object('name', t.automated_test_name, 'message', t.error_message,
                                                                   'run', t.test_run_name)
                                                 ORDER BY t.automated_test_name, t.id)
                                 FROM build_test_failures t WHERE t.build_run_id = b.id), '[]'::json) AS "failedTests",
                       (SELECT json_build_object('state', d.state, 'removedAs', d.removed_as, 'reason', d.reason,
                                                 'raisedBy', d.raised_by, 'raisedByName', ru.name,
                                                 'raisedAt', to_char(d.raised_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
                                                 'decidedBy', d.decided_by, 'decidedByName', du.name,
                                                 'decidedAt', to_char(d.decided_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
                                                 'decisionReason', d.decision_reason)
                        FROM build_disputes d LEFT JOIN users ru ON ru.id = d.raised_by LEFT JOIN users du ON du.id = d.decided_by
                        WHERE d.build_source = b.source AND d.build_external_id = b.external_id) AS decision
                FROM build_runs b WHERE b.source = $1 AND b.external_id = $2""", Tuple.of(source, externalId));
    }

    /** Whether {@code managerUserId} is the current direct manager of the person {@code personId}. */
    Future<Boolean> directManager(UUID managerUserId, String personId)
    {
        if (personId == null)
        {
            return Future.succeededFuture(false);
        }

        return queryOne("""
                SELECT EXISTS (SELECT 1 FROM reporting_lines rl JOIN people p ON p.user_id = rl.user_id
                               WHERE p.id = $1 AND rl.manager_id = $2 AND rl.valid_to IS NULL) AS yes""",
                Tuple.of(UUID.fromString(personId), managerUserId))
                .map(row -> row != null && row.getBoolean("yes", false));
    }

    /** The decision row on a build: {@code {state, removedAs, raisedBy}}; null when none. */
    Future<JsonObject> decision(String source, String externalId)
    {
        return queryOne("""
                SELECT state, removed_as AS "removedAs", raised_by AS "raisedBy" FROM build_disputes
                WHERE build_source = $1 AND build_external_id = $2""", Tuple.of(source, externalId));
    }

    /** Opens a dispute on a build that has no decision row yet; resolves to the rows written (0 when one exists). */
    Future<Integer> dispute(String source, String externalId, UUID raisedBy, String reason)
    {
        return execute("""
                INSERT INTO build_disputes (build_source, build_external_id, state, raised_by, raised_at, reason)
                VALUES ($1, $2, 'open', $3, now(), $4)
                ON CONFLICT (build_source, build_external_id) DO NOTHING""", Tuple.of(source, externalId, raisedBy, reason));
    }

    /** Keeps or removes a build, with or without a dispute; a later decision replaces the earlier one. */
    Future<Integer> decide(String source, String externalId, String state, String removedAs, UUID decidedBy, String reason)
    {
        return execute("""
                INSERT INTO build_disputes (build_source, build_external_id, state, removed_as, decided_by, decided_at,
                                            decision_reason)
                VALUES ($1, $2, $3, $4, $5, now(), $6)
                ON CONFLICT (build_source, build_external_id) DO UPDATE
                SET state = EXCLUDED.state, removed_as = EXCLUDED.removed_as, decided_by = EXCLUDED.decided_by,
                    decided_at = EXCLUDED.decided_at, decision_reason = EXCLUDED.decision_reason, updated_at = now(),
                    version = build_disputes.version + 1""",
                Tuple.of(source, externalId, state, removedAs, decidedBy, reason));
    }

    /** One scheduled or CI run of a definition on a branch (short name); null when it is not one. */
    Future<JsonObject> nightlyRun(UUID id, String definitionId, String branch)
    {
        return queryOne(NIGHTLY_RUN + """
                 WHERE b.id = $1 AND b.definition_id = $2 AND lower(b.branch) = lower('refs/heads/' || $3)
                   AND b.reason IN ('schedule', 'individualCI', 'batchedCI')""", Tuple.of(id, definitionId, branch));
    }

    /** The finished run of the same definition and branch before {@code run}; null for its first run. */
    Future<JsonObject> previousRun(JsonObject run)
    {
        return queryOne(NIGHTLY_RUN + """
                 WHERE b.definition_id = $1 AND lower(b.branch) = lower('refs/heads/' || $2)
                   AND b.reason IN ('schedule', 'individualCI', 'batchedCI') AND b.result IS NOT NULL
                   AND (b.started_at, b.id) < ($3::timestamptz, $4::uuid)
                ORDER BY b.started_at DESC, b.id DESC LIMIT 1""",
                Tuple.of(run.getString("definitionId"), run.getString("branch"),
                        OffsetDateTime.parse(run.getString("startedAt")), UUID.fromString(run.getString("id"))));
    }

    /** PRs merged into {@code branch} (short name) after {@code after} and up to {@code until}: context only, no author. */
    Future<JsonArray> mergedBetween(String branch, String after, String until)
    {
        return queryList("""
                SELECT p.id, p.number, p.tool, p.repo, p.title,
                       to_char(p.merged_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "mergedAt"
                FROM pull_requests p
                WHERE lower(p.target_branch) = lower($1) AND p.merged_at > $2::timestamptz AND p.merged_at <= $3::timestamptz
                ORDER BY p.merged_at, p.id""",
                Tuple.of(branch, OffsetDateTime.parse(after), OffsetDateTime.parse(until)));
    }

    private static final String NIGHTLY_RUN = """
            SELECT b.id, b.definition_id AS "definitionId", b.definition_name AS "definitionName",
                   regexp_replace(b.branch, '^refs/heads/', '', 'i') AS branch, b.commit_id AS "commitId",
                   b.repository_id AS "repositoryId", b.result, b.category, b.url, b.tests_truncated AS "testsTruncated",
                   to_char(b.started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "startedAt",
                   to_char(b.finished_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "finishedAt",
                   coalesce((SELECT json_agg(json_build_object('name', t.automated_test_name, 'message', t.error_message)
                                             ORDER BY t.automated_test_name, t.id)
                             FROM build_test_failures t WHERE t.build_run_id = b.id), '[]'::json) AS "failedTestDetail",
                   coalesce((SELECT json_agg(DISTINCT t.automated_test_name) FROM build_test_failures t
                             WHERE t.build_run_id = b.id), '[]'::json) AS "failedTests"
            FROM build_runs b
            """;
}
