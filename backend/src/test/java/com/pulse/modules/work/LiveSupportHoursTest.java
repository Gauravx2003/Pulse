package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.EffortFormulas;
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
import java.time.DayOfWeek;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.2 (change bugs-support-live-redesign, spec work/bugs-support "Support hours", scenario "No worklog"): a
 * resolved Jira Support issue with no worklog takes its hours from its assignee's work intervals, and Bugs &amp;
 * support ({@code work.bugStats}), Effort ({@code work.extraDetected}) and Team utilization
 * ({@code work.periodWork}, the hours utilization reads) show the same hours for it.
 *
 * <p>Anonymized fixture: Person A is a seeded person linked to the Jira account {@code person.a}; the ticket is
 * {@code PROJ-1}, in no sprint, assigned (not self-picked), on a weekday of Sprint 42.
 */
class LiveSupportHoursTest
{

    private static final int PORT = 18_438;

    private static final String TODAY = "2026-09-28";

    private static final String SPRINT = "s:S42";

    private static TestApi api;

    private static String personA;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), productModules());

        personA = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' ORDER BY external_id LIMIT 1").getString("id");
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
    void noWorklogGivesTheSameIntervalHoursInBugsEffortAndUtilization() throws Exception
    {
        LocalDate day = weekdayOfSprint42();

        JsonObject stats = (JsonObject) get(WorkloadFormulas.BUG_STATS, params());

        double loggedBefore = ((JsonObject) get(WorkloadFormulas.PERIOD_WORK, params())).getDouble("logged");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', 'person.a', 'person.a', '"
                + personA + "')");

        api.exec("INSERT INTO issues (key, summary, issue_type, status, source, external_id, synced_at, assignee_account_id, resolved_on)"
                + " VALUES ('PROJ-1', 'Customer X | Agent restart', 'Support', 'Done', 'jira', 'PROJ-1', now(), 'person.a', '" + day + "')");

        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, end_source, account_id, source, external_id,"
                + " synced_at) SELECT id, 'dev', '" + day + "T11:00:00+05:30', '" + day + "T17:00:00+05:30', 'field', 'person.a', 'jira',"
                + " 'PROJ-1|dev', now() FROM issues WHERE key = 'PROJ-1'");

        api.exec("INSERT INTO support_tickets (key, title, customer, priority, how_taken, hours, status, opened_on, resolved_on, source,"
                + " external_id, synced_at, person_account_id, self_picked, sprint_planned) VALUES ('PROJ-1', 'Customer X | Agent restart',"
                + " 'Customer X', 'Medium', 'Assigned', NULL, 'Resolved', '" + day + "', '" + day + "', 'jira', 'PROJ-1', now(), 'person.a',"
                + " false, false)");

        JsonArray tickets = (JsonArray) get(WorkloadFormulas.SUPPORT_TICKETS, new JsonObject().put("person", personA));

        JsonObject ticket = tickets.stream().map(JsonObject.class::cast).filter(t -> "PROJ-1".equals(t.getString("key"))).findFirst()
                .orElseThrow(() -> new AssertionError("PROJ-1 is Person A's ticket: " + tickets.encode()));

        double hours = ticket.getDouble("hours");

        assertTrue(hours > 0, "the interval hours stand in for the missing worklog");

        JsonObject after = (JsonObject) get(WorkloadFormulas.BUG_STATS, params());

        assertEquals(stats.getDouble("supH") + hours, after.getDouble("supH"), 0.001, "Bugs & support");
        assertEquals(stats.getInteger("supM") + 1, after.getInteger("supM"));

        JsonObject item = ((JsonArray) get(EffortFormulas.DETECTED, params())).stream().map(JsonObject.class::cast)
                .filter(i -> "PROJ-1".equals(i.getString("ref"))).findFirst()
                .orElseThrow(() -> new AssertionError("an extra support ticket: in no sprint and resolved in the period"));

        assertEquals("support", item.getString("kind"));
        assertEquals(hours, item.getDouble("hours"), 0.001, "Effort");
        assertEquals(1.0, item.getDouble("points"), 0.001);

        assertEquals(loggedBefore + hours, ((JsonObject) get(WorkloadFormulas.PERIOD_WORK, params())).getDouble("logged"), 0.001,
                "Team utilization reads the same hours");

        // with a worklog-backed time spent, the tool's hours win
        api.exec("UPDATE support_tickets SET hours = 1.5 WHERE external_id = 'PROJ-1'");

        assertEquals(1.5, ((JsonArray) get(WorkloadFormulas.SUPPORT_TICKETS, new JsonObject().put("person", personA))).stream()
                .map(JsonObject.class::cast).filter(t -> "PROJ-1".equals(t.getString("key"))).findFirst().orElseThrow().getDouble("hours"),
                0.001);

        assertNull(ticket.getValue("csat"), "a Jira ticket has no CSAT");
    }

    // ------------------------------------------------------------------ helpers

    /** A weekday of Sprint 42 (7-18 Sep) that is not on Person A's leave or a visit. */
    private static LocalDate weekdayOfSprint42() throws Exception
    {
        JsonArray leave = (JsonArray) get("people.leaveDays", new JsonObject().put("person", personA));

        JsonArray visits = (JsonArray) get("people.visitDays", new JsonObject().put("person", personA));

        for (LocalDate day = LocalDate.parse("2026-09-08"); !day.isAfter(LocalDate.parse("2026-09-18")); day = day.plusDays(1))
        {
            LocalDate d = day;

            boolean weekday = d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;

            boolean onVisit = visits != null && visits.stream().map(JsonObject.class::cast).anyMatch(v ->
                    !d.isBefore(LocalDate.parse(v.getString("from"))) && !d.isAfter(LocalDate.parse(v.getString("to"))));

            if (weekday && (leave == null || !leave.contains(d.toString())) && !onVisit)
            {
                return d;
            }
        }

        throw new AssertionError("no free weekday in Sprint 42");
    }

    private static JsonObject params()
    {
        return new JsonObject().put("person", personA).put("period", SPRINT);
    }

    /** A formula's value from a fresh {@link CalcService}, so nothing is cached. */
    private static Object get(String formula, JsonObject params) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return ResultGuard.unguard(TestApi.await(calc.get(formula, params)));
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
