package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.PhaseFormulas;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.platform.module.PulseModule;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 1.4 (change phase-dwell-time-tracker): {@code work.phaseDwell} through {@link CalcService} on a database with
 * live Jira issues, "today" pinned to Monday 28 Sep 2026 and the default 10:00-18:00 window. Keys are anonymised:
 *
 * <ul>
 *   <li>PROJ-1, Done: In Progress Monday 21 Sep 10:00, Code Review Tuesday 10:00, In QA Wednesday 14:00, Done Friday
 *       18:00, with Start Time (QA) Thursday 12:00. Dev 8 h, Review 12 h, QA 20 h: 6 h queue, 14 h active;</li>
 *   <li>PROJ-2, In Review since Monday 21 Sep 10:00 and untouched since: at least 5 working days in review, a High
 *       Review wait, and not Stale;</li>
 *   <li>PROJ-3, In Progress with no history: it only tells the name map that "In Progress" is Dev.</li>
 * </ul>
 *
 * <p>PROJ-1 (resolved Friday 25 Sep) and PROJ-2 are credited to one seed person, Person A, for
 * {@code work.phaseBottlenecks} (task 3.1).
 */
class PhaseFormulasTest
{

    private static final int PORT = 18_423;

    private static final String TODAY = "2026-09-28";

    private static final String ACCOUNT = "person.a.phase";

    private static TestApi api;

    private static String personA;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), productModules());

        issue("PROJ-1", "Done", "Done", false);
        issue("PROJ-2", "In Review", "Code Review", false);
        issue("PROJ-3", "In Progress", "In Progress", false);

        created("PROJ-1", "2026-09-21 09:00");
        transition("PROJ-1", 1, "2026-09-21 10:00", "To Do", "In Progress");
        transition("PROJ-1", 2, "2026-09-22 10:00", "In Progress", "Code Review");
        transition("PROJ-1", 3, "2026-09-23 14:00", "Code Review", "In QA");
        transition("PROJ-1", 4, "2026-09-25 18:00", "In QA", "Done");

        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, account_id, source, external_id,"
                + " synced_at) SELECT id, 'qa', '2026-09-24 12:00+05:30', NULL, 'person.a', 'jira', 'PROJ-1|qa', now()"
                + " FROM issues WHERE key = 'PROJ-1'");

        created("PROJ-2", "2026-09-21 09:00");
        transition("PROJ-2", 1, "2026-09-21 09:30", "To Do", "In Progress");
        transition("PROJ-2", 2, "2026-09-21 10:00", "In Progress", "Code Review");

        personA = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + ACCOUNT + "', '"
                + ACCOUNT + "', '" + personA + "')");

        api.exec("UPDATE issues SET assignee_account_id = '" + ACCOUNT + "' WHERE key IN ('PROJ-1', 'PROJ-2')");

        api.exec("UPDATE issues SET resolved_on = '2026-09-25' WHERE key = 'PROJ-1'");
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
    void phasesAndTheQaSplitOfADoneIssue() throws Exception
    {
        JsonObject dwell = (JsonObject) get(PhaseFormulas.PHASE_DWELL, new JsonObject().put("issue", id("PROJ-1")));

        assertTrue(dwell.getBoolean("hasHistory"));

        JsonObject phases = dwell.getJsonObject("phases");

        assertEquals(8.0, hours(phases, "dev"), "Monday 10:00-18:00");
        assertEquals(1.0, phases.getJsonObject("dev").getDouble("days"));
        assertEquals(12.0, hours(phases, "review"), "Tuesday 8 h + Wednesday 10:00-14:00");
        assertEquals(20.0, hours(phases, "qa"), "Wednesday 14:00-18:00 + Thursday + Friday");
        assertEquals(2.5, phases.getJsonObject("qa").getDouble("days"));
        assertEquals(6.0, hours(phases, "qaQueue"), "before Start Time (QA): Wednesday 4 h + Thursday 10:00-12:00");
        assertEquals(14.0, hours(phases, "qaActive"));
        assertEquals(0.0, hours(phases, "blocked"));

        assertNull(dwell.getValue("current"), "Done: the last stint has no phase");
        assertNull(dwell.getValue("bottleneck"));
    }

    @Test
    void anIssueWaitingInReviewIsAReviewWaitAndNotStale() throws Exception
    {
        JsonObject dwell = (JsonObject) get(PhaseFormulas.PHASE_DWELL, new JsonObject().put("issue", id("PROJ-2")));

        assertEquals("review", dwell.getJsonObject("current").getString("phase"));
        assertTrue(dwell.getJsonObject("current").getDouble("days") >= 5.0, dwell.encode());

        JsonObject bottleneck = dwell.getJsonObject("bottleneck");

        assertEquals("Review wait", bottleneck.getString("flag"));
        assertEquals(2, bottleneck.getInteger("threshold"));
        assertEquals("High", bottleneck.getString("severity"), "past 2 × the threshold");

        // work.issue carries the same phase, and its flags show Review wait instead of Stale
        JsonObject issue = (JsonObject) get(WorkloadFormulas.ISSUE, new JsonObject().put("issue", id("PROJ-2")));

        assertEquals("Review wait", issue.getJsonObject("phase").getJsonObject("bottleneck").getString("flag"));
        assertTrue(hasFlag(issue.getJsonArray("flags"), "Review wait"), issue.getJsonArray("flags").encode());
        assertFalse(hasFlag(issue.getJsonArray("flags"), "Stale"), issue.getJsonArray("flags").encode());
    }

    @Test
    void anIssueWithNoTransitionHasNoHistory() throws Exception
    {
        JsonObject dwell = (JsonObject) get(PhaseFormulas.PHASE_DWELL, new JsonObject().put("issue", id("PROJ-3")));

        assertFalse(dwell.getBoolean("hasHistory"));
        assertTrue(dwell.getJsonObject("phases").isEmpty());
    }

    @Test
    void theTeamCardAveragesDoneIssuesWithHistoryAndListsTheStalledOnes() throws Exception
    {
        JsonObject card = (JsonObject) get(PhaseFormulas.PHASE_BOTTLENECKS,
                new JsonObject().put("people", personA).put("period", "m:2026-09"));

        assertEquals("m:2026-09", card.getJsonObject("period").getString("key"));

        // only PROJ-1: the person's seed issues done in September record no move to Done
        JsonObject averages = card.getJsonObject("averages");

        assertEquals(1, averages.getInteger("n"), averages.encode());
        assertEquals(1.0, averages.getJsonObject("phases").getJsonObject("dev").getDouble("days"));
        assertEquals(1.5, averages.getJsonObject("phases").getJsonObject("review").getDouble("days"));
        assertEquals(2.5, averages.getJsonObject("phases").getJsonObject("qa").getDouble("days"));

        JsonObject stalled = card.getJsonObject("stalled");

        assertEquals(1, stalled.getInteger("total"), stalled.encode());

        JsonObject row = stalled.getJsonArray("items").getJsonObject(0);

        assertEquals("PROJ-2", row.getString("key"));
        assertEquals(personA, row.getString("assigneeId"));
        assertEquals("review", row.getString("phase"));
        assertEquals("Review wait", row.getString("flag"));
        assertEquals("High", row.getString("severity"));
    }

    // ------------------------------------------------------------------ helpers

    /** A formula's value from a fresh {@link CalcService}, so nothing is cached. */
    private static Object get(String formula, JsonObject params) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return ResultGuard.unguard(TestApi.await(calc.get(formula, params)));
    }

    private static String id(String key) throws Exception
    {
        return api.queryOne("SELECT id::text AS id FROM issues WHERE key = '" + key + "'").getString("id");
    }

    private static double hours(JsonObject phases, String phase)
    {
        return phases.getJsonObject(phase).getDouble("hours");
    }

    private static boolean hasFlag(JsonArray flags, String label)
    {
        return flags.stream().anyMatch(f -> label.equals(((JsonArray) f).getString(1)));
    }

    private static void issue(String key, String status, String statusName, boolean waiting) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, status_name, waiting, source, external_id, synced_at) VALUES ('" + key
                + "', 'Live issue " + key + "', '" + status + "', '" + statusName + "', " + waiting + ", 'jira', '" + key
                + "', now())");
    }

    private static void created(String key, String at) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, actor_name, summary, source, external_id, synced_at)"
                + " SELECT id, '" + at + "+05:30', 'created', 'Person A', 'Created', 'jira', '" + key + ":created', now()"
                + " FROM issues WHERE key = '" + key + "'");
    }

    private static void transition(String key, int n, String at, String from, String to) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary,"
                + " source, external_id, synced_at) SELECT id, '" + at + "+05:30', 'transition', 'status', '" + from + "', '" + to
                + "', 'Person A', 'Status → " + to + "', 'jira', '" + key + ":h" + n + "', now() FROM issues WHERE key = '"
                + key + "'");
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
