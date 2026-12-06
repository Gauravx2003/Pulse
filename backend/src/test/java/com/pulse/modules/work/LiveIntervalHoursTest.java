package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.EffortFormulas;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.platform.module.PulseModule;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.2 (change jira-derived-hours): hours from Jira work intervals reach the same per-person, per-day hours
 * as worklogs. In the closed Sprint 42, on a working day D on which Priya already logs seed hours, three live
 * issues hold intervals credited to her Jira account:
 *
 * <ul>
 *   <li>IV-1, Dev D 10:00-18:00 (8 h);</li>
 *   <li>IV-2, QA D 12:00-18:00, overlapping IV-1 (6 h of its own, nothing more for the day), and a cleared Dev
 *       interval (no start);</li>
 *   <li>IV-3, Dev D 10:00-18:00, but IV-3 has a Jira worklog, so time tracking wins and its interval counts
 *       nothing.</li>
 * </ul>
 *
 * <p>Hours logged, days worked and closed-period utilization are the seed's plus 8 h: the sum of both sources,
 * with the overlapping intervals merged, so no day gets 16 or 24 interval hours. On Effort, each issue taken
 * over keeps its own interval hours (IV-1 8 h, IV-2 6 h) and IV-3 its worklog hours for Priya (none).
 *
 * <p>Task 3.3: link-then-read for intervals. An interval credited to a Jira account nobody has linked counts for
 * no one; once the Admin links the account to Priya, her hours logged on Effort and her Effort item hours include
 * it from the next read, with no re-sync and no cache call, and unlinking takes it away again. It uses another
 * working day of the sprint than the first test, so the two never overlap.
 */
class LiveIntervalHoursTest
{

    private static final int PORT = 18_298;

    private static final String TODAY = "2026-09-28";

    private static final String SPRINT = "s:S42";

    private static TestApi api;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), productModules());

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");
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
    void intervalHoursAddToWorklogHoursAndEffortItemsKeepTheirOwnHours() throws Exception
    {
        LocalDate day = workingDaysWithSeedHours().get(0);

        JsonObject before = periodWork();

        assertNotNull(before);

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', 'priya.iv', 'priya.iv', '"
                + priya + "')");

        issue("IV-1");
        issue("IV-2");
        issue("IV-3");

        interval("IV-1|dev", "IV-1", "dev", day + "T10:00:00+05:30", day + "T18:00:00+05:30");
        interval("IV-2|qa", "IV-2", "qa", day + "T12:00:00+05:30", day + "T18:00:00+05:30");
        interval("IV-2|dev", "IV-2", "dev", null, null);
        interval("IV-3|dev", "IV-3", "dev", day + "T10:00:00+05:30", day + "T18:00:00+05:30");

        // IV-3 tracks time in Jira: a worklog by someone else makes the issue take worklogs only
        api.exec("INSERT INTO worklogs (issue_id, work_date, hours, source, external_id, synced_at, account_id)"
                + " SELECT id, '" + day + "', 2, 'jira', 'IV-3-wl', now(), 'someone.else' FROM issues WHERE key = 'IV-3'");

        for (String key : new String[] {"IV-1", "IV-2", "IV-3"})
        {
            takeover(key, day);
        }

        JsonObject after = periodWork();

        // the interval load, weighted (WorkIntervals#effort): IV-1's 2 h and IV-2's 6 h summed, not merged
        double logged = before.getDouble("logged") + 2 + 6;

        assertEquals(logged, after.getDouble("logged"), 0.001, "seed hours plus 8 interval hours: IV-1's same-day 8 h window counts the 2 h default, IV-2's 6 h its duration");
        assertEquals(logged / 8, after.getDouble("daysWorked"), 0.001);
        assertEquals((int) Math.round(logged / (after.getInteger("work") * 8.0) * 100), after.getInteger("cover"));
        assertEquals(after.getInteger("cover"), ((Number) get(WorkloadFormulas.UTILIZATION, params())).intValue(),
                "closed-period utilization reads the same hours");

        JsonArray found = (JsonArray) get(EffortFormulas.DETECTED, params());

        assertEquals(2.0, hoursOf(found, "IV-1"), 0.001, "IV-1's own weighted interval hours");
        assertEquals(6.0, hoursOf(found, "IV-2"), 0.001, "IV-2's own interval hours, before the merge with IV-1");
        assertEquals(0.0, hoursOf(found, "IV-3"), 0.001, "IV-3 tracks time in Jira: Priya has no worklog on it");

        // the drawer's Logged and Estimate → Logged: no worklog, so the issue's own interval hours
        TestApi.Session admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        JsonObject iv1 = ok(api.get("/api/v1/work/issues/IV-1", admin));

        assertEquals(2.0, iv1.getDouble("loggedHours"), 0.001);
        assertEquals("devWindow", iv1.getString("loggedSource"), "no worklogs: the Dev window fallback");
        assertEquals(6.0, ok(api.get("/api/v1/work/issues/IV-2", admin)).getDouble("loggedHours"), 0.001,
                "IV-2's own hours, not the day merged or summed with IV-1");

        // no Jira estimate: Start and End Time (Dev) on one day spanning more than 6 h plan the single-day default
        assertEquals(2.0, ok(api.get("/api/v1/work/issues/IV-1", admin)).getDouble("plannedHours"), 0.001);
        assertFalse(ok(api.get("/api/v1/work/issues/IV-2", admin)).getValue("plannedHours") instanceof Number,
                "IV-2 has no Start Time (Dev): no plan (the empty value, notApplicable)");
    }

    @Test
    void anIntervalOfAnUnmatchedAccountCountsForPriyaOnlyOnceLinked() throws Exception
    {
        LocalDate day = workingDaysWithSeedHours().get(1);

        TestApi.Session admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        String account = api.queryOne("INSERT INTO external_accounts (tool, tool_account_id, login) VALUES ('jira', 'priya.link',"
                + " 'priya.link') RETURNING id::text AS id").getString("id");

        double before = ((JsonObject) get(WorkloadFormulas.PERIOD_WORK, params())).getDouble("logged");

        issue("LT-1", "priya.link");

        interval("LT-1|dev", "LT-1", "dev", day + "T10:00:00+05:30", day + "T14:00:00+05:30", "priya.link");

        takeover("LT-1", day, "priya.link");

        // unmatched: the interval and the take-over count for nobody
        assertEquals(before, effortLogged(admin), 0.001, "unmatched: Priya's hours logged on Effort are unchanged");
        assertTrue(((JsonArray) get(EffortFormulas.DETECTED, params())).stream().map(JsonObject.class::cast)
                .noneMatch(i -> "LT-1".equals(i.getString("ref"))), "unmatched: LT-1 is not Priya's take-over");

        // link: no sync, no cache call; the next read counts it for Priya
        ok(api.put("/api/v1/integrations/accounts/" + account + "/link", admin, new JsonObject().put("personId", priya)));

        assertEquals(before + 4, effortLogged(admin), 0.001, "linked: 4 interval hours on Effort from the next read");
        assertEquals(4.0, hoursOf((JsonArray) get(EffortFormulas.DETECTED, params()), "LT-1"), 0.001,
                "linked: the take-over carries LT-1's interval hours");

        // unlink: back to nobody
        ok(api.delete("/api/v1/integrations/accounts/" + account + "/link", admin));

        assertEquals(before, effortLogged(admin), 0.001, "unlinked: the interval counts for nobody again");
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Priya's hours logged in Sprint 42 on the Effort screen, read through the running server and its cache.
     */
    private static double effortLogged(TestApi.Session session) throws Exception
    {
        return ok(api.get("/api/v1/effort/people/" + priya + "?period=" + SPRINT, session)).getJsonObject("effort")
                .getDouble("logged");
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.body() == null ? new JsonObject() : res.bodyAsJsonObject();
    }

    /**
     * The weekdays of Sprint 42 (7-18 Sep) on which Priya has seed worklog hours and is neither on leave nor on a
     * visit, in date order (at least two).
     */
    private static List<LocalDate> workingDaysWithSeedHours() throws Exception
    {
        JsonArray leave = (JsonArray) get("people.leaveDays", new JsonObject().put("person", priya));

        JsonArray visits = (JsonArray) get("people.visitDays", new JsonObject().put("person", priya));

        JsonArray days = api.sql().queryList("SELECT DISTINCT work_date::text AS day FROM worklogs WHERE person_id = '" + priya
                + "'::uuid AND work_date BETWEEN '2026-09-08' AND '2026-09-18' AND hours > 0 ORDER BY 1").toCompletionStage()
                .toCompletableFuture().get();

        List<LocalDate> out = new ArrayList<>();

        for (Object o : days)
        {
            LocalDate day = LocalDate.parse(((JsonObject) o).getString("day"));

            boolean weekday = day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY;

            boolean onVisit = visits != null && visits.stream().map(JsonObject.class::cast).anyMatch(v ->
                    !day.isBefore(LocalDate.parse(v.getString("from"))) && !day.isAfter(LocalDate.parse(v.getString("to"))));

            if (weekday && (leave == null || !leave.contains(day.toString())) && !onVisit)
            {
                out.add(day);
            }
        }

        assertTrue(out.size() >= 2, "two working days with seed hours in Sprint 42: " + days.encode());

        return out;
    }

    private static JsonObject periodWork() throws Exception
    {
        return (JsonObject) get(WorkloadFormulas.PERIOD_WORK, params());
    }

    private static JsonObject params()
    {
        return new JsonObject().put("person", priya).put("period", SPRINT);
    }

    /**
     * A formula's value from a fresh {@link CalcService}, so nothing is cached.
     */
    private static Object get(String formula, JsonObject params) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return ResultGuard.unguard(TestApi.await(calc.get(formula, params)));
    }

    private static double hoursOf(JsonArray items, String key)
    {
        return items.stream().map(JsonObject.class::cast).filter(i -> key.equals(i.getString("ref"))).findFirst()
                .orElseThrow(() -> new AssertionError(key + " not detected: " + items.encode())).getDouble("hours");
    }

    private static void issue(String key) throws Exception
    {
        issue(key, "priya.iv");
    }

    private static void issue(String key, String account) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, source, external_id, synced_at, assignee_account_id) VALUES ('" + key
                + "', 'Live issue " + key + "', 'In Progress', 'jira', '" + key + "', now(), '" + account + "')");
    }

    private static void interval(String externalId, String key, String kind, String start, String end) throws Exception
    {
        interval(externalId, key, kind, start, end, "priya.iv");
    }

    private static void interval(String externalId, String key, String kind, String start, String end, String account)
            throws Exception
    {
        // the End field is also the deadline (deadline_at, V299), as the connector writes it
        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, deadline_at, end_source, account_id, source,"
                + " external_id, synced_at) SELECT id, '" + kind + "', " + quoted(start) + ", " + quoted(end) + ", " + quoted(end) + ", "
                + (start == null ? "NULL" : "'field'") + ", '" + account + "', 'jira', '" + externalId + "', now() FROM issues WHERE key = '"
                + key + "'");
    }

    private static int takeovers;

    /** The assignee changed to Priya's Jira account on {@code day} from 09:00, after the sprint started. */
    private static void takeover(String key, LocalDate day) throws Exception
    {
        takeover(key, day, "priya.iv");
    }

    /**
     * Started first (a takeover is a reassignment while In Progress), and 5 minutes after the previous one, so the
     * fixture's takeovers are not a bulk edit (change culture-data-coverage).
     */
    private static void takeover(String key, LocalDate day, String account) throws Exception
    {
        String at = java.time.LocalTime.of(9, 0).plusMinutes(5L * takeovers++).toString();

        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at) SELECT id, '" + day + " 08:00+05:30', 'transition', 'status', 'To Do', 'In Progress',"
                + " 'Arjun M', 'Status → In Progress', 'jira', '" + key + ":started', now() FROM issues WHERE key = '" + key + "'");

        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + day + " " + at + "+05:30', 'assignee_change', 'assignee',"
                + " 'arjun.m', '" + account + "', 'Rahul Verma', 'Assignee → Priya', 'jira', '" + key + ":takeover', now(), 'rahul.v'"
                + " FROM issues WHERE key = '" + key + "'");
    }

    private static String quoted(String value)
    {
        return value == null ? "NULL" : "'" + value + "'";
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
