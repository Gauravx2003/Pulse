package com.pulse.modules.effort;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.modules.work.WorkModule;
import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import com.pulse.platform.module.JobSpec;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change culture-data-coverage, tasks 3.1 and 3.2 (spec work/effort-extra-mile "Detected items saved for review"):
 * {@link ExtraItemRepository#saveDetected} never duplicates a detection key and never changes a decided item, and the
 * {@code effort.detect-extra} job saves a linked person's mid-sprint addition and takeover as pending items with their
 * evidence, once. Runs on the Track 2 seed in Q4 2026, where the seed has no events. Person A is the seed's
 * {@code dp}, Person B its {@code kr}; issues are PROJ-n.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ExtraDetectionTest
{
    private static TestDb db;

    private static SqlExecutor owner;

    private static SqlExecutor app;

    private static CalcService calc;

    private static ExtraDetection job;

    private static String personA;

    private static String personB;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        ScriptCatalog catalog = ScriptCatalog.load(ExtraDetectionTest.class.getClassLoader(),
                ScriptCatalog.sourcesFor(List.of(new WorkModule(), new EffortModule())));

        await(MigrationRunner.migrate(db.ownerPool(), catalog));

        await(MigrationRunner.seed(db.ownerPool(), catalog, true));

        owner = new SqlExecutor(db.ownerPool());

        PgPool pool = db.pool(Db.DEFAULT_APP_ROLE);

        app = new SqlExecutor(pool);

        calc = new CalcService(app, PulseClock.of(Clock.systemUTC(), "2026-11-20", false), FormulaRegistry.discover());

        job = new ExtraDetection(db.vertx(), app, calc);

        personA = person("dp");

        personB = person("kr");
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @Test
    @Order(1)
    void aSavedDetectionIsNeverDuplicatedAndADecisionIsKept() throws Exception
    {
        ExtraItemRepository repo = new ExtraItemRepository(app);

        assertEquals("inserted", await(repo.saveDetected(item("midsprint:PROJ-91:" + personA, false))));
        assertEquals("unchanged", await(repo.saveDetected(item("midsprint:PROJ-91:" + personA, false))), "a second save adds nothing");
        assertEquals("updated", await(repo.saveDetected(item("midsprint:PROJ-91:" + personA, true))), "pending: done flag refreshed");

        JsonObject pending = row("midsprint:PROJ-91:" + personA);

        assertTrue(pending.getBoolean("is_done"));
        assertEquals("pending", pending.getString("state"));
        assertEquals(2, pending.getInteger("version"));

        assertEquals("inserted", await(repo.saveDetected(item("midsprint:PROJ-92:" + personA, false))));

        await(owner.execute("UPDATE extra_items SET state = 'rejected', decided_at = now() WHERE detection_key = $1",
                Tuple.of("midsprint:PROJ-92:" + personA)));

        assertEquals("unchanged", await(repo.saveDetected(item("midsprint:PROJ-92:" + personA, true))));

        JsonObject rejected = row("midsprint:PROJ-92:" + personA);

        assertEquals("rejected", rejected.getString("state"), "a rejected item stays rejected");
        assertFalse(rejected.getBoolean("is_done"));

        assertEquals(2L, count("detection_key LIKE 'midsprint:PROJ-9_:%'"), "one row per detection key");

        await(owner.execute("DELETE FROM extra_items WHERE detection_key LIKE 'midsprint:PROJ-9_:%'", Tuple.tuple()));
    }

    @Test
    @Order(2)
    void theJobSavesAMidSprintAdditionAndATakeoverOnce() throws Exception
    {
        await(owner.execute("""
                INSERT INTO sprints (key, number, starts_on, work_ends_on, ends_on, external_id, source)
                VALUES ('S46', 46, '2026-11-02', '2026-11-13', '2026-11-15', 'S46', 'test')""", Tuple.tuple()));

        await(owner.execute("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ($1::uuid, 'jira', 'person.a', 'person.a')",
                Tuple.of(personA)));

        String added = issue("PROJ-1", "Rate-limit alerts per tenant", "Done");

        event(added, "sprint_change", null, "S46", "2026-11-04T11:04:00+05:30");

        // worked on: a mid-sprint addition with 0 h is never saved (PROJ-3 below)
        await(owner.execute("""
                INSERT INTO worklogs (person_id, issue_id, work_date, hours, source, external_id)
                VALUES ($1::uuid, $2::uuid, '2026-11-05', 3, 'test', 'wl-proj-1')""", Tuple.of(personA, added)));

        String idle = issue("PROJ-3", "Nothing done on it", "To Do");

        event(idle, "sprint_change", null, "S46", "2026-11-06T15:00:00+05:30");

        String taken = issue("PROJ-2", "Collector restart storm", "In Progress");

        // taken over while In Progress (change culture-data-coverage: a To Do reassignment is planning)
        event(taken, "transition", "To Do", "In Progress", "2026-11-04T10:00:00+05:30");

        event(taken, "assignee_change", personB, personA, "2026-11-05T10:00:00+05:30");

        long before = count("TRUE");

        JsonObject counts = await(job.run());

        assertEquals(2, counts.getInteger("inserted"), counts.encode());

        JsonArray saved = await(owner.queryList("""
                SELECT kind, ref, state, is_done AS "isDone", detection_note AS note, evidence_source AS source
                FROM extra_items WHERE person_id = $1::uuid AND ref IN ('PROJ-1', 'PROJ-2') ORDER BY kind""", Tuple.of(personA)));

        assertEquals(2, saved.size(), saved.encode());
        assertEquals(0L, count("ref = 'PROJ-3'"), "a 0 h mid-sprint addition is not a candidate");

        JsonObject midSprint = saved.getJsonObject(0);

        assertEquals("midsprint", midSprint.getString("kind"));
        assertEquals("pending", midSprint.getString("state"));
        assertTrue(midSprint.getBoolean("isDone"));
        assertTrue(midSprint.getString("note").startsWith("Jira changelog: Sprint field set to"), midSprint.getString("note"));

        JsonObject takeover = saved.getJsonObject(1);

        assertEquals("takeover", takeover.getString("kind"));
        assertEquals("pending", takeover.getString("state"));
        assertFalse(takeover.getBoolean("isDone"));
        assertTrue(takeover.getString("note").startsWith("Jira changelog: assignee"), takeover.getString("note"));

        assertEquals(before + 2, count("TRUE"), "only the two items of the linked person");

        JsonObject rerun = await(job.run());

        assertEquals(0, rerun.getInteger("inserted"), rerun.encode());
        assertEquals(0, rerun.getInteger("updated"), rerun.encode());
        assertEquals(before + 2, count("TRUE"), "a rerun creates none");

        // the takeover is finished: the next run refreshes its done flag
        await(owner.execute("UPDATE issues SET status = 'Done' WHERE key = 'PROJ-2'", Tuple.tuple()));

        calc.invalidate(WorkloadFormulas.ISSUES);

        JsonObject done = await(job.run());

        assertEquals(1, done.getInteger("updated"), done.encode());
    }

    /**
     * Change risk-appetite-rm-confirmation, task 2.3 (spec work/effort-extra-mile "Risk Appetite candidates saved for
     * review"): the job saves a Risk Appetite candidate once, as pending with its signal, and a rejected one stays
     * rejected on the next run.
     */
    @Test
    @Order(3)
    void theJobSavesARiskAppetiteCandidateOnceAndKeepsARejection() throws Exception
    {
        await(owner.execute("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, resolved_on, source, external_id)
                VALUES ('PROJ-70', 'Evaluate a new trap parser', 'Spike', 'Done', $1::uuid, '2026-11-10', 'test', 'PROJ-70')""",
                Tuple.of(personA)));

        calc.invalidate(WorkloadFormulas.ISSUES);

        JsonObject first = await(job.run());

        assertEquals(1, first.getInteger("inserted"), first.encode());

        JsonObject saved = await(owner.queryOne("""
                SELECT kind, signal, state, is_done AS "isDone", values_credited::text AS credited FROM extra_items
                WHERE detection_key = $1""", Tuple.of("risk:poc:PROJ-70:" + personA)));

        assertEquals("risk", saved.getString("kind"));
        assertEquals("poc", saved.getString("signal"));
        assertEquals("pending", saved.getString("state"));
        assertTrue(saved.getBoolean("isDone"));
        assertEquals("{\"Risk Appetite\"}", saved.getString("credited"));

        JsonObject again = await(job.run());

        assertEquals(0, again.getInteger("inserted"), again.encode());
        assertEquals(1L, count("ref = 'PROJ-70'"), "a rerun saves it once");

        await(owner.execute("UPDATE extra_items SET state = 'rejected', decided_at = now() WHERE ref = 'PROJ-70'", Tuple.tuple()));

        JsonObject after = await(job.run());

        assertEquals(0, after.getInteger("inserted") + after.getInteger("updated"), after.encode());
        assertEquals("rejected", row("risk:poc:PROJ-70:" + personA).getString("state"), "a rejected candidate stays rejected");
    }

    /**
     * Change risk-appetite-rm-confirmation, task 1.1: a Risk Appetite item needs its signal, and no other kind has one.
     */
    @Test
    void aRiskItemNeedsASignalAndNoOtherKindHasOne() throws Exception
    {
        String insert = """
                INSERT INTO extra_items (detection_key, person_id, kind, signal, ref, title, requested_by, detection_note,
                                         evidence_source, occurred_on, is_done)
                VALUES ($1, $2::uuid, $3, $4, 'PROJ-80', 'Fixture', 'Self-initiated', 'note', 'Jira', '2026-11-04', true)""";

        assertTrue(fails(insert, Tuple.of("risk:none:PROJ-80:" + personA, personA, "risk", null)), "a risk item without a signal");
        assertTrue(fails(insert, Tuple.of("midsprint:PROJ-80:" + personA, personA, "midsprint", "poc")), "a mid-sprint item with a signal");
        assertTrue(fails(insert, Tuple.of("risk:other:PROJ-80:" + personA, personA, "risk", "other")), "an unknown signal");

        await(owner.execute(insert, Tuple.of("risk:poc:PROJ-80:" + personA, personA, "risk", "poc")));

        assertEquals(1L, count("detection_key = 'risk:poc:PROJ-80:" + personA + "'"));

        await(owner.execute("DELETE FROM extra_items WHERE ref = 'PROJ-80'", Tuple.tuple()));
    }

    private static boolean fails(String sql, Tuple args)
    {
        try
        {
            await(owner.execute(sql, args));

            return false;
        }
        catch (Exception e)
        {
            return true;
        }
    }

    @Test
    void theJobRunsHourlyAndAfterJiraAndTfsSyncs()
    {
        JobSpec spec = new EffortModule().jobs().get(0);

        assertEquals(ExtraDetection.JOB, spec.name());
        assertEquals("35 * * * *", spec.schedule());
        assertEquals(Set.of("jira", "tfs"), spec.afterSync());
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject item(String key, boolean done)
    {
        return new JsonObject()
                .put("detectionKey", key)
                .put("personId", personA)
                .put("kind", "midsprint")
                .put("ref", key.split(":")[1])
                .put("title", "Fixture")
                .put("requestedBy", "Person B · manager")
                .put("detectionNote", "Jira changelog: Sprint field set")
                .put("evidenceSource", "Jira")
                .put("occurredOn", "2026-11-04")
                .put("hours", 0)
                .put("isDone", done)
                .put("valuesCredited", new JsonArray().add("Adaptability"));
    }

    private static JsonObject row(String key) throws Exception
    {
        return await(owner.queryOne("SELECT state, is_done, version FROM extra_items WHERE detection_key = $1", Tuple.of(key)));
    }

    private static long count(String where) throws Exception
    {
        return ((Number) await(owner.queryOne("SELECT count(*) AS n FROM extra_items WHERE " + where, Tuple.tuple())).getValue("n"))
                .longValue();
    }

    private static String person(String seedId) throws Exception
    {
        return await(owner.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = $1",
                Tuple.of(seedId))).getString("id");
    }

    private static String issue(String key, String summary, String status) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, sprint_id, story_points, started_on, source, external_id)
                VALUES ($1, $2, 'Story', $3, $4::uuid, (SELECT id FROM sprints WHERE key = 'S46'), 3, '2026-11-03', 'test', $1)
                RETURNING id::text AS id""", Tuple.of(key, summary, status, personA))).getString("id");
    }

    private static void event(String issue, String kind, String from, String to, String at) throws Exception
    {
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary)
                VALUES ($1::uuid, $2, $3, $3, $4, $5, 'Person B', $3)""", Tuple.of(issue, OffsetDateTime.parse(at), kind, from, to)));
    }
}
