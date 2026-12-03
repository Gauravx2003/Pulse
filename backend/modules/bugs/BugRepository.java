package com.pulse.modules.bugs;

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
 * Bugs and support tickets (tasks 7.3 and 12.1, change bugs-support-live-redesign), read through
 * {@code bugs_current} and {@code support_tickets_current}: the synced rows with Pulse's own decisions applied.
 * Bugs are counted and scoped by assignee and fixer, never by who wrote the code. An open bug nobody is assigned
 * to (in Pulse or in the tool) and the unassigned ticket queue are nobody's personal data, so they take no
 * scope; every personal read takes a {@link Scope} ({@code person} domain). The synced tables are written only
 * by {@code IngestService} (task 5.4); Pulse's decisions go to {@code bug_work} and {@code ticket_work}.
 */
public class BugRepository extends ScopedRepository
{

    private static final String BUG = """
            SELECT b.id, b.key, b.title, b.severity, b.status, b.environment, b.found_by AS "foundBy",
                   b.assignee_id AS "assigneeId", b.fixed_by_id AS "fixedById", b.proactive, b.fixed,
                   b.self_picked AS "selfPicked", b.reopen_count AS "reopenCount",
                   b.reported_on AS "reportedOn", b.resolved_on AS "resolvedOn",
                   (SELECT a.name FROM people a WHERE a.id = b.assignee_id) AS "assigneeName", b.source,
                   b.assigned, b.html_url AS "htmlUrl"
            FROM bugs_current b
            """;

    private static final String OPEN = " b.status <> 'Resolved'";

    private static final String TICKET = """
            SELECT t.id, t.key, t.title, t.customer, t.priority, t.person_id AS "personId",
                   t.how_taken AS "howTaken", t.hours, t.status, t.opened_on AS "openedOn",
                   t.resolved_on AS "resolvedOn", t.csat, t.resolution_note AS "resolutionNote", t.source,
                   t.html_url AS "htmlUrl", t.assigned,
                   (SELECT i.status_name FROM issues i WHERE i.source = t.source AND i.external_id = t.external_id
                      AND i.issue_type = 'Support' LIMIT 1) AS "statusName",
                   (t.status <> 'Resolved' AND coalesce((SELECT i.waiting FROM issues i WHERE i.source = t.source
                      AND i.external_id = t.external_id AND i.issue_type = 'Support' LIMIT 1), false)) AS waiting
            FROM support_tickets_current t
            """;

    public BugRepository(SqlExecutor sql)
    {
        super(sql);
    }

    // ------------------------------------------------------------------ bugs

    /**
     * Open bugs assigned to a person, High first, then oldest first.
     */
    public Future<JsonArray> openAssignedTo(Scope scope, UUID personId)
    {
        return scopedList(scope, "b.assignee_id", BUG + " WHERE b.assignee_id = $1 AND" + OPEN
                + " AND {scope} ORDER BY (b.severity = 'High') DESC, b.reported_on, b.key", Tuple.of(personId));
    }

    /**
     * Bugs the person fixed, resolved from {@code from} to {@code to}: newest first. A bug closed without a fix
     * (Duplicate, Aborted, ...) has no fixer and is never listed.
     */
    public Future<JsonArray> resolvedBy(Scope scope, UUID personId, LocalDate from, LocalDate to)
    {
        return scopedList(scope, "b.fixed_by_id", BUG + " WHERE b.fixed_by_id = $1 AND b.fixed AND b.status = 'Resolved'"
                + " AND b.resolved_on BETWEEN $2 AND $3 AND {scope} ORDER BY b.resolved_on DESC, b.key",
                Tuple.of(personId, from, to));
    }

    /**
     * Open bugs assigned to any of these people that the scope sees, oldest first.
     */
    public Future<JsonArray> openAssignedToAny(Scope scope, UUID[] people)
    {
        return scopedList(scope, "b.assignee_id", BUG + " WHERE b.assignee_id = ANY($1) AND" + OPEN
                + " AND {scope} ORDER BY b.reported_on, b.key", Tuple.of(people));
    }

    /**
     * Open bugs nobody is assigned to, in Pulse or in the tool: anyone may pick them up. High first, then oldest.
     */
    public Future<JsonArray> unassignedOpen()
    {
        return queryList(BUG + " WHERE NOT b.assigned AND" + OPEN + " ORDER BY (b.severity = 'High') DESC, b.reported_on, b.key",
                Tuple.tuple());
    }

    /**
     * One bug by key, visible to whoever may see its assignee or its fixer.
     */
    public Future<JsonObject> byKey(Scope scope, String key)
    {
        return scopedOne(scope, "b.assignee_id", "b.fixed_by_id",
                BUG + " WHERE b.key = $1 AND {scope} ORDER BY b.reported_on DESC, b.id LIMIT 1", Tuple.of(key));
    }

    /**
     * One bug by key with no visibility filter, locked until the transaction ends: for Pick up, which decides
     * access itself (an unassigned bug is nobody's data). {@code null} when there is none.
     */
    public Future<JsonObject> lockByKey(String key)
    {
        return queryOne("SELECT id FROM bugs WHERE key = $1 ORDER BY reported_on DESC, id LIMIT 1 FOR UPDATE", Tuple.of(key))
                .compose(row -> row == null ? Future.succeededFuture(null)
                        : queryOne(BUG + " WHERE b.id = $1", Tuple.of(UUID.fromString(row.getString("id")))));
    }

    /**
     * Records who is fixing a bug ({@code proactive} for a pick-up) or that it was resolved today.
     */
    public Future<Void> saveWork(UUID bugId, UUID assigneeId, boolean proactive, String status, LocalDate resolvedOn, UUID by)
    {
        return execute("""
                INSERT INTO bug_work (bug_id, assignee_id, proactive, status, resolved_on, updated_by)
                VALUES ($1, $2, $3, $4, $5, $6)
                ON CONFLICT (bug_id) DO UPDATE SET assignee_id = $2, proactive = $3, status = $4, resolved_on = $5,
                    updated_by = $6, updated_at = now(), version = bug_work.version + 1""",
                Tuple.of(bugId, assigneeId, proactive, status, resolvedOn, by)).mapEmpty();
    }

    /**
     * The people on the Team tab: those in scope, without the viewer, by name.
     */
    public Future<JsonArray> teamMembers(Scope scope, UUID viewer)
    {
        return scopedList(scope, "p.id", """
                SELECT p.id, p.name FROM people p
                WHERE p.user_id IS DISTINCT FROM $1 AND {scope}
                ORDER BY p.name, p.id""", Tuple.of(viewer));
    }

    // ------------------------------------------------------------------ support tickets

    /**
     * Open tickets nobody has, in Pulse or in the tool ("Support queue"): not personal data, so no scope.
     */
    public Future<JsonArray> ticketQueue()
    {
        return queryList(TICKET + " WHERE NOT t.assigned AND t.status = 'Open' ORDER BY t.opened_on, t.key",
                Tuple.tuple());
    }

    /**
     * One ticket by key, locked until the transaction ends; {@code null} when there is none.
     */
    public Future<JsonObject> lockTicket(String key)
    {
        return queryOne("SELECT id FROM support_tickets WHERE key = $1 ORDER BY opened_on DESC, id LIMIT 1 FOR UPDATE", Tuple.of(key))
                .compose(row -> row == null ? Future.succeededFuture(null)
                        : queryOne(TICKET + " WHERE t.id = $1", Tuple.of(UUID.fromString(row.getString("id")))));
    }

    /**
     * Takes a ticket ({@code Open}) or resolves it with hours and a note.
     */
    public Future<Void> saveTicket(UUID ticketId, UUID personId, String howTaken, String status, BigDecimal hours, String note,
                                   LocalDate resolvedOn, UUID by)
    {
        return execute("""
                INSERT INTO ticket_work (ticket_id, person_id, how_taken, status, hours, resolution_note, resolved_on, updated_by)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
                ON CONFLICT (ticket_id) DO UPDATE SET person_id = $2, how_taken = $3, status = $4, hours = $5,
                    resolution_note = $6, resolved_on = $7, updated_by = $8, updated_at = now(),
                    version = ticket_work.version + 1""",
                Tuple.of(ticketId, personId, howTaken, status, hours, note).addValue(resolvedOn).addValue(by)).mapEmpty();
    }

    // ------------------------------------------------------------------ extra-mile items

    /**
     * Adds a pending extra-mile item awaiting a manager (task 12.1: a resolved pick-up or ticket); a second
     * add of the same detection key is ignored. Resolves to whether one was added.
     */
    public Future<Boolean> addPendingItem(JsonObject item)
    {
        return queryOne("""
                INSERT INTO extra_items (detection_key, person_id, kind, ref, title, requested_by, detection_note,
                                         evidence_source, occurred_on, hours, is_done, values_credited)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, true, $11)
                ON CONFLICT (detection_key) DO NOTHING
                RETURNING id""",
                Tuple.of(item.getString("detectionKey"), UUID.fromString(item.getString("personId")), item.getString("kind"),
                                item.getString("ref"), item.getString("title"), item.getString("requestedBy"))
                        .addValue(item.getString("detectionNote"))
                        .addValue(item.getString("evidenceSource"))
                        .addValue(LocalDate.parse(item.getString("occurredOn")))
                        .addValue(new BigDecimal(String.valueOf(item.getValue("hours", 0))))
                        .addValue(item.getJsonArray("values").stream().map(String::valueOf).toArray(String[]::new)))
                .map(row -> row != null);
    }
}
