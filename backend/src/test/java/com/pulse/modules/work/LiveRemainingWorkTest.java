package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.platform.module.PulseModule;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change jira-future-sprints: a team that plans with Start Time (Dev) and End Time (Dev) instead of Jira estimates. An
 * issue without an estimate counts the planned hours of its Dev window as remaining work, weighted by issue type
 * (2 h a working day for a Sub-task or Bug, 3 h for anything else); with End Time (Dev) only, the working days from
 * today to it at the same rate. Overview, Team utilization (people table and heatmap) and the
 * Action center's Sprint forecast read one calculation, so remaining work and utilization match on every screen.
 *
 * <p>Remaining work from a Dev window is what is left of it: planned minus logged, never more than the hours from today
 * to End Time (Dev) or the sprint's end. Once End Time (Dev) has passed, a To Do or In Progress issue still owes its
 * unlogged balance (one day of its own rate when nothing was logged), at most that per working day left in the sprint, and
 * counts as Overdue in the People table; whoever has overdue work is never suggested as free. An issue in QA is no
 * remaining work for its developer and never stale against them. The issue drawer shows the same number.
 *
 * <p>Today is Monday 28 Sep in live sprint S43 (to Friday 9 Oct: nine working days left, 2 Oct is a holiday). Priya gets, none estimated: JIRA-931 (In
 * Progress, Dev window 28–29 Sep), JIRA-932 (To Do Bug, End Time (Dev) Thursday 1 Oct, no Start Time (Dev)), JIRA-933 (Dev
 * window that ended 22 Sep), JIRA-934 (Dev window 28 Sep – 30 Oct, past the sprint) and JIRA-935 (In QA
 * since 1 Sep with 12 h remaining in Jira).
 */
class LiveRemainingWorkTest
{

    private static final int PORT = 18_426;

    private static TestApi api;

    private static TestApi.Session manager;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28").put("http.userPerMinute", 100_000)
                .put("calc.closePeriods", false), productModules());

        manager = RoleMatrix.session(api, RoleMatrix.MANAGER);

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
    void theDevWindowIsRemainingWorkAndEveryScreenReadsTheSameNumbers() throws Exception
    {
        double before = overview().getDouble("remainingHours");

        issue("JIRA-931", "In Progress");
        issue("JIRA-932", "To Do");
        issue("JIRA-933", "In Progress");
        issue("JIRA-934", "In Progress");
        issue("JIRA-935", "In Progress");

        api.exec("UPDATE issues SET issue_type = 'Bug' WHERE key = 'JIRA-932'");
        api.exec("UPDATE issues SET status_name = 'In QA', remaining_hours = 12, started_on = '2026-09-01' WHERE key = 'JIRA-935'");

        interval("JIRA-931", "'2026-09-28 10:00+05:30'", "2026-09-29 19:00+05:30");
        interval("JIRA-932", "NULL", "2026-10-01 19:00+05:30");
        interval("JIRA-933", "'2026-09-14 10:00+05:30'", "2026-09-22 19:00+05:30");
        interval("JIRA-934", "'2026-09-28 10:00+05:30'", "2026-10-30 19:00+05:30");

        CalcService.publish(api.vertx(), CalcService.ALL);

        JsonObject kpis = awaitRemaining(before);

        double focus = kpis.getDouble("focus");

        JsonObject items = ok(api.get("/api/v1/work/people/" + priya + "/work-items", manager));

        double window = remaining(items, "JIRA-931");

        double endOnly = remaining(items, "JIRA-932");

        assertTrue(window > 0 && window <= 2 * 3 && Math.abs(window / 3 - Math.round(window / 3)) < 1e-9,
                "Monday and Tuesday at 3 h a working day, not a focus day each: " + window);
        assertTrue(endOnly > 0 && endOnly <= 4 * 2 && Math.abs(endOnly / 2 - Math.round(endOnly / 2)) < 1e-9,
                "a Bug: her working days from today to Thursday at 2 h: " + endOnly);
        double late = remaining(items, "JIRA-933");

        assertEquals(3, late, 1e-9, "End Time (Dev) passed, nothing logged: one day at its 3 h rate, not a focus day");
        assertTrue(flagged(item(items, "JIRA-933"), "Overdue"));

        double long_ = remaining(items, "JIRA-934");

        JsonObject longDrawer = drawer("JIRA-934");

        assertTrue(long_ > 0 && long_ < longDrawer.getDouble("plannedHours") && long_ <= 9 * 3,
                "only the sprint's part of a month-long window: " + long_ + " of " + longDrawer.getDouble("plannedHours"));

        JsonObject qa = item(items, "JIRA-935");

        assertEquals(0, qa.getDouble("remainingHours"), 1e-9, "in QA: no work left for the developer");
        assertTrue(qa.getJsonArray("flags").stream().noneMatch(f -> "Stale".equals(((io.vertx.core.json.JsonArray) f).getString(1))),
                qa.encode());

        assertEquals(before + window + endOnly + late + long_, kpis.getDouble("remainingHours"), 1e-6,
                "the Work items list adds up to the Overview");

        // the issue drawer: its Remaining tile and Days of work left read the same number
        for (String key : new String[] {"JIRA-931", "JIRA-932", "JIRA-933", "JIRA-934", "JIRA-935"})
        {
            JsonObject drawer = drawer(key);

            assertEquals(remaining(items, key), drawer.getDouble("remainingHours"), 1e-9, key + " Remaining");
            assertEquals(remaining(items, key) / focus, drawer.getJsonObject("checks").getDouble("daysLeft"), 1e-9, key + " Days of work left");
        }

        // Team utilization: the people table and the heatmap's now
        JsonObject team = ok(api.get("/api/v1/utilization/team", manager));

        JsonObject row = row(team, "people", priya);

        assertEquals(kpis.getDouble("workDays"), row.getDouble("work"), 1e-9);
        assertEquals(kpis.getInteger("utilization"), row.getInteger("utilization"));
        assertEquals(kpis.getInteger("utilization"), row(team.getJsonObject("heatmap"), "rows", priya).getInteger("now"));

        long overdue = items.getJsonArray("items").stream().map(o -> (JsonObject) o)
                .filter(i -> ("To Do".equals(i.getString("status")) || "In Progress".equals(i.getString("status")))
                        && !"In QA".equals(i.getString("statusName")) && flagged(i, "Overdue"))
                .count();

        assertTrue(overdue >= 1);
        assertEquals((int) overdue, row.getInteger("overdue"), "the People table's Overdue: her To Do and In Progress issues flagged Overdue");

        JsonObject suggestion = team.getJsonObject("suggestion");

        assertTrue(suggestion == null || suggestion.getBoolean("notApplicable", false)
                        || !priya.equals(suggestion.getJsonObject("to").getString("id")), "never suggested as free: " + suggestion);

        // Action center → Sprint forecast
        JsonObject forecast = row(ok(api.get("/api/v1/action_center/forecast", manager)), "people", priya);

        assertEquals(kpis.getDouble("remainingHours"), forecast.getDouble("remaining"), 1e-6, forecast.encode());
    }

    // ------------------------------------------------------------------ helpers

    /** The Overview KPIs once the published invalidation has reached the cache. */
    private static JsonObject awaitRemaining(double before) throws Exception
    {
        for (int i = 0; i < 50; i++)
        {
            JsonObject kpis = overview();

            if (kpis.getDouble("remainingHours") > before)
            {
                return kpis;
            }

            Thread.sleep(100);
        }

        throw new AssertionError("the new issues never counted");
    }

    private static JsonObject overview() throws Exception
    {
        return ok(api.get("/api/v1/work/people/" + priya + "/overview", manager)).getJsonObject("kpis");
    }

    private static void issue(String key, String status) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, sprint_id, source, external_id, synced_at, assignee_id, created_at)"
                + " SELECT '" + key + "', 'Planned by dates', '" + status + "', s.id, 'jira', '" + key + "', now(), '" + priya
                + "', '2026-09-21' FROM sprints s WHERE s.key = 'S43'");
    }

    /** A Dev interval as the connector writes it; End Time (Dev) is also the deadline. */
    private static void interval(String key, String start, String end) throws Exception
    {
        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, deadline_at, end_source, source, external_id,"
                + " synced_at) SELECT id, 'dev', " + start + ", '" + end + "', '" + end + "', " + ("NULL".equals(start) ? "NULL" : "'field'")
                + ", 'jira', '" + key + ":dev', now() FROM issues WHERE key = '" + key + "'");
    }

    private static double remaining(JsonObject items, String key)
    {
        return item(items, key).getDouble("remainingHours");
    }

    private static JsonObject item(JsonObject items, String key)
    {
        for (Object o : items.getJsonArray("items"))
        {
            JsonObject item = (JsonObject) o;

            if (key.equals(item.getString("key")))
            {
                return item;
            }
        }

        throw new AssertionError("no " + key + " in " + items.getJsonArray("items").encode());
    }

    private static boolean flagged(JsonObject issue, String label)
    {
        return issue.getJsonArray("flags", new io.vertx.core.json.JsonArray()).stream()
                .anyMatch(f -> label.equals(((io.vertx.core.json.JsonArray) f).getString(1)));
    }

    private static JsonObject drawer(String key) throws Exception
    {
        return ok(api.get("/api/v1/work/issues/" + key, manager));
    }

    private static JsonObject row(JsonObject body, String list, String id)
    {
        for (Object o : body.getJsonArray(list))
        {
            if (id.equals(((JsonObject) o).getString("id")))
            {
                return (JsonObject) o;
            }
        }

        throw new AssertionError("no row for " + id + " in " + body.encode());
    }

    private static JsonObject ok(HttpResponse<Buffer> response)
    {
        assertEquals(200, response.statusCode(), response.bodyAsString());

        return response.bodyAsJsonObject();
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
