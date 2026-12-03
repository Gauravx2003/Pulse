package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.work.JiraHygiene;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tasks 3.1 and 3.2 (change jira-hygiene-and-slippage, design.md decisions 2 and 4; spec work/jira-hygiene
 * "Refresh"): migration V270 creates {@code issue_slippage} and {@code jira_violations}, and
 * {@link HygieneRefresh} fills them from the stored Jira changelog in one transaction.
 *
 * <p>Live Jira rows as the connector writes them, on the seeded database with "today" pinned to Mon 28 Sep 2026.
 * Person A ({@code person.a}) and Person B ({@code person.b}) are linked to two seeded people:
 * <ul>
 *   <li>PROJ-1 (A): End Time (Dev) moved on Wed 16 Sep from 14 Sep to 21 Sep, with no comment: a late silent push;</li>
 *   <li>PROJ-2 (A): To Do → In Progress on Mon 14 Sep with no Start Time (Dev): Missing Start after the grace;</li>
 *   <li>PROJ-3 (B): To Do → Done on Tue 15 Sep, with an End Time (Dev) set before: a To Do → Done move;</li>
 *   <li>PROJ-4: only ever assigned to {@code ghost.user}, an account nobody links, with a late push: out of scope;</li>
 *   <li>PROJ-5: pushed late by A while A had it, then reassigned to {@code ghost.user}: in scope, the push is A's.</li>
 * </ul>
 * The tests run in order on the same rows: each one changes a little and runs the pass again.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HygieneRefreshTest
{
    private static final int PORT = 18_391;

    private static final String TODAY = "2026-09-28";

    private static final String START_ID = "customfield_10200";

    private static final String END_ID = "customfield_10201";

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static TestApi api;

    private static HygieneRefresh refresh;

    private static String personA;

    private static String reviewer;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), "work",
                "integrations");

        personA = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'")
                .getString("id");

        String personB = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id <> 'ps'"
                + " ORDER BY external_id LIMIT 1").getString("id");

        reviewer = api.queryOne("SELECT id::text AS id FROM users ORDER BY email LIMIT 1").getString("id");

        account("person.a", personA);
        account("person.b", personB);

        api.exec("INSERT INTO integration_connections (tool, config, state) VALUES ('jira', '{\"devStartField\": \""
                + START_ID + "\", \"devEndField\": \"" + END_ID + "\"}', 'connected') ON CONFLICT (tool) DO UPDATE"
                + " SET config = EXCLUDED.config");

        issue("PROJ-1", "person.a");
        issue("PROJ-2", "person.a");
        issue("PROJ-3", "person.b");

        // PROJ-1: the End is set on Mon 7 Sep, then pushed late (the old date had passed) on Wed 16 Sep, no comment
        field("PROJ-1", "2026-09-07 10:00", END_ID, "End Time (Dev)", null, "14/Sep/26 6:00 PM", "person.a");
        field("PROJ-1", "2026-09-16 11:00", END_ID, "End Time (Dev)", "14/Sep/26 6:00 PM", "21/Sep/26 6:00 PM",
                "person.a");

        // PROJ-2: started on Mon 14 Sep with no Start Time (Dev), still empty after the 1-day grace
        status("PROJ-2", "2026-09-14 10:00", "To Do", "In Progress", "person.a");

        // PROJ-3: an End is set, then straight from To Do to Done
        field("PROJ-3", "2026-09-10 10:00", END_ID, "End Time (Dev)", null, "15/Sep/26 6:00 PM", "person.b");
        status("PROJ-3", "2026-09-15 16:00", "To Do", "Done", "person.b", "PROJ-3|move");

        // PROJ-4: nobody linked ever had it
        issue("PROJ-4", "ghost.user");
        field("PROJ-4", "2026-09-07 10:00", END_ID, "End Time (Dev)", null, "14/Sep/26 6:00 PM", "ghost.user");
        field("PROJ-4", "2026-09-16 11:00", END_ID, "End Time (Dev)", "14/Sep/26 6:00 PM", "21/Sep/26 6:00 PM",
                "ghost.user");

        // PROJ-5: A pushes it late, then it moves to an unlinked account
        issue("PROJ-5", "ghost.user");
        field("PROJ-5", "2026-09-07 10:00", END_ID, "End Time (Dev)", null, "14/Sep/26 6:00 PM", "person.a");
        field("PROJ-5", "2026-09-16 11:00", END_ID, "End Time (Dev)", "14/Sep/26 6:00 PM", "18/Sep/26 6:00 PM",
                "person.a");
        event("PROJ-5", "2026-09-18 09:00", "assignee_change", "assignee", null, "person.a", "ghost.user", "person.a",
                "PROJ-5|a1");

        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false),
                FormulaRegistry.discover());

        refresh = new HygieneRefresh(api.vertx(), api.sql(), calc);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    @Order(1)
    void v270CreatesBothTablesWithTheKeyTheCheckAndTheIndexes() throws Exception
    {
        assertEquals(2, api.count("SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema()"
                + " AND table_name IN ('issue_slippage', 'jira_violations')"));

        assertEquals(1, api.count("SELECT count(*) FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace"
                + " WHERE c.conname = 'jira_violations_occurrence_uq' AND c.contype = 'u' AND n.nspname = current_schema()"));

        assertEquals(1, api.count("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema()"
                + " AND indexname = 'jira_violations_person_day_idx' AND indexdef LIKE '%(person_id, day)%'"));

        assertEquals(1, api.count("SELECT count(*) FROM pg_indexes WHERE schemaname = current_schema()"
                + " AND indexname = 'jira_violations_issue_idx' AND indexdef LIKE '%(issue_id)%'"));

        // review_status accepts only open, legit and flagged
        Exception refused = null;

        try
        {
            api.exec("INSERT INTO jira_violations (rule, occurrence_key, person_id, occurred_at, day, review_status)"
                    + " VALUES ('wip_excess', 'check:1', '" + personA + "', now(), current_date, 'maybe')");
        }
        catch (Exception e)
        {
            refused = e;
        }

        assertTrue(refused != null && refused.getMessage().contains("check"), "review_status check: " + refused);
    }

    @Test
    @Order(2)
    void theFirstRunStoresTheSlippageAndTheViolations() throws Exception
    {
        JsonObject counts = TestApi.await(refresh.run());

        assertTrue(counts.getBoolean("published"), counts.encode());
        assertEquals(4, counts.getInteger("issues"), "PROJ-1, 2, 3 and 5; PROJ-4 is nobody's");

        JsonObject slip = api.queryOne("SELECT s.push_count, s.days_pushed, s.late_push_count, s.silent_push_count,"
                + " s.original_dev_end = '2026-09-14 18:00+05:30' AS original_ok,"
                + " s.current_dev_end = '2026-09-21 18:00+05:30' AS current_ok"
                + " FROM issue_slippage s JOIN issues i ON i.id = s.issue_id WHERE i.key = 'PROJ-1'");

        assertEquals(1, slip.getInteger("push_count"));
        assertEquals(7, slip.getInteger("days_pushed"));
        assertEquals(1, slip.getInteger("late_push_count"));
        assertEquals(1, slip.getInteger("silent_push_count"));
        assertTrue(slip.getBoolean("original_ok") && slip.getBoolean("current_ok"), slip.encode());

        JsonObject push = violation("end_push", "PROJ-1");

        assertEquals(personA, push.getString("person_id"));
        assertEquals("open", push.getString("review_status"));
        assertTrue(push.getBoolean("detected"));
        assertEquals("person.a", push.getString("actor_account_id"));
        assertEquals("2026-09-16", push.getString("day"));
        assertTrue(push.getString("occurrence_key").startsWith("end_push:PROJ-1|"), push.encode());

        assertEquals(1, api.count(rows("start_missing", "PROJ-2")));
        assertEquals(1, api.count(rows("todo_done", "PROJ-3")));

        // scope: the unlinked account's issue is not read; the reassigned one keeps A's push
        assertEquals(0, api.count("SELECT count(*) FROM issue_slippage s JOIN issues i ON i.id = s.issue_id"
                + " WHERE i.key = 'PROJ-4'"));
        assertEquals(0, api.count(rows("end_push", "PROJ-4")));
        assertEquals(personA, violation("end_push", "PROJ-5").getString("person_id"));
    }

    @Test
    @Order(3)
    void aSecondRunWithNoChangeIsANoOp() throws Exception
    {
        JsonObject before = api.queryOne("SELECT max(refreshed_at)::text AS at, sum(version) AS v FROM jira_violations");

        JsonObject counts = TestApi.await(refresh.run());

        assertEquals(new JsonObject().put("slippage", 0).put("violations", 0), counts.getJsonObject("written"),
                counts.encode());
        assertEquals(new JsonObject().put("slippage", 0).put("violations", 0), counts.getJsonObject("removed"));
        assertEquals(0, counts.getInteger("hidden"));
        assertFalse(counts.getBoolean("published"), "nothing changed, so nothing is published");

        assertEquals(before, api.queryOne("SELECT max(refreshed_at)::text AS at, sum(version) AS v FROM jira_violations"));
    }

    @Test
    @Order(4)
    void aLegitReviewSurvivesAReRun() throws Exception
    {
        review("end_push", "PROJ-1", "legit", "Scope added by product");

        // the changelog gains an unrelated comment by someone else: the push is detected again, unchanged
        comment("PROJ-1", "2026-09-17 09:00", "person.b");

        TestApi.await(refresh.run());

        JsonObject push = violation("end_push", "PROJ-1");

        assertEquals("legit", push.getString("review_status"));
        assertEquals("Scope added by product", push.getString("review_note"));
        assertEquals(reviewer, push.getString("reviewed_by"));
        assertEquals(2, push.getInteger("version"), "the refresh never bumps the review version");
        assertTrue(push.getBoolean("detected"));
    }

    @Test
    @Order(5)
    void anOpenMissingStartRowDisappearsOnceTheFieldIsSet() throws Exception
    {
        field("PROJ-2", "2026-09-25 12:00", START_ID, "Start Time (Dev)", null, "14/Sep/26 10:00 AM", "person.a");

        JsonObject counts = TestApi.await(refresh.run());

        assertEquals(0, api.count(rows("start_missing", "PROJ-2")), counts.encode());
        assertEquals(1, counts.getJsonObject("removed").getInteger("violations"));
        assertTrue(counts.getBoolean("published"));
    }

    @Test
    @Order(6)
    void aReviewedRowThatIsNoLongerDetectedIsKeptHidden() throws Exception
    {
        review("todo_done", "PROJ-3", "flagged", null);

        // the changelog no longer holds the move (deleted in Jira, removed on the next full read)
        api.exec("DELETE FROM issue_events WHERE kind = 'transition' AND issue_id = (SELECT id FROM issues"
                + " WHERE source = 'jira' AND key = 'PROJ-3')");

        JsonObject counts = TestApi.await(refresh.run());

        assertEquals(1, counts.getInteger("hidden"), counts.encode());

        JsonObject row = violation("todo_done", "PROJ-3");

        assertFalse(row.getBoolean("detected"));
        assertEquals("flagged", row.getString("review_status"));

        // still hidden, and not counted again, on the next run
        assertEquals(0, TestApi.await(refresh.run()).getInteger("hidden"));

        // the move comes back (same changelog item): the row is detected again with its review
        status("PROJ-3", "2026-09-15 16:00", "To Do", "Done", "person.b", "PROJ-3|move");

        JsonObject back = TestApi.await(refresh.run());

        assertTrue(violation("todo_done", "PROJ-3").getBoolean("detected"), back.encode());
        assertEquals("flagged", violation("todo_done", "PROJ-3").getString("review_status"));
    }

    @Test
    @Order(7)
    void theRefreshPublishesTheHygieneTopic()
    {
        assertEquals("work.hygiene", JiraHygiene.TOPIC);
    }

    @Test
    @Order(8)
    void anEndSavedWithTheMoveIsNeverRaisedAndOneFilledLaterClearsTheOpenRow() throws Exception
    {
        // End Time (Dev) saved by the transition screen, a moment after the status: never raised
        issue("PROJ-8", "person.a");
        status("PROJ-8", "2026-09-24 12:07:40.363", "In Progress", "Done", "person.a");
        field("PROJ-8", "2026-09-24 12:07:40.658", END_ID, "End Time (Dev)", null, "24/Sep/26 12:07 PM", "person.a");

        // moved to Done with no End Time: raised, then filled the next day
        issue("PROJ-9", "person.a");
        status("PROJ-9", "2026-09-24 15:00", "In Progress", "Done", "person.a");

        TestApi.await(refresh.run());

        assertEquals(0, api.count(rows("end_missing", "PROJ-8")));
        assertEquals("open", violation("end_missing", "PROJ-9").getString("review_status"));

        field("PROJ-9", "2026-09-25 10:00", END_ID, "End Time (Dev)", null, "24/Sep/26 03:00 PM", "person.a");

        JsonObject counts = TestApi.await(refresh.run());

        assertEquals(0, api.count(rows("end_missing", "PROJ-9")), counts.encode());
        assertEquals(1, counts.getJsonObject("removed").getInteger("violations"));
    }

    // ------------------------------------------------------------------ helpers

    private static void account(String login, String person) throws Exception
    {
        api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ('" + person
                + "', 'jira', '" + login + "', '" + login + "')");
    }

    private static void issue(String key, String assignee) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, issue_type, status, source, external_id, synced_at,"
                + " assignee_account_id) VALUES ('" + key + "', 'Hygiene " + key + "', 'Story', 'In Progress', 'jira', '"
                + key + "', now(), '" + assignee + "')");
    }

    private static void status(String key, String at, String from, String to, String actor) throws Exception
    {
        status(key, at, from, to, actor, key + "|h" + SEQ.incrementAndGet());
    }

    private static void status(String key, String at, String from, String to, String actor, String externalId)
            throws Exception
    {
        event(key, at, "transition", "status", null, from, to, actor, externalId);
    }

    private static void field(String key, String at, String fieldId, String name, String from, String to, String actor)
            throws Exception
    {
        event(key, at, "field_change", name, fieldId, from, to, actor, key + "|h" + SEQ.incrementAndGet());
    }

    private static void comment(String key, String at, String actor) throws Exception
    {
        event(key, at, "comment", null, null, null, "An update", actor, key + "|c" + SEQ.incrementAndGet());
    }

    private static void event(String key, String at, String kind, String field, String fieldId, String from, String to,
                              String actor, String externalId) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, field_id, from_value, to_value,"
                + " actor_name, summary, source, external_id, synced_at, actor_account_id)"
                + " SELECT id, '" + at + "+05:30', '" + kind + "', " + text(field) + ", " + text(fieldId) + ", "
                + text(from) + ", " + text(to) + ", 'Person', '" + kind + "', 'jira', '" + externalId + "', now(), '"
                + actor + "' FROM issues WHERE source = 'jira' AND key = '" + key + "'");
    }

    private static String text(String value)
    {
        return value == null ? "NULL" : "'" + value.replace("'", "''") + "'";
    }

    private static String rows(String rule, String key)
    {
        return "SELECT count(*) FROM jira_violations v JOIN issues i ON i.id = v.issue_id"
                + " WHERE v.rule = '" + rule + "' AND i.key = '" + key + "'";
    }

    private static JsonObject violation(String rule, String key) throws Exception
    {
        assertEquals(1, api.count(rows(rule, key)), rule + " on " + key);

        return api.queryOne("SELECT v.person_id::text AS person_id, v.actor_account_id, v.day::text AS day,"
                + " v.occurrence_key, v.review_status, v.review_note, v.reviewed_by::text AS reviewed_by, v.detected,"
                + " v.version FROM jira_violations v JOIN issues i ON i.id = v.issue_id"
                + " WHERE v.rule = '" + rule + "' AND i.key = '" + key + "'");
    }

    /** A review as the 4.1 endpoint will write it: the decision, the reviewer and a version bump. */
    private static void review(String rule, String key, String decision, String note) throws Exception
    {
        api.exec("UPDATE jira_violations SET review_status = '" + decision + "', review_note = " + text(note)
                + ", reviewed_by = '" + reviewer + "', reviewed_at = now(), version = version + 1"
                + " WHERE rule = '" + rule + "' AND issue_id = (SELECT id FROM issues WHERE source = 'jira'"
                + " AND key = '" + key + "')");
    }
}
