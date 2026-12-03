package com.pulse.modules.work;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.UUID;

/**
 * The {@code sprints} rows and the active sprint set in Pulse (work migration V301, {@link ActiveSprintService}). Only
 * dates Pulse wrote are ever changed here: a sprint whose dates came from Jira keeps them.
 */
public class SprintRepository extends BaseRepository
{

    public SprintRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * Every sprint, newest first: {@code key, number, name, state, startsOn, endsOn} (the last working day),
     * {@code manual, manualStartsOn, manualEndsOn} and, once someone set or cleared the override, {@code updatedBy}
     * (the user's name) and {@code updatedAt}.
     */
    public Future<JsonArray> all()
    {
        return queryList("""
                SELECT s.key, s.number, s.name, s.state, s.starts_on::text AS "startsOn", s.work_ends_on::text AS "endsOn",
                       s.is_manual_active AS manual, s.manual_start_date::text AS "manualStartsOn",
                       s.manual_end_date::text AS "manualEndsOn", u.name AS "updatedBy",
                       s.manual_updated_at AS "updatedAt"
                FROM sprints s LEFT JOIN users u ON u.id = s.updated_by
                ORDER BY s.number DESC""", Tuple.tuple());
    }

    /** {@code {key}} of the sprint, locked until the transaction ends; null when there is none. */
    public Future<JsonObject> lock(String key)
    {
        return queryOne("SELECT key FROM sprints WHERE key = $1 FOR UPDATE", Tuple.of(key));
    }

    /** {@code {key}} of the sprint set active in Pulse, locked until the transaction ends; null when there is none. */
    public Future<JsonObject> lockManual()
    {
        return queryOne("SELECT key FROM sprints WHERE is_manual_active FOR UPDATE", Tuple.tuple());
    }

    /**
     * Clears the flag of the sprint set active in Pulse, other than {@code keep} (null: any). When Pulse wrote its dates
     * (they are still its manual window) they end the day before {@code next}; a window that starts on or after
     * {@code next} was never worked, so its dates go back to none.
     */
    public Future<Integer> release(UUID actor, LocalDate next, String keep)
    {
        return execute("""
                        UPDATE sprints SET
                               starts_on = CASE WHEN starts_on < $1 THEN starts_on END,
                               work_ends_on = CASE WHEN starts_on < $1 THEN least(work_ends_on, $1::date - 1) END,
                               ends_on = CASE WHEN starts_on < $1 THEN least(ends_on, $1::date - 1) END
                        WHERE is_manual_active AND key IS DISTINCT FROM $2 AND starts_on = manual_start_date
                          AND work_ends_on = manual_end_date""", Tuple.of(next, keep))
                .compose(done -> execute("""
                        UPDATE sprints SET is_manual_active = false, updated_by = $1, manual_updated_at = now(), updated_at = now(), version = version + 1
                        WHERE is_manual_active AND key IS DISTINCT FROM $2""", Tuple.of(actor, keep)));
    }

    /**
     * Marks the sprint active in Pulse from {@code start} to {@code end}, its last working day: the window becomes its
     * dates, {@code ends_on} the Sunday on or after the end.
     */
    public Future<Integer> activate(String key, LocalDate start, LocalDate end, UUID actor)
    {
        return execute("""
                UPDATE sprints SET is_manual_active = true, manual_start_date = $2, manual_end_date = $3,
                       starts_on = $2, work_ends_on = $3, ends_on = $4,
                       updated_by = $5, manual_updated_at = now(), updated_at = now(), version = version + 1
                WHERE key = $1""", Tuple.of(key, start, end, end.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)), actor));
    }
}
