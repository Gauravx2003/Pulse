package com.pulse.modules.work;

import com.pulse.modules.connectors.jira.JiraMapperAccess;
import com.pulse.platform.ingest.IngestService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change jira-future-sprints, "Active sprint override": a team that never starts sprints in Jira has an Admin or
 * Manager mark the running sprint active in Pulse with its window. It then is the active sprint everywhere (Team
 * utilization's live view and daily heatmap, Work items' live signals, Overview, the Action center forecast), a sync
 * that has no dates for it keeps the window and never demotes it, and setting another sprint or clearing the override
 * puts the dates Pulse wrote back as they were.
 *
 * <p>Today is Monday 28 Sep; seed sprint S43 (21 Sep – 2 Oct) is dated. Jira sprints J900 and J901 have no dates.
 * Priya's JIRA-911 has been In Progress since 14 Sep with no activity, JIRA-912 is To Do and due on 25 Sep.
 */
class ActiveSprintTest
{

    private static final int PORT = 18_425;

    private static final String TODAY = "2026-09-28";

    private static TestApi api;

    private static TestApi.Session admin;

    private static TestApi.Session manager;

    private static TestApi.Session employee;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("http.userPerMinute", 100_000)
                .put("calc.closePeriods", false), productModules());

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        manager = RoleMatrix.session(api, RoleMatrix.MANAGER);

        employee = RoleMatrix.session(api, RoleMatrix.EMPLOYEE);

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        String j900 = sprint("900", "ObserveOps 10.0.3");

        sprint("901", "ObserveOps 10.0.4");

        api.exec("INSERT INTO issues (key, summary, status, sprint_id, remaining_hours, started_on, source, external_id, synced_at,"
                + " assignee_id, created_at) VALUES ('JIRA-911', 'Planned work', 'In Progress', '" + j900 + "', 12, '2026-09-14', 'jira',"
                + " 'JIRA-911', now(), '" + priya + "', '2026-09-10')");

        api.exec("INSERT INTO issues (key, summary, status, sprint_id, remaining_hours, due_on, source, external_id, synced_at,"
                + " assignee_id, created_at) VALUES ('JIRA-912', 'Due last week', 'To Do', '" + j900 + "', 6, '2026-09-25', 'jira',"
                + " 'JIRA-912', now(), '" + priya + "', '2026-09-10')");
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
    void theSprintSetActiveInPulseIsTheActiveSprintEverywhereAndSurvivesASync() throws Exception
    {
        JsonObject before = ok(api.get("/api/v1/work/sprints", manager));

        assertEquals("s:S43", before.getString("active"));
        assertTrue(absent(before.getValue("override")));
        assertEquals("2026-09-28", before.getJsonObject("defaults").getString("startsOn"));
        assertEquals("2026-10-09", before.getJsonObject("defaults").getString("endsOn"), "ten working days");

        // validation: an unknown sprint, a window backwards or longer than six weeks; an employee may not
        assertEquals(404, api.put("/api/v1/work/sprints/J999/active", manager, window("2026-09-21", "2026-10-02")).statusCode());
        assertEquals(422, api.put("/api/v1/work/sprints/J900/active", manager, window("2026-10-02", "2026-09-21")).statusCode());
        assertEquals(422, api.put("/api/v1/work/sprints/J900/active", manager, window("2026-09-21", "2026-11-13")).statusCode());
        assertEquals(403, api.put("/api/v1/work/sprints/J900/active", employee, window("2026-09-21", "2026-10-02")).statusCode());

        JsonObject set = ok(api.put("/api/v1/work/sprints/J900/active", manager, window("2026-09-21", "2026-10-02")));

        assertEquals("s:J900", set.getString("active"), "the sprint set in Pulse wins over the dated S43");
        assertEquals("J900", set.getJsonObject("override").getString("key"));
        assertNotNull(set.getJsonObject("override").getString("updatedBy"));
        assertNotNull(set.getJsonObject("override").getValue("updatedAt"));

        assertLive();

        // a sync: Jira still has no dates and says future; the window and the override stay
        sync("900", "ObserveOps 10.0.3 renamed");

        JsonObject row = api.queryOne("SELECT name, state, starts_on::text AS s, work_ends_on::text AS e, is_manual_active AS m"
                + " FROM sprints WHERE key = 'J900'");

        assertEquals("ObserveOps 10.0.3 renamed", row.getString("name"), "the sync did write the sprint");
        assertEquals("future", row.getString("state"));
        assertEquals("2026-09-21", row.getString("s"));
        assertEquals("2026-10-02", row.getString("e"));
        assertTrue(row.getBoolean("m"));

        assertEquals("s:J900", ok(api.get("/api/v1/work/sprints", manager)).getString("active"), "never demoted to future");

        // another sprint from today: J900 keeps 21–27 Sep as its history
        JsonObject next = ok(api.put("/api/v1/work/sprints/J901/active", admin, window("2026-09-28", "2026-10-09")));

        assertEquals("s:J901", next.getString("active"));

        row = api.queryOne("SELECT starts_on::text AS s, work_ends_on::text AS e, ends_on::text AS t, is_manual_active AS m"
                + " FROM sprints WHERE key = 'J900'");

        assertFalse(row.getBoolean("m"));
        assertEquals("2026-09-21", row.getString("s"));
        assertEquals("2026-09-27", row.getString("e"));
        assertEquals("2026-09-27", row.getString("t"));
        assertEquals(1, api.queryOne("SELECT count(*)::int AS n FROM sprints WHERE is_manual_active").getInteger("n"));

        // cleared: J901 started today, so it has no dates again and S43 is the active sprint
        JsonObject cleared = ok(api.delete("/api/v1/work/sprints/active", manager));

        assertEquals("s:S43", cleared.getString("active"));
        assertTrue(absent(cleared.getValue("override")));
        assertNull(api.queryOne("SELECT starts_on FROM sprints WHERE key = 'J901'").getValue("starts_on"));

        assertEquals(3, api.queryOne("SELECT count(*)::int AS n FROM audit_log WHERE action IN ('sprint.active_set', 'sprint.active_cleared')")
                .getInteger("n"));
    }

    /** J900 is the live sprint on every screen. */
    private static void assertLive() throws Exception
    {
        JsonObject team = ok(api.get("/api/v1/utilization/team", manager));

        assertTrue(team.getBoolean("live"), "Team utilization opens on the live view");
        assertEquals("s:J900", team.getJsonObject("period").getString("key"));
        assertTrue(team.getJsonObject("period").getBoolean("manual"));
        assertFalse(team.getJsonObject("heatmap").getJsonArray("rows").isEmpty(), "the daily heatmap");
        assertEquals("ObserveOps 10.0.3 · 21 Sep – 2 Oct (active)", team.getJsonObject("period").getString("label"));

        JsonObject items = ok(api.get("/api/v1/work/people/" + priya + "/work-items", manager));

        assertTrue(items.getBoolean("live"));
        assertEquals("s:J900", items.getJsonObject("period").getString("key"));

        JsonObject stale = item(items, "JIRA-911");

        assertTrue(flagged(stale, "Stale"), stale.encode());
        assertTrue(flagged(item(items, "JIRA-912"), "Overdue"), item(items, "JIRA-912").encode());

        JsonObject overview = ok(api.get("/api/v1/work/people/" + priya + "/overview", manager));

        assertTrue(overview.getBoolean("live"));

        JsonObject forecast = ok(api.get("/api/v1/action_center/forecast", manager));

        assertEquals("s:J900", forecast.getString("sprint"), forecast.encode());
    }

    // ------------------------------------------------------------------ helpers

    private static String sprint(String id, String name) throws Exception
    {
        return api.queryOne("INSERT INTO sprints (key, number, name, state, source, external_id, synced_at) VALUES ('J" + id
                + "', " + id + ", '" + name + "', 'future', 'jira', '" + id + "', now()) RETURNING id::text AS id").getString("id");
    }

    /** The sprint as the Jira connector writes it when Jira has no dates: no date column. */
    private static void sync(String id, String name) throws Exception
    {
        JsonObject record = JiraMapperAccess.sprintRecord(new JsonObject()
                .put("id", id).put("name", name).put("state", "future"));

        TestApi.await(new IngestService(api.sql()).ingest(new JsonObject().put("source", "jira").put("entities", new JsonArray()
                .add(new JsonObject().put("entity", "sprints").put("records", new JsonArray().add(record))))));
    }

    private static JsonObject window(String from, String to)
    {
        return new JsonObject().put("startsOn", from).put("endsOn", to);
    }

    private static JsonObject item(JsonObject items, String key)
    {
        for (Object o : items.getJsonArray("items"))
        {
            if (key.equals(((JsonObject) o).getString("key")))
            {
                return (JsonObject) o;
            }
        }

        throw new AssertionError("no " + key + " in " + items.getJsonArray("items").encode());
    }

    private static boolean flagged(JsonObject issue, String label)
    {
        return issue.getJsonArray("flags", new JsonArray()).stream().anyMatch(f -> label.equals(((JsonArray) f).getString(1)));
    }

    private static boolean absent(Object value)
    {
        return value == null || value instanceof JsonObject o && o.getBoolean("notApplicable", false);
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
