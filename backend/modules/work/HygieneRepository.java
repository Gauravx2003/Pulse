package com.pulse.modules.work;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/**
 * SQL of the Jira hygiene pass (change jira-hygiene-and-slippage, task 3.2, design.md decisions 2 and 4): the
 * reads that feed {@link com.pulse.calc.work.JiraHygiene#detect} with the camelCase keys it expects, and the
 * writes of {@code issue_slippage} and {@code jira_violations} (V270). {@link HygieneRefresh} runs the writes in
 * one transaction.
 *
 * <p>Scope (design decision 4): the Jira issues of linked people, that is, whose current assignee is linked to a
 * person, or whose assignee history names one (an issue reassigned away from a person still carries that person's
 * earlier changes). A bulk-update burst is therefore seen across the actor's changes on these issues only.
 * Detection attributes rows only to the people returned by {@link #people()}.
 */
public final class HygieneRepository extends BaseRepository
{
    /** The source of live Jira rows (issues.source, external_accounts.tool). */
    static final String JIRA = "jira";

    /** The ids of the issues in scope ($1 = the Jira source): a linked current assignee, or one in the history. */
    private static final String SCOPE = """
            SELECT i.id FROM issues_with_assignee i
            WHERE i.source = $1 AND i.assignee_id IS NOT NULL
            UNION
            SELECT v.issue_id FROM issue_events_with_actor v
            JOIN issues i ON i.id = v.issue_id
            WHERE i.source = $1 AND v.kind = 'assignee_change'
              AND EXISTS (SELECT 1 FROM external_accounts a
                          WHERE a.tool = $1 AND NOT a.is_bot AND a.person_id::text IN (v.from_person, v.to_person))
            """;

    public HygieneRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /** The columns of one violation as the section, the drawer and the review answer show it. */
    private static final String VIOLATION = """
            SELECT v.id::text AS id, v.rule, v.person_id::text AS "personId", i.id::text AS "issueId", i.key AS "issueKey",
                   i.summary AS "issueSummary", v.occurred_at AS "occurredAt", to_char(v.day, 'YYYY-MM-DD') AS day, v.detail,
                   v.ignored_reason AS "ignoredReason", v.review_status AS "reviewStatus", v.review_note AS "reviewNote",
                   v.reviewed_by::text AS "reviewedBy", u.name AS reviewer, v.reviewed_at AS "reviewedAt", v.version,
                   v.detected, p.user_id::text AS "personUserId"
            FROM jira_violations v
            JOIN people p ON p.id = v.person_id
            LEFT JOIN issues i ON i.id = v.issue_id
            LEFT JOIN users u ON u.id = v.reviewed_by
            """;

    // ------------------------------------------------------------------ reads

    /**
     * {@code [{id, key, issueType, assigneeId, devStart, devEnd}]}: the issues in scope with their matched assignee
     * and its current Start/End Time (Dev). devEnd is the End field as written (V299 deadline_at); a row written
     * before V299 falls back to ends_at when that came from the field.
     */
    public Future<JsonArray> issues()
    {
        return queryList("""
                SELECT i.id::text AS id, i.key, i.issue_type AS "issueType", i.assignee_id::text AS "assigneeId",
                       iv.starts_at AS "devStart",
                       coalesce(iv.deadline_at, CASE WHEN iv.end_source = 'field' THEN iv.ends_at END) AS "devEnd"
                FROM issues_with_assignee i
                LEFT JOIN issue_work_intervals iv ON iv.issue_id = i.id AND iv.kind = 'dev'
                WHERE i.id IN (""" + SCOPE + """
                )
                ORDER BY i.key, i.id
                """, Tuple.of(JIRA));
    }

    /**
     * {@code [{id, issueId, externalId, occurredAt, kind, field, fieldId, fromValue, toValue, actorAccountId,
     * fromPerson, toPerson}]}: the changelog of the issues in scope, of the kinds detection reads.
     */
    public Future<JsonArray> events()
    {
        return queryList("""
                SELECT v.id::text AS id, v.issue_id::text AS "issueId", v.external_id AS "externalId",
                       v.occurred_at AS "occurredAt", v.kind, v.field, e.field_id AS "fieldId",
                       v.from_value AS "fromValue", v.to_value AS "toValue", v.actor_account_id AS "actorAccountId",
                       v.from_person AS "fromPerson", v.to_person AS "toPerson"
                FROM issue_events_with_actor v
                JOIN issue_events e ON e.id = v.id
                WHERE v.issue_id IN (""" + SCOPE + """
                ) AND v.kind IN ('transition', 'field_change', 'comment', 'assignee_change')
                ORDER BY v.occurred_at, v.external_id
                """, Tuple.of(JIRA));
    }

    /** {@code [{id, joinedOn}]}: the people with a linked Jira account that is not a bot. */
    public Future<JsonArray> people()
    {
        return queryList("""
                SELECT p.id::text AS id, p.joined_on AS "joinedOn"
                FROM people p
                WHERE EXISTS (SELECT 1 FROM external_accounts a
                              WHERE a.person_id = p.id AND a.tool = $1 AND NOT a.is_bot)
                ORDER BY p.id
                """, Tuple.of(JIRA));
    }

    // ------------------------------------------------------------------ section, drawer and review reads

    /** One violation by id, hidden rows included; null when there is none. */
    public Future<JsonObject> violation(UUID id)
    {
        return queryOne(VIOLATION + "WHERE v.id = $1", Tuple.of(id));
    }

    /** The detected violations of an issue, newest first (the issue drawer). */
    public Future<JsonArray> issueViolations(UUID issueId)
    {
        return queryList(VIOLATION + "WHERE v.issue_id = $1 AND v.detected ORDER BY v.occurred_at DESC, v.id",
                Tuple.of(issueId));
    }

    /**
     * The detected End date pushed violations of the given issues (the workload breakdowns, {@link PushLinks}):
     * {@code [{id, issueId, personId, personUserId, occurredAt, detail, ignoredReason, reviewStatus, version}]}.
     */
    public Future<JsonArray> pushViolations(UUID[] issueIds)
    {
        return queryList("""
                SELECT v.id::text AS id, v.issue_id::text AS "issueId", v.person_id::text AS "personId",
                       p.user_id::text AS "personUserId", v.occurred_at AS "occurredAt", v.detail,
                       v.ignored_reason AS "ignoredReason", v.review_status AS "reviewStatus", v.version
                FROM jira_violations v
                JOIN people p ON p.id = v.person_id
                WHERE v.rule = $1 AND v.detected AND v.issue_id = ANY($2)
                ORDER BY v.issue_id, v.occurred_at, v.id
                """, Tuple.of(com.pulse.calc.work.JiraHygiene.END_PUSH, (Object) issueIds));
    }

    /**
     * {@code {originalDevEnd, currentDevEnd, pushCount, daysPushed, latePushCount, silentPushCount, ignoredPushCount,
     * lastPushAt}}: the stored summary of an issue; null when it has none.
     */
    public Future<JsonObject> slippage(UUID issueId)
    {
        return queryOne("""
                SELECT original_dev_end AS "originalDevEnd", current_dev_end AS "currentDevEnd", push_count AS "pushCount",
                       days_pushed AS "daysPushed", late_push_count AS "latePushCount",
                       silent_push_count AS "silentPushCount", ignored_push_count AS "ignoredPushCount",
                       last_push_at AS "lastPushAt"
                FROM issue_slippage WHERE issue_id = $1""", Tuple.of(issueId));
    }

    /**
     * The changelog detection needs to mark one issue's pushes: the issue's own events, plus every status or field
     * change that the same actors made on other issues in scope within {@code burstSeconds} of one of theirs on this
     * issue. A burst window holding a change at {@code t} lies inside {@code [t - burstSeconds, t + burstSeconds]},
     * so this marks bursts exactly as the full pass does. Same keys as {@link #events()}.
     */
    public Future<JsonArray> pushContext(UUID issueId, long burstSeconds)
    {
        return queryList("""
                WITH mine AS (
                    SELECT occurred_at, actor_account_id FROM issue_events_with_actor
                    WHERE issue_id = $2 AND kind IN ('transition', 'field_change') AND actor_account_id IS NOT NULL
                )
                SELECT v.id::text AS id, v.issue_id::text AS "issueId", v.external_id AS "externalId",
                       v.occurred_at AS "occurredAt", v.kind, v.field, e.field_id AS "fieldId",
                       v.from_value AS "fromValue", v.to_value AS "toValue", v.actor_account_id AS "actorAccountId",
                       v.from_person AS "fromPerson", v.to_person AS "toPerson"
                FROM issue_events_with_actor v
                JOIN issue_events e ON e.id = v.id
                WHERE (v.issue_id = $2 AND v.kind IN ('transition', 'field_change', 'comment', 'assignee_change'))
                   OR (v.issue_id <> $2 AND v.kind IN ('transition', 'field_change')
                       AND v.issue_id IN (""" + SCOPE + """
                       )
                       AND EXISTS (SELECT 1 FROM mine m WHERE m.actor_account_id = v.actor_account_id
                                   AND v.occurred_at BETWEEN m.occurred_at - make_interval(secs => $3)
                                                         AND m.occurred_at + make_interval(secs => $3)))
                ORDER BY v.occurred_at, v.external_id
                """, Tuple.of(JIRA, issueId, (double) burstSeconds));
    }

    /** As {@link #issues()}, for the given issue ids, in scope or not. */
    public Future<JsonArray> issuesByIds(UUID[] ids)
    {
        return queryList("""
                SELECT i.id::text AS id, i.key, i.issue_type AS "issueType", i.assignee_id::text AS "assigneeId",
                       iv.starts_at AS "devStart",
                       coalesce(iv.deadline_at, CASE WHEN iv.end_source = 'field' THEN iv.ends_at END) AS "devEnd"
                FROM issues_with_assignee i
                LEFT JOIN issue_work_intervals iv ON iv.issue_id = i.id AND iv.kind = 'dev'
                WHERE i.id = ANY($1)
                ORDER BY i.key, i.id
                """, Tuple.of(ids));
    }

    // ------------------------------------------------------------------ review

    /**
     * Writes a review under the optimistic {@code version}; fails with 409 {@code version_conflict} on a stale one.
     * Resolves to the updated row (snake case, {@code RETURNING *}).
     */
    public Future<JsonObject> review(UUID id, int version, String status, String note, UUID reviewer)
    {
        return updateVersioned("jira_violations", "review_status = $1, review_note = $2, reviewed_by = $3, reviewed_at = now()",
                Tuple.of(status, note, reviewer), id, version);
    }

    /** {@code [{date, name, location}]}: every holiday, for the working-day calendars. */
    public Future<JsonArray> holidays()
    {
        return queryList("SELECT holiday_on AS date, name, location FROM holidays ORDER BY holiday_on", Tuple.tuple());
    }

    // ------------------------------------------------------------------ writes (one transaction, HygieneRefresh)

    /**
     * Inserts or updates the slippage rows of {@code rows} (the {@code slippage} of a detection). A row whose
     * values are unchanged is not written. Resolves to the rows written.
     */
    public Future<Integer> upsertSlippage(JsonArray rows)
    {
        if (rows.isEmpty())
        {
            return Future.succeededFuture(0);
        }

        return execute("""
                INSERT INTO issue_slippage AS s (issue_id, original_dev_end, current_dev_end, push_count, days_pushed,
                                                 late_push_count, silent_push_count, ignored_push_count, last_push_at)
                SELECT x."issueId", x."originalDevEnd", x."currentDevEnd", x."pushCount", x."daysPushed",
                       x."latePushCount", x."silentPushCount", x."ignoredPushCount", x."lastPushAt"
                FROM jsonb_to_recordset($1::jsonb) AS x("issueId" uuid, "originalDevEnd" timestamptz,
                     "currentDevEnd" timestamptz, "pushCount" integer, "daysPushed" integer, "latePushCount" integer,
                     "silentPushCount" integer, "ignoredPushCount" integer, "lastPushAt" timestamptz)
                ON CONFLICT (issue_id) DO UPDATE SET
                    original_dev_end = EXCLUDED.original_dev_end,
                    current_dev_end = EXCLUDED.current_dev_end,
                    push_count = EXCLUDED.push_count,
                    days_pushed = EXCLUDED.days_pushed,
                    late_push_count = EXCLUDED.late_push_count,
                    silent_push_count = EXCLUDED.silent_push_count,
                    ignored_push_count = EXCLUDED.ignored_push_count,
                    last_push_at = EXCLUDED.last_push_at,
                    refreshed_at = now()
                WHERE (s.original_dev_end, s.current_dev_end, s.push_count, s.days_pushed, s.late_push_count,
                       s.silent_push_count, s.ignored_push_count, s.last_push_at)
                      IS DISTINCT FROM
                      (EXCLUDED.original_dev_end, EXCLUDED.current_dev_end, EXCLUDED.push_count, EXCLUDED.days_pushed,
                       EXCLUDED.late_push_count, EXCLUDED.silent_push_count, EXCLUDED.ignored_push_count,
                       EXCLUDED.last_push_at)
                """, Tuple.of(rows));
    }

    /** Deletes the slippage of every issue not in {@code issueIds}. Resolves to the rows deleted. */
    public Future<Integer> deleteSlippageExcept(UUID[] issueIds)
    {
        return execute("DELETE FROM issue_slippage WHERE NOT (issue_id = ANY($1))", Tuple.of((Object) issueIds));
    }

    /**
     * Inserts or updates the violation rows of {@code rows} (the {@code violations} of a detection, unique by
     * occurrence key) by occurrence key. The review columns and the version are never written, so a re-detection
     * keeps the review; a row hidden earlier is detected again. A row whose values are unchanged is not written.
     * Resolves to the rows written.
     */
    public Future<Integer> upsertViolations(JsonArray rows)
    {
        if (rows.isEmpty())
        {
            return Future.succeededFuture(0);
        }

        return execute("""
                INSERT INTO jira_violations AS v (rule, occurrence_key, issue_id, person_id, actor_account_id,
                                                  occurred_at, day, detail, ignored_reason)
                SELECT x.rule, x."occurrenceKey", x."issueId", x."personId", x."actorAccountId", x."occurredAt",
                       x.day, coalesce(x.detail, '{}'::jsonb), x."ignoredReason"
                FROM jsonb_to_recordset($1::jsonb) AS x(rule text, "occurrenceKey" text, "issueId" uuid,
                     "personId" uuid, "actorAccountId" text, "occurredAt" timestamptz, day date, detail jsonb,
                     "ignoredReason" text)
                ON CONFLICT (occurrence_key) DO UPDATE SET
                    rule = EXCLUDED.rule,
                    issue_id = EXCLUDED.issue_id,
                    person_id = EXCLUDED.person_id,
                    actor_account_id = EXCLUDED.actor_account_id,
                    occurred_at = EXCLUDED.occurred_at,
                    day = EXCLUDED.day,
                    detail = EXCLUDED.detail,
                    ignored_reason = EXCLUDED.ignored_reason,
                    detected = true,
                    refreshed_at = now()
                WHERE (v.rule, v.issue_id, v.person_id, v.actor_account_id, v.occurred_at, v.day, v.detail,
                       v.ignored_reason, v.detected)
                      IS DISTINCT FROM
                      (EXCLUDED.rule, EXCLUDED.issue_id, EXCLUDED.person_id, EXCLUDED.actor_account_id,
                       EXCLUDED.occurred_at, EXCLUDED.day, EXCLUDED.detail, EXCLUDED.ignored_reason, true)
                """, Tuple.of(rows));
    }

    /** Deletes the open rows whose occurrence key is not in {@code keys}. Resolves to the rows deleted. */
    public Future<Integer> deleteOpenExcept(String[] keys)
    {
        return execute("DELETE FROM jira_violations WHERE review_status = 'open' AND NOT (occurrence_key = ANY($1))",
                Tuple.of((Object) keys));
    }

    /**
     * Hides the reviewed rows whose occurrence key is not in {@code keys}: {@code detected = false}, review kept.
     * Resolves to the rows hidden by this call.
     */
    public Future<Integer> hideReviewedExcept(String[] keys)
    {
        return execute("""
                UPDATE jira_violations SET detected = false, refreshed_at = now()
                WHERE review_status <> 'open' AND detected AND NOT (occurrence_key = ANY($1))
                """, Tuple.of((Object) keys));
    }

    /** {@code {slippage, violations, hidden}}: the row counts of both tables, for the job's counts and tests. */
    public Future<JsonObject> totals()
    {
        return queryOne("""
                SELECT (SELECT count(*) FROM issue_slippage) AS slippage,
                       (SELECT count(*) FROM jira_violations WHERE detected) AS violations,
                       (SELECT count(*) FROM jira_violations WHERE NOT detected) AS hidden
                """, Tuple.tuple());
    }
}
