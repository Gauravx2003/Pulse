package com.pulse.modules.roadmap;

import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.policy.Scope;
import com.pulse.platform.policy.ScopedRepository;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Milestones, the skills matrix and the promotion target of a road map (tasks 15.1 and 15.2, change
 * roadmap-milestone-completion). Every read and lock takes a {@link Scope} of the {@code person} domain,
 * so only the person, their manager and {@code all.view} reach a road map. Version-checked writes
 * resolve to {@code null} when the row changed since {@code expectedVersion}; the service turns that
 * into 409 {@code stale_version}.
 */
public class RoadmapRepository extends ScopedRepository
{

    /**
     * A milestone with its Done request ({@code doneRequest {byName, at, note}}), last send-back
     * ({@code sentBack {byName, at, reason}}) and completion, each null when absent.
     */
    private static final String MILESTONE = """
            SELECT m.id, m.person_id AS "personId", p.name AS "personName", m.sort_order AS "order", m.title,
                   m.when_label AS "when", m.stage, m.progress_pct AS progress, m.note, m.culture_value AS value,
                   m.linked_issues AS "linkedIssues", m.status, m.confirmed_at AS "confirmedAt",
                   CASE WHEN m.done_requested_at IS NULL THEN NULL
                        ELSE json_build_object('byName', ur.name, 'at', m.done_requested_at, 'note', m.done_request_note)
                   END AS "doneRequest",
                   CASE WHEN m.sent_back_at IS NULL THEN NULL
                        ELSE json_build_object('byName', us.name, 'at', m.sent_back_at, 'reason', m.sent_back_reason)
                   END AS "sentBack",
                   m.completed_at AS "completedAt", uc.name AS "completedByName", m.version
            FROM milestones m
            JOIN people p ON p.id = m.person_id
            LEFT JOIN users ur ON ur.id = m.done_requested_by
            LEFT JOIN users us ON us.id = m.sent_back_by
            LEFT JOIN users uc ON uc.id = m.completed_by
            """;

    private static final String TARGET_COLUMNS = """
            target_level AS level, target_title AS title, to_char(target_on, 'YYYY-MM') AS "on",
            cross_team_epic_key AS "epicKey", version""";

    private static final String SKILL = """
            SELECT s.id, s.person_id AS "personId", s.sort_order AS "order", s.skill, s.current_level AS current,
                   s.needed_level AS needed, s.rated_at AS "ratedAt", s.version
            FROM skills_matrix s
            """;

    public RoadmapRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * A person's milestones in timeline order.
     */
    public Future<JsonArray> milestones(Scope scope, UUID personId)
    {
        return scopedList(scope, "m.person_id", MILESTONE + " WHERE m.person_id = $1 AND {scope} ORDER BY m.sort_order, m.id",
                Tuple.of(personId));
    }

    /**
     * Proposed milestones of the people in scope, oldest first (for the manager's Action center).
     */
    public Future<JsonArray> proposed(Scope scope)
    {
        return scopedList(scope, "m.person_id", """
                SELECT m.id, m.person_id AS "personId", p.name AS "personName", m.title, m.when_label AS "when"
                FROM milestones m JOIN people p ON p.id = m.person_id
                WHERE m.status = 'proposed' AND {scope}
                ORDER BY m.created_at, m.id""", Tuple.tuple());
    }

    /**
     * Milestones of the people in scope with a pending Done request, oldest request first (for the
     * manager's Action center).
     */
    public Future<JsonArray> doneRequested(Scope scope)
    {
        return scopedList(scope, "m.person_id", """
                SELECT m.id, m.person_id AS "personId", p.name AS "personName", m.title, m.when_label AS "when",
                       m.done_requested_at AS "requestedAt"
                FROM milestones m JOIN people p ON p.id = m.person_id
                WHERE m.done_requested_at IS NOT NULL AND {scope}
                ORDER BY m.done_requested_at, m.id""", Tuple.tuple());
    }

    /**
     * Adds a milestone at the end of the timeline: Proposed, or Confirmed by {@code by} when
     * {@code confirmed} (a manager adds it, design decision 3).
     */
    public Future<JsonObject> propose(UUID personId, String title, String when, String value, UUID by, boolean confirmed)
    {
        return queryOne("""
                INSERT INTO milestones (person_id, sort_order, title, when_label, stage, note, culture_value, status, proposed_by,
                                        confirmed_by, confirmed_at)
                VALUES ($1, (SELECT coalesce(max(sort_order), 0) + 1 FROM milestones WHERE person_id = $1), $2, $3, 'next',
                        CASE WHEN $6 THEN 'Planned' ELSE 'Proposed' END, $4,
                        CASE WHEN $6 THEN 'confirmed' ELSE 'proposed' END, $5,
                        CASE WHEN $6 THEN $5::uuid END, CASE WHEN $6 THEN now() END)
                RETURNING id""", Tuple.of(personId, title, when, value, by, confirmed))
                .compose(row -> milestone(UUID.fromString(row.getString("id"))));
    }

    /**
     * One visible milestone, locked until the transaction ends, or {@code null}.
     */
    public Future<JsonObject> lockMilestone(Scope scope, UUID id)
    {
        return scopedOne(scope, "m.person_id", MILESTONE + " WHERE m.id = $1 AND {scope} FOR UPDATE OF m", Tuple.of(id));
    }

    /**
     * Confirms a milestone on the version the manager saw.
     */
    public Future<JsonObject> confirm(UUID id, UUID by, int expectedVersion)
    {
        return updateVersioned("milestones",
                "status = 'confirmed', confirmed_by = $1, confirmed_at = now(), note = CASE WHEN note = 'Proposed' THEN 'Planned' ELSE note END",
                Tuple.of(by), id, expectedVersion)
                .compose(row -> milestone(id));
    }

    /**
     * Sets the stage ({@code now}/{@code next}), progress and status note; a null argument keeps the
     * current value. Resolves to the milestone, or null on a version mismatch.
     */
    public Future<JsonObject> update(UUID id, String stage, Integer progressPct, String note, int expectedVersion)
    {
        return versioned(id, """
                stage = coalesce($1::text, stage), progress_pct = coalesce($2::int, progress_pct),
                note = coalesce($3::text, note)""",
                Tuple.tuple().addValue(stage).addValue(progressPct).addValue(note), expectedVersion);
    }

    /**
     * The person asks to mark the milestone Done; clears an earlier send-back. Resolves to the
     * milestone, or null on a version mismatch.
     */
    public Future<JsonObject> requestDone(UUID id, UUID by, String note, int expectedVersion)
    {
        return versioned(id, """
                done_requested_by = $1, done_requested_at = now(), done_request_note = $2::text,
                sent_back_by = NULL, sent_back_at = NULL, sent_back_reason = NULL""",
                Tuple.tuple().addValue(by).addValue(note), expectedVersion);
    }

    /**
     * The manager marks the milestone Done at 100%, with or without a pending request, which it clears.
     * Resolves to the milestone, or null on a version mismatch.
     */
    public Future<JsonObject> complete(UUID id, UUID by, int expectedVersion)
    {
        return versioned(id, """
                stage = 'done', progress_pct = 100, completed_by = $1, completed_at = now(),
                done_requested_by = NULL, done_requested_at = NULL, done_request_note = NULL,
                sent_back_by = NULL, sent_back_at = NULL, sent_back_reason = NULL""",
                Tuple.of(by), expectedVersion);
    }

    /**
     * The manager sends a pending Done request back with a reason; the stage is unchanged. Resolves to
     * the milestone, or null on a version mismatch.
     */
    public Future<JsonObject> sendBack(UUID id, UUID by, String reason, int expectedVersion)
    {
        return versioned(id, """
                done_requested_by = NULL, done_requested_at = NULL, done_request_note = NULL,
                sent_back_by = $1, sent_back_at = now(), sent_back_reason = $2""",
                Tuple.of(by, reason), expectedVersion);
    }

    /**
     * A person's skills matrix in order.
     */
    public Future<JsonArray> skills(Scope scope, UUID personId)
    {
        return scopedList(scope, "s.person_id", SKILL + " WHERE s.person_id = $1 AND {scope} ORDER BY s.sort_order, s.id",
                Tuple.of(personId));
    }

    /**
     * Rates a skill: updates the person's skill of that name (any case) or adds it at the end.
     */
    public Future<JsonObject> rate(UUID personId, String skill, int current, int needed, UUID by)
    {
        return queryOne("""
                INSERT INTO skills_matrix (person_id, sort_order, skill, current_level, needed_level, rated_by)
                VALUES ($1, (SELECT coalesce(max(sort_order), 0) + 1 FROM skills_matrix WHERE person_id = $1), $2, $3, $4, $5)
                ON CONFLICT (person_id, lower(skill)) DO UPDATE SET current_level = $3, needed_level = $4, rated_by = $5,
                    rated_at = now(), updated_at = now(), version = skills_matrix.version + 1
                RETURNING id""", Tuple.of(personId, skill, current, needed, by))
                .compose(row -> queryOne(SKILL + " WHERE s.id = $1", Tuple.of(UUID.fromString(row.getString("id")))));
    }

    /**
     * Removes one of the person's skills; resolves to the number of rows removed.
     */
    public Future<Integer> removeSkill(UUID personId, UUID skillId)
    {
        return execute("DELETE FROM skills_matrix WHERE id = $1 AND person_id = $2", Tuple.of(skillId, personId));
    }

    /**
     * The person's promotion target {@code {level, title, on: YYYY-MM, epicKey, version}}, or null.
     */
    public Future<JsonObject> target(Scope scope, UUID personId)
    {
        return scopedOne(scope, "t.person_id", "SELECT " + TARGET_COLUMNS + " FROM promotion_targets t WHERE t.person_id = $1 AND {scope}",
                Tuple.of(personId));
    }

    /**
     * Sets the person's promotion target ({@code on} is the first day of the target month). Inserts when
     * the person has none; otherwise updates only when the stored version is {@code expectedVersion}
     * (null never matches). Resolves to the target as {@link #target} returns it, or null on a version
     * mismatch.
     */
    public Future<JsonObject> setTarget(UUID personId, String level, String title, LocalDate on, String epicKey, UUID by,
                                        Integer expectedVersion)
    {
        return queryOne("""
                INSERT INTO promotion_targets (person_id, target_level, target_title, target_on, cross_team_epic_key, set_by)
                VALUES ($1, $2, $3, $4, $5::text, $6)
                ON CONFLICT (person_id) DO UPDATE SET target_level = EXCLUDED.target_level, target_title = EXCLUDED.target_title,
                    target_on = EXCLUDED.target_on, cross_team_epic_key = EXCLUDED.cross_team_epic_key, set_by = EXCLUDED.set_by,
                    updated_at = now(), version = promotion_targets.version + 1
                WHERE promotion_targets.version = $7::int
                RETURNING
                """ + TARGET_COLUMNS,
                Tuple.tuple().addValue(personId).addValue(level).addValue(title).addValue(on).addValue(epicKey).addValue(by)
                        .addValue(expectedVersion));
    }

    /**
     * Removes the person's promotion target; resolves to the number of rows removed.
     */
    public Future<Integer> clearTarget(UUID personId)
    {
        return execute("DELETE FROM promotion_targets WHERE person_id = $1", Tuple.of(personId));
    }

    /**
     * The person's own user id, or null when they have no account.
     */
    public Future<String> userOf(UUID personId)
    {
        return queryOne("SELECT user_id AS \"userId\" FROM people WHERE id = $1", Tuple.of(personId))
                .map(row -> row == null ? null : row.getString("userId"));
    }

    /**
     * The user id of the person's current direct manager (the open reporting line), or null.
     */
    public Future<String> managerOf(UUID personId)
    {
        return queryOne("""
                SELECT rl.manager_id AS "managerUserId"
                FROM people p JOIN reporting_lines rl ON rl.user_id = p.user_id AND rl.valid_to IS NULL
                WHERE p.id = $1 LIMIT 1""", Tuple.of(personId))
                .map(row -> row == null ? null : row.getString("managerUserId"));
    }

    private Future<JsonObject> milestone(UUID id)
    {
        return queryOne(MILESTONE + " WHERE m.id = $1", Tuple.of(id));
    }

    /**
     * {@code UPDATE milestones SET <set>} on {@code expectedVersion}; {@code set} uses {@code $1..$n} for
     * {@code params}. Resolves to the milestone, or null when the version (or the id) did not match.
     */
    private Future<JsonObject> versioned(UUID id, String set, Tuple params, int expectedVersion)
    {
        int size = params.size();

        params.addValue(id).addValue(expectedVersion);

        return queryOne("UPDATE milestones SET " + set + ", version = version + 1, updated_at = now() WHERE id = $" + (size + 1)
                + " AND version = $" + (size + 2) + " RETURNING id", params)
                .compose(row -> row == null ? Future.succeededFuture(null) : milestone(id));
    }
}
