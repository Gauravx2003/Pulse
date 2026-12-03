package com.pulse.modules.work;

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
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change jira-future-sprints: a planned sprint (a Jira future sprint without dates) shows each person's planned
 * load, open work over capacity in the sprint's default two-week window, in place of logged utilization, on Team
 * utilization, Overview and Work items alike, and lists its issues that count for no person.
 *
 * <p>Planned sprint J900 holds five live issues: Priya's JIRA-901 (30 h remaining), JIRA-902 (30 h) and JIRA-903
 * (done), JIRA-904 assigned to a Jira account nobody links, and JIRA-905 with no assignee.
 */
class PlannedSprintTest
{

    private static final int PORT = 18_424;

    private static final String TODAY = "2026-09-28";

    private static final String PERIOD = "s:J900";

    private static TestApi api;

    private static TestApi.Session admin;

    private static TestApi.Session manager;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("http.userPerMinute", 100_000)
                .put("calc.closePeriods", false), productModules());

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        manager = RoleMatrix.session(api, RoleMatrix.MANAGER);

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        String sprint = api.queryOne("INSERT INTO sprints (key, number, name, state, source, external_id, synced_at)"
                + " VALUES ('J900', 900, 'ObserveOps 10.0.3', 'future', 'jira', '900', now()) RETURNING id::text AS id").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, is_bot) VALUES ('jira', 'ghost.plan', 'ghost.plan', false)");

        live("JIRA-901", "To Do", sprint, priya, null, 30);
        live("JIRA-902", "In Progress", sprint, priya, null, 30);
        live("JIRA-903", "Done", sprint, priya, null, 0);
        live("JIRA-904", "To Do", sprint, null, "ghost.plan", 8);
        live("JIRA-905", "To Do", sprint, null, null, 4);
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
    void teamUtilizationShowsThePlannedLoadAndTheIssuesOfNoPerson() throws Exception
    {
        JsonObject team = ok(api.get("/api/v1/utilization/team?period=" + PERIOD, manager));

        assertFalse(team.getBoolean("live"));
        assertTrue(team.getBoolean("planned"));
        assertEquals("ObserveOps 10.0.3 (planned)", team.getJsonObject("period").getString("label"));

        JsonObject row = row(team, priya);

        int capacity = row.getInteger("capacity");

        assertTrue(capacity > 0 && capacity <= 10, "her working days of the default two-week window: " + capacity);
        assertEquals(10.0, row.getDouble("work"), 1e-9, "60 h of open work at 6 focus hours a day; the done issue is no load");
        assertEquals(2, row.getInteger("open"));
        assertEquals((int) Math.round(10.0 / capacity * 100), row.getInteger("utilization"));

        JsonObject kpis = team.getJsonObject("kpis");

        assertTrue(kpis.getBoolean("planned"));
        assertNotNull(kpis.getValue("utilization"), "the team's planned load");
        assertEquals(sumOpen(team) + 2, kpis.getInteger("open"), "the team's open issues and the two of no person");

        JsonObject loose = team.getJsonObject("unassigned");

        assertEquals(2, loose.getInteger("open"), "JIRA-904 (an unlinked account) and JIRA-905 (no assignee)");
        assertEquals(12.0, loose.getDouble("remainingHours"), 1e-9);
        assertTrue(loose.getJsonArray("items").isEmpty(), "a Manager sees only the totals");
        assertEquals(List.of("JIRA-904", "JIRA-905"),
                keys(ok(api.get("/api/v1/utilization/team?period=" + PERIOD, admin)).getJsonObject("unassigned").getJsonArray("items")));
        assertTrue(absent(team.getValue("heatmap")), "nothing logged yet, so no daily heatmap");
    }

    @Test
    void overviewAndWorkItemsShowTheSamePlannedLoad() throws Exception
    {
        int util = row(ok(api.get("/api/v1/utilization/team?period=" + PERIOD, manager)), priya).getInteger("utilization");

        JsonObject overview = ok(api.get("/api/v1/work/people/" + priya + "/overview?period=" + PERIOD, manager));

        assertTrue(overview.getBoolean("planned"));
        assertFalse(overview.getBoolean("live"));
        assertEquals(util, overview.getInteger("utilization"));
        assertEquals(10.0, overview.getJsonObject("plannedLoad").getDouble("work"), 1e-9);
        assertEquals(3, overview.getInteger("issueCount"));

        JsonObject items = ok(api.get("/api/v1/work/people/" + priya + "/work-items?period=" + PERIOD, manager));

        assertTrue(items.getBoolean("planned"));
        assertEquals(util, items.getInteger("utilization"));
        assertEquals(Set.of("JIRA-901", "JIRA-902", "JIRA-903"), Set.copyOf(keys(items.getJsonArray("items"))));
        assertEquals(2, items.getJsonObject("unassigned").getInteger("open"));
        assertTrue(items.getJsonObject("unassigned").getJsonArray("items").isEmpty(), "a Manager sees only the totals");
        assertEquals(List.of("JIRA-904", "JIRA-905"), keys(ok(api.get("/api/v1/work/people/" + priya + "/work-items?period=" + PERIOD,
                admin)).getJsonObject("unassigned").getJsonArray("items")));
    }

    @Test
    void aClosedSprintKeepsLoggedUtilizationAndNoUnassignedList() throws Exception
    {
        JsonObject items = ok(api.get("/api/v1/work/people/" + priya + "/work-items?period=s:S42", manager));

        assertFalse(items.getBoolean("planned"));
        assertTrue(absent(items.getValue("plannedLoad")));
        assertTrue(absent(items.getValue("unassigned")));

        JsonObject team = ok(api.get("/api/v1/utilization/team?period=s:S42", manager));

        assertFalse(team.getBoolean("planned"));
        assertNull(team.getJsonObject("kpis").getValue("planned"));
        assertTrue(absent(team.getValue("unassigned")));
    }

    // ------------------------------------------------------------------ helpers

    private static void live(String key, String status, String sprint, String person, String account, int remaining) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, sprint_id, story_points, remaining_hours, source, external_id,"
                + " synced_at, html_url, assignee_id, assignee_account_id) VALUES ('" + key + "', 'Planned " + key + "', '"
                + status + "', '" + sprint + "', 2, " + remaining + ", 'jira', '" + key + "', now(), 'http://jira.test/browse/"
                + key + "', " + (person == null ? "NULL" : "'" + person + "'") + ", "
                + (account == null ? "NULL" : "'" + account + "'") + ")");
    }

    /** Null, or "not applicable" as the API answers a formula's null. */
    private static boolean absent(Object value)
    {
        return value == null || value instanceof JsonObject o && o.getBoolean("notApplicable", false);
    }

    private static JsonObject row(JsonObject team, String id)
    {
        for (Object o : team.getJsonArray("people"))
        {
            if (id.equals(((JsonObject) o).getString("id")))
            {
                return (JsonObject) o;
            }
        }

        throw new AssertionError("no row for " + id + " in " + team.encode());
    }

    private static int sumOpen(JsonObject team)
    {
        return team.getJsonArray("people").stream().mapToInt(o -> ((JsonObject) o).getInteger("open", 0)).sum();
    }

    private static List<String> keys(JsonArray items)
    {
        return items.stream().map(o -> ((JsonObject) o).getString("key")).toList();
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
