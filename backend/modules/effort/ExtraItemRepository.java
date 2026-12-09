package com.pulse.modules.effort;

import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.policy.Scope;
import com.pulse.platform.policy.ScopedRepository;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Reads of extra-mile items (task 7.3): unplanned and extra work detected for a person, awaiting a
 * manager or decided. Every read takes a {@link Scope} ({@code person} domain); confirm and reject
 * (task 11.2) lock the visible row and update it with its version.
 */
public class ExtraItemRepository extends ScopedRepository
{

    private static final String ITEM = """
            SELECT x.id, x.detection_key AS "detectionKey", x.person_id AS "personId", x.kind, x.signal, x.ref, x.title,
                   x.requested_by AS "requestedBy", x.detection_note AS "detectionNote",
                   x.evidence_source AS "evidenceSource", x.occurred_on AS "occurredOn", x.hours,
                   x.is_done AS "isDone", x.values_credited AS "valuesCredited", x.state,
                   x.decided_by AS "decidedBy", x.decided_at AS "decidedAt", x.version
            FROM extra_items x
            """;

    public ExtraItemRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * A person's items that happened between two dates (inclusive), newest first.
     */
    public Future<JsonArray> forPerson(Scope scope, UUID personId, LocalDate from, LocalDate to)
    {
        return scopedList(scope, "x.person_id", ITEM
                        + " WHERE x.person_id = $1 AND x.occurred_on BETWEEN $2 AND $3 AND {scope}"
                        + " ORDER BY x.occurred_on DESC, x.id",
                Tuple.of(personId, from, to));
    }

    /**
     * One item (the evidence modal), or {@code null} when it does not exist or is not visible.
     */
    public Future<JsonObject> byId(Scope scope, UUID id)
    {
        return scopedOne(scope, "x.person_id", ITEM + " WHERE x.id = $1 AND {scope}", Tuple.of(id));
    }

    /**
     * One visible item, locked until the transaction ends, or {@code null}.
     */
    public Future<JsonObject> lockVisible(Scope scope, UUID id)
    {
        return scopedOne(scope, "x.person_id", ITEM + " WHERE x.id = $1 AND {scope} FOR UPDATE OF x", Tuple.of(id));
    }

    /**
     * The ids of the people with a linked tool account (any tool, bots left out), for the detection job.
     */
    public Future<JsonArray> linkedPeople()
    {
        return queryList("""
                SELECT p.id::text AS id
                FROM people p
                WHERE EXISTS (SELECT 1 FROM external_accounts a WHERE a.person_id = p.id AND NOT a.is_bot)
                ORDER BY p.id""", Tuple.tuple());
    }

    /**
     * Saves one detected item ({@code work.extraDetected} with its {@code personId}) as a pending item awaiting a
     * manager (change culture-data-coverage, design decision 3). A detection key already saved keeps its row: only
     * a pending item gets its done flag refreshed, and a confirmed or rejected item is never touched. A Risk Appetite
     * candidate (kind {@code risk}) carries its {@code signal} (change risk-appetite-rm-confirmation). Resolves to
     * {@code "inserted"}, {@code "updated"} or {@code "unchanged"}.
     */
    public Future<String> saveDetected(JsonObject item)
    {
        JsonArray credited = item.getJsonArray("valuesCredited", new JsonArray());

        return queryOne("""
                INSERT INTO extra_items (detection_key, person_id, kind, ref, title, requested_by, detection_note,
                                         evidence_source, occurred_on, hours, is_done, values_credited, signal)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13)
                ON CONFLICT (detection_key) DO UPDATE
                    SET is_done = EXCLUDED.is_done, updated_at = now(), version = extra_items.version + 1
                    WHERE extra_items.state = 'pending' AND extra_items.is_done IS DISTINCT FROM EXCLUDED.is_done
                RETURNING (xmax = 0) AS inserted""",
                Tuple.of(item.getString("detectionKey"), UUID.fromString(item.getString("personId")), item.getString("kind"),
                                item.getString("ref"), item.getString("title"), item.getString("requestedBy"))
                        .addValue(item.getString("detectionNote"))
                        .addValue(item.getString("evidenceSource"))
                        .addValue(LocalDate.parse(item.getString("occurredOn")))
                        .addValue(new BigDecimal(String.valueOf(item.getValue("hours", 0))))
                        .addValue(item.getBoolean("isDone", false))
                        .addValue(credited.stream().map(String::valueOf).toArray(String[]::new))
                        .addValue(item.getString("signal")))
                .map(row -> row == null ? "unchanged" : row.getBoolean("inserted") ? "inserted" : "updated");
    }

    /**
     * Records a decision ({@code confirmed} or {@code rejected}) on the version the client saw; 409
     * {@code version_conflict} when the item changed since. Resolves to the item as {@link #byId} reads it.
     */
    public Future<JsonObject> decide(UUID id, String state, UUID decidedBy, int expectedVersion)
    {
        return updateVersioned("extra_items", "state = $1, decided_by = $2, decided_at = now()",
                Tuple.of(state, decidedBy), id, expectedVersion)
                .compose(row -> queryOne(ITEM + " WHERE x.id = $1", Tuple.of(id)));
    }
}
