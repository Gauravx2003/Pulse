package com.pulse.platform.db;

import com.pulse.modules.work.WorkModule;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V392 (change bugs-support-live-redesign, tasks 1.1 and 1.2): the new bug and support columns and views, applied on a
 * Phase 1 database and on one that already has V390/V391, and the back-fill of {@code bugs} and {@code support_tickets}
 * from synced Jira issues and their changelog, then V393 and V394: a ticket its assignee created for themselves is plain
 * "Assigned" (never "Assigned by" themselves) until the next Jira read gives its Reporter. Fixtures are anonymized:
 * Person A to D, issues PROJ-n.
 */
class BugsSupportMigrationTest
{

    private static final int V392 = 392;

    private static final int V393 = 393;

    private static final int V394 = 394;

    private static final int V395 = 395;

    private static final int V396 = 396;

    private static final int V397 = 397;

    private static final int V398 = 398;

    private static final int V399 = 399;

    private TestDb db;

    private PgPool owner;

    private ScriptCatalog all;

    @BeforeEach
    void setUp() throws Exception
    {
        db = TestDb.open();

        owner = db.ownerPool();

        all = ScriptCatalog.load(getClass().getClassLoader(), ScriptCatalog.sourcesFor(List.of(new WorkModule())));
    }

    @AfterEach
    void tearDown() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void appliesOnAPhase1Database() throws Exception
    {
        // Phase 1: everything below the x89-x99 live range of each hundred.
        await(MigrationRunner.migrate(owner, only(s -> s.version() % 100 < 89)));

        List<SqlScript> applied = await(MigrationRunner.migrate(owner, all));

        assertTrue(applied.stream().anyMatch(s -> s.version() == V392));

        assertEquals(0L, one("SELECT count(*) AS n FROM bugs_current WHERE fixed OR self_picked").getLong("n"));

        assertEquals(0L, one("SELECT count(*) AS n FROM support_tickets_current WHERE self_picked OR sprint_planned")
                .getLong("n"));
    }

    @Test
    void backfillsBugsAndSupportTicketsFromSyncedIssues() throws Exception
    {
        await(MigrationRunner.migrate(owner, only(s -> s.version() < V392)));

        fixtures();

        List<SqlScript> applied = await(MigrationRunner.migrate(owner, all));

        // V396 (the interval view's assignee fallback), V397 (issue labels and components), V398 (release windows) and
        // V399 (TFS pull requests) are later in the same range and apply with them
        assertEquals(List.of(V392, V393, V394, V395, V396, V397, V398, V399), applied.stream().map(SqlScript::version).toList());

        // Fixed bug, self-picked: Person B moved it from unassigned to themselves.
        Row picked = bug("PROJ-1");

        assertTrue(picked.getBoolean("fixed"));

        assertTrue(picked.getBoolean("self_picked"));

        assertEquals("Done", picked.getString("resolution"));

        assertEquals("person.b", picked.getString("fixed_by_account_id"));

        // Closed as Duplicate: resolved, not fixed, no fixer; assigned by the lead, so not self-picked either.
        Row duplicate = bug("PROJ-2");

        assertFalse(duplicate.getBoolean("fixed"));

        assertFalse(duplicate.getBoolean("self_picked"));

        assertNull(duplicate.getString("fixed_by_account_id"));

        // Aborted: resolved, not fixed.
        assertFalse(bug("PROJ-3").getBoolean("fixed"));

        // Still open.
        assertFalse(bug("PROJ-4").getBoolean("fixed"));

        // The views: the fixer only for a fixed bug, proactive and self_picked from the changelog.
        Row current = one("SELECT fixed, self_picked, proactive, fixed_by_id FROM bugs_current WHERE key = 'PROJ-1'");

        assertTrue(current.getBoolean("fixed"));

        assertTrue(current.getBoolean("self_picked"));

        assertTrue(current.getBoolean("proactive"));

        assertEquals(one("SELECT id::text AS id FROM people WHERE name = 'Person B'").getString("id"),
                current.getValue("fixed_by_id").toString());

        assertNull(one("SELECT fixed_by_id FROM bugs_current WHERE key = 'PROJ-2'").getValue("fixed_by_id"));

        // A seeded bug keeps its meaning.
        Row seeded = one("SELECT fixed, self_picked FROM bugs WHERE key = 'SEED-1'");

        assertTrue(seeded.getBoolean("fixed"));

        assertTrue(seeded.getBoolean("self_picked"));

        // Support tickets: every Support issue, keyed by its Jira key.
        assertEquals(6L, one("SELECT count(*) AS n FROM support_tickets WHERE source = 'jira'").getLong("n"));

        Row assigned = ticket("PROJ-10");

        assertEquals("ACME", assigned.getString("customer"));

        assertEquals("High", assigned.getString("priority"));

        assertEquals("Resolved", assigned.getString("status"));

        assertEquals("person.c", assigned.getString("person_account_id"));

        assertEquals("person.d", assigned.getString("assigned_by"));

        assertEquals("Assigned by Person D", assigned.getString("how_taken"));

        assertFalse(assigned.getBoolean("self_picked"));

        assertNull(assigned.getValue("hours"));

        Row waiting = ticket("PROJ-11");

        assertNull(waiting.getString("customer"));

        assertEquals("Open", waiting.getString("status"));

        assertFalse(waiting.getBoolean("self_picked"), "created by its assignee: Reporter unknown until the next Jira read");

        assertEquals("Assigned", waiting.getString("how_taken"), "never \"Assigned by\" themselves");

        assertNull(waiting.getString("assigned_by"));

        assertEquals(2.5, waiting.getDouble("hours"));

        Row queue = ticket("PROJ-12");

        assertNull(queue.getString("customer"));

        assertNull(queue.getString("person_account_id"));

        assertNull(queue.getString("how_taken"));

        assertEquals("Medium", queue.getString("priority"));

        // In its sprint and assigned before the end of the sprint's first day; one added later is not.
        assertTrue(ticket("PROJ-13").getBoolean("sprint_planned"));

        assertNull(ticket("PROJ-13").getString("customer"));

        assertFalse(ticket("PROJ-14").getBoolean("sprint_planned"));

        // A ticket the connector already wrote is never overwritten.
        assertEquals("Kept", ticket("PROJ-15").getString("customer"));

        // The read views resolve the person and keep every ticket.
        Row view = one("SELECT person_id::text AS person, self_picked, assigned FROM support_tickets_current WHERE key = 'PROJ-11'");

        assertEquals(one("SELECT id::text AS id FROM people WHERE name = 'Person C'").getString("id"), view.getString("person"));

        assertFalse(view.getBoolean("self_picked"));

        assertTrue(view.getBoolean("assigned"));

        assertFalse(one("SELECT assigned FROM support_tickets_current WHERE key = 'PROJ-12'").getBoolean("assigned"));
    }

    // ------------------------------------------------------------------ fixtures

    private void fixtures() throws Exception
    {
        exec("""
                INSERT INTO people (name, source, external_id) VALUES
                    ('Person A', 'test', 'a'), ('Person B', 'test', 'b'), ('Person C', 'test', 'c'), ('Person D', 'test', 'd')""");

        exec("""
                INSERT INTO external_accounts (tool, tool_account_id, login, person_id, is_bot)
                SELECT 'jira', 'person.' || external_id, 'person.' || external_id, id, false FROM people WHERE source = 'test'""");

        exec("""
                INSERT INTO sprints (key, number, starts_on, work_ends_on, ends_on, source, external_id)
                VALUES ('J10', 10, '2026-09-07', '2026-09-18', '2026-09-20', 'jira', 'J10')""");

        // Bugs, as mapping version 11 wrote them.
        issue("PROJ-1", "Bug", "Done", "Done", "person.b", null, 0);
        issue("PROJ-2", "Bug", "Done", "Done", "person.a", null, 0);
        issue("PROJ-3", "Bug", "Done", "Aborted", "person.c", null, 0);
        issue("PROJ-4", "Bug", "In Progress", "In Progress", "person.c", null, 0);

        event("PROJ-1", "2026-09-01 10:00", "created", null, null, null, "person.a");
        event("PROJ-1", "2026-09-02 10:00", "assignee_change", "assignee", null, "person.b", "person.b");
        event("PROJ-1", "2026-09-04 10:00", "field_change", "resolution", null, "Done", "person.b");

        event("PROJ-2", "2026-09-01 10:00", "created", null, null, null, "person.a");
        event("PROJ-2", "2026-09-02 10:00", "assignee_change", "assignee", null, "person.a", "person.d");
        event("PROJ-2", "2026-09-03 10:00", "field_change", "resolution", null, "Done", "person.a");
        event("PROJ-2", "2026-09-04 10:00", "field_change", "resolution", "Done", "Duplicate", "person.a");

        bugRow("PROJ-1", "Resolved", "person.b", "person.b");
        bugRow("PROJ-2", "Resolved", "person.a", "person.a");
        bugRow("PROJ-3", "Resolved", "person.c", null);
        bugRow("PROJ-4", "In Progress", "person.c", null);

        exec("""
                INSERT INTO bugs (key, title, severity, status, environment, fixed_by_id, proactive, reported_on, resolved_on,
                                  source, external_id)
                SELECT 'SEED-1', 'Seeded bug', 'Low', 'Resolved', 'Staging', id, true, '2026-09-01', '2026-09-02', 'seed', 'SEED-1'
                FROM people WHERE name = 'Person A'""");

        // Support: assigned by the lead, Highest priority, no logged time.
        issue("PROJ-10", "Support", "Done", "Done", "person.c", null, 0, "ACME | POC | Agent crash");
        event("PROJ-10", "2026-09-01 10:00", "created", null, null, null, "person.d");
        event("PROJ-10", "2026-09-01 10:05", "assignee_change", "assignee", null, "person.c", "person.d");
        event("PROJ-10", "2026-09-01 10:06", "field_change", "priority", "Medium", "Highest", "person.d");

        // Created by its assignee, waiting on the customer, 2.5 h logged.
        issue("PROJ-11", "Support", "In Progress", "Waiting", "person.c", null, 2.5, "Support call | Datastore restore");
        event("PROJ-11", "2026-09-01 10:00", "created", null, null, null, "person.c");

        // In the queue.
        issue("PROJ-12", "Support", "To Do", "Open", null, null, 0, "No pipe in this title");
        event("PROJ-12", "2026-09-01 10:00", "created", null, null, null, "person.d");

        // Planned: in sprint J10 and assigned before its first day ended.
        issue("PROJ-13", "Support", "Done", "Done", "person.b", "J10", 0, "Client call during upgrade | Agent restart");
        event("PROJ-13", "2026-09-01 10:00", "created", null, null, null, "person.d");
        event("PROJ-13", "2026-09-02 10:00", "assignee_change", "assignee", null, "person.b", "person.d");
        event("PROJ-13", "2026-09-03 10:00", "sprint_change", "Sprint", null, "J10", "person.d");

        // Added to the sprint mid-way.
        issue("PROJ-14", "Support", "Done", "Done", "person.b", "J10", 0, "Beta Corp | Login issue");
        event("PROJ-14", "2026-09-01 10:00", "created", null, null, null, "person.d");
        event("PROJ-14", "2026-09-02 10:00", "assignee_change", "assignee", null, "person.b", "person.d");
        event("PROJ-14", "2026-09-10 10:00", "sprint_change", "Sprint", null, "J10", "person.d");

        // Already written by the connector.
        issue("PROJ-15", "Support", "Done", "Done", "person.a", null, 0, "Other | Kept");
        exec("""
                INSERT INTO support_tickets (key, title, customer, priority, status, opened_on, source, external_id)
                VALUES ('PROJ-15', 'Other | Kept', 'Kept', 'Low', 'Open', '2026-09-01', 'jira', 'PROJ-15')""");
    }

    private void issue(String key, String type, String status, String statusName, String assignee, String sprint,
                       double spent) throws Exception
    {
        issue(key, type, status, statusName, assignee, sprint, spent, key + " title");
    }

    private void issue(String key, String type, String status, String statusName, String assignee, String sprint,
                       double spent, String summary) throws Exception
    {
        exec("INSERT INTO issues (key, summary, issue_type, status, status_name, assignee_account_id, sprint_id, spent_hours,"
                + " resolved_on, html_url, source, external_id, synced_at) VALUES ("
                + quote(key) + ", " + quote(summary) + ", " + quote(type) + ", " + quote(status) + ", " + quote(statusName)
                + ", " + quote(assignee) + ", " + (sprint == null ? "NULL" : "(SELECT id FROM sprints WHERE key = " + quote(sprint) + ")")
                + ", " + spent + ", " + ("Done".equals(status) ? "'2026-09-15'" : "NULL")
                + ", 'https://jira.example/browse/" + key + "', 'jira', " + quote(key) + ", now())");
    }

    private void event(String key, String at, String kind, String field, String from, String to, String actor) throws Exception
    {
        exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_account_id, actor_name,"
                + " summary, source, external_id) SELECT id, " + quote(at + "+05:30") + ", " + quote(kind) + ", " + quote(field)
                + ", " + quote(from) + ", " + quote(to) + ", " + quote(actor) + ", "
                + quote("Person " + actor.substring(actor.length() - 1).toUpperCase()) + ", 'Event', 'jira', "
                + quote(key + "|" + kind + "|" + at) + " FROM issues WHERE key = " + quote(key));
    }

    private void bugRow(String key, String status, String assignee, String fixer) throws Exception
    {
        exec("INSERT INTO bugs (key, title, severity, status, environment, assignee_account_id, fixed_by_account_id,"
                + " reported_on, resolved_on, source, external_id) VALUES (" + quote(key) + ", 'Bug', 'Medium', " + quote(status)
                + ", 'Staging', " + quote(assignee) + ", " + quote(fixer) + ", '2026-09-01', "
                + ("Resolved".equals(status) ? "'2026-09-15'" : "NULL") + ", 'jira', " + quote(key) + ")");
    }

    // ------------------------------------------------------------------ helpers

    private ScriptCatalog only(java.util.function.Predicate<SqlScript> keep)
    {
        return ScriptCatalog.of(all.migrations().stream().filter(keep).toList());
    }

    private Row bug(String key) throws Exception
    {
        return one("SELECT * FROM bugs WHERE key = " + quote(key));
    }

    private Row ticket(String key) throws Exception
    {
        return one("SELECT * FROM support_tickets WHERE key = " + quote(key));
    }

    private Row one(String sql) throws Exception
    {
        RowSet<Row> rows = await(owner.query(sql).execute());

        assertEquals(1, rows.size(), sql);

        return rows.iterator().next();
    }

    private void exec(String sql) throws Exception
    {
        await(owner.query(sql).execute());
    }

    private static String quote(String value)
    {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }
}
