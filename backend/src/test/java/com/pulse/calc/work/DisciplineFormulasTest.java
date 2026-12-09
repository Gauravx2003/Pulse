package com.pulse.calc.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.modules.work.WorkModule;
import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import com.pulse.testsupport.Oracle;
import com.pulse.testsupport.PrototypeRules;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 10.2: the {@code work.disciplineInputs} port through {@code core.discipline} on the prototype's
 * work data, PRs and Discipline seed (V250/S250), compared with the prototype's {@code discMetrics} for
 * every person: daily-update compliance, base band, rules c-g and the adjustments of
 * rules a-g. Rule h (attendance) is Track 3's port and is left out. Spec work/pull-requests "Discipline
 * g": a PR standard below 85% that takes process adherence under 85% shows rule g as Improve. Stale tickets (rule b)
 * are the person's open issues flagged Stale in any sprint or none, as the Open issues tab shows them, which can be
 * more than the prototype's current-sprint tasks.
 */
class DisciplineFormulasTest
{

    /**
     * Rule h's labels: attendance comes from Track 3's people.attendanceDiscipline port.
     */
    private static final Set<String> ATTENDANCE = Set.of("Attendance & leave", "Absent without leave");

    private static TestDb db;

    private static CalcService calc;

    private static Oracle oracle;

    private static PrototypeWork prototype;

    private static SqlExecutor owner;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        ScriptCatalog catalog = ScriptCatalog.load(DisciplineFormulasTest.class.getClassLoader(),
                ScriptCatalog.sourcesFor(List.of(new WorkModule())));

        await(MigrationRunner.migrate(db.ownerPool(), catalog));

        await(MigrationRunner.seed(db.ownerPool(), catalog, true));

        owner = new SqlExecutor(db.ownerPool());

        oracle = Oracle.start();

        oracle.eval("S.uid='u-rn'");

        prototype = new PrototypeWork(oracle, owner);

        prototype.loadWork();

        prototype.loadPrs();

        // the prototype's PR standard, not the TFS launch defaults: see PrototypeRules
        PrototypeRules.pinPrStandard(owner);

        List<FormulaModule> modules = new ArrayList<>(FormulaRegistry.discover().modules());

        prototype.replacePorts(modules);

        calc = new CalcService(new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE)),
                PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.of(modules));
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (oracle != null)
        {
            oracle.close();
        }

        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void disciplineMatchesDiscMetricsForEveryPerson() throws Exception
    {
        JsonArray expected = (JsonArray) oracle.eval("Object.keys(DISC).map(function(id){var dm=discMetrics(person(id));"
                + "return {id:id,comp:dm.comp,base:dm.base,stale:dm.stale,replan:dm.replan,status:dm.status,logSame:dm.logSame,"
                + "bulk:dm.bulk,block:dm.block,proc:dm.proc,adj:dm.adj.map(function(a){return a[0]})}})");

        for (Object item : expected)
        {
            JsonObject p = (JsonObject) item;

            JsonObject m = metrics(p.getString("id"));

            String who = p.getString("id");

            assertEquals(p.getInteger("comp"), m.getInteger("compliance"), who + " compliance");
            assertEquals(p.getInteger("base"), m.getInteger("base"), who + " base");
            // rule b: the prototype's tasks are the current sprint only; Pulse counts every open issue the Open issues
            // tab flags Stale, so an issue carried over from an earlier sprint (the seed's PLAT-1779) counts too
            assertEquals(openStale(who), m.getInteger("stale"), who + " stale");
            assertTrue(m.getInteger("stale") >= p.getInteger("stale"), who + " stale: at least the sprint's");
            assertEquals(p.getInteger("replan"), m.getInteger("replan"), who + " replan");
            assertEquals(p.getInteger("status"), m.getInteger("status"), who + " status");
            assertEquals(p.getInteger("logSame"), m.getInteger("logSame"), who + " logSame");
            assertEquals(p.getInteger("bulk"), m.getInteger("bulk"), who + " bulk");
            assertEquals(p.getInteger("block"), m.getInteger("block"), who + " block");
            assertEquals(p.getInteger("proc"), m.getInteger("process"), who + " process");
            assertEquals(labels(p.getJsonArray("adj")), labels(m.getJsonArray("adjustments").stream()
                    .map(a -> ((JsonObject) a).getString("label")).toList()), who + " adjustments");
        }
    }

    @Test
    void aPrStandardBelow85ShowsRuleGAsImprove() throws Exception
    {
        JsonObject priya = metrics("ps");

        assertTrue(review("ps") < 85, "Priya's PR standard this month");
        assertTrue(priya.getInteger("process") < 85);
        assertTrue(rules(priya).contains("g"), "rule g: Improve");

        JsonObject sara = metrics("sk");

        assertTrue(review("sk") < 85, "Sara's PR standard is under 85 too");
        assertTrue(sara.getInteger("process") >= 85, "but DoD and stand-up keep her process adherence at target");
        assertFalse(rules(sara).contains("g"));
    }

    /**
     * Rule b counts what the Open issues tab flags Stale: an In Progress issue in no sprint, idle since 14 Sep, is a
     * stale ticket even though the live sprint's list never holds it.
     */
    @Test
    void anIssueOutsideTheSprintFlaggedStaleCountsAsAStaleTicket() throws Exception
    {
        String person = prototype.people.get("dp");

        int before = staleInput(person);

        await(owner.execute("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, story_points, estimate_hours, spent_hours,
                                    remaining_hours, started_on, source, external_id)
                VALUES ('PLAT-9901', 'No sprint, idle', 'Story', 'In Progress', $1::uuid, 3, 8, 0, 8, '2026-09-14', 'test',
                        'PLAT-9901')""", Tuple.of(person)));

        try
        {
            calc.invalidate(WorkloadFormulas.ISSUES);

            JsonObject open = (JsonObject) await(calc.get(WorkloadFormulas.OPEN_ISSUES, new JsonObject().put("person", person)));

            assertTrue(open.getJsonArray("issues").stream().map(i -> (JsonObject) i)
                    .anyMatch(i -> "PLAT-9901".equals(i.getString("key")) && Workload.hasFlag(i, "Stale")), "Open issues flags it Stale");

            assertEquals(before + 1, staleInput(person), "Discipline counts it as a stale ticket");
        }
        finally
        {
            await(owner.execute("DELETE FROM issues WHERE key = 'PLAT-9901'", Tuple.tuple()));

            calc.invalidate(WorkloadFormulas.ISSUES);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int openStale(String id) throws Exception
    {
        JsonObject open = (JsonObject) await(calc.get(WorkloadFormulas.OPEN_ISSUES, new JsonObject().put("person", prototype.people.get(id))));

        return (int) open.getJsonArray("issues").stream().filter(i -> Workload.hasFlag((JsonObject) i, "Stale")).count();
    }

    private static int staleInput(String person) throws Exception
    {
        return ((JsonObject) await(calc.get(DisciplineFormulas.INPUTS, new JsonObject().put("person", person)))).getInteger("stale");
    }

    private static JsonObject metrics(String id) throws Exception
    {
        JsonObject discipline = (JsonObject) await(calc.get("core.discipline", new JsonObject().put("person", prototype.people.get(id))));

        return discipline.getJsonObject("metrics");
    }

    private static int review(String id) throws Exception
    {
        JsonObject inputs = (JsonObject) await(calc.get(DisciplineFormulas.INPUTS, new JsonObject().put("person", prototype.people.get(id))));

        return inputs.getInteger("review");
    }

    private static List<String> rules(JsonObject metrics)
    {
        return metrics.getJsonArray("adjustments").stream().map(a -> ((JsonObject) a).getString("rule")).toList();
    }

    private static List<String> labels(Iterable<?> labels)
    {
        List<String> out = new ArrayList<>();

        labels.forEach(l -> out.add(String.valueOf(l)));

        out.removeIf(ATTENDANCE::contains);

        return out;
    }
}
