package com.pulse.modules.work;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 8.2: Overview, Work items and the issue drawer on a real server with the Track 2 demo seed and
 * "today" pinned to 28 Sep 2026: contract tests per role and the scenarios of spec work/work-items (idle
 * across a holiday is a calendar rule, covered in {@code WorkloadTest}; onboarding needs Track 3's
 * {@code people.onboarding} port and is covered in {@code WorkViewFormulasTest}).
 */
class WorkRoutesTest
{

    private static final int PORT = 18_230;

    private static final String API = "/api/v1/work";

    private static TestApi api;

    private static String priya;

    /** Person A (change phase-dwell-time-tracker task 2.1): 2 issues in review, 1 in QA, 4 others, all in Sprint 43. */
    private static String personA;

    private static final String ACCOUNT_A = "person.a.phase";

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress");

        priya = api.queryOne("SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        bottleneckedIssues();
    }

    /**
     * Person A's live issues in the active Sprint 43 for the scenario "Filter bottlenecked": PROJ-21 in Code Review since
     * Tue 22 Sep and PROJ-22 since Wed 23 Sep (Review wait), PROJ-23 In QA since Tue 22 Sep (QA wait), and PROJ-24 to
     * PROJ-27 In Progress, touched by Person A on Fri 25 Sep (no flag).
     */
    private static void bottleneckedIssues() throws Exception
    {
        personA = api.queryOne("INSERT INTO people (name, source, external_id) VALUES ('Person A', 'test', 'phase-a') RETURNING id")
                .getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + ACCOUNT_A + "', '"
                + ACCOUNT_A + "', '" + personA + "')");

        liveIssue("PROJ-21", "In Review", "Code Review", false);
        liveTransition("PROJ-21", 1, "2026-09-21 10:00", "To Do", "In Progress");
        liveTransition("PROJ-21", 2, "2026-09-22 10:00", "In Progress", "Code Review");

        liveIssue("PROJ-22", "In Review", "Code Review", false);
        liveTransition("PROJ-22", 1, "2026-09-21 10:00", "To Do", "In Progress");
        liveTransition("PROJ-22", 2, "2026-09-23 10:00", "In Progress", "Code Review");

        liveIssue("PROJ-23", "In Progress", "In QA", true);
        liveTransition("PROJ-23", 1, "2026-09-21 10:00", "To Do", "In Progress");
        liveTransition("PROJ-23", 2, "2026-09-22 10:00", "In Progress", "In QA");

        for (int n = 24; n <= 27; n++)
        {
            liveIssue("PROJ-" + n, "In Progress", "In Progress", false);
            liveTransition("PROJ-" + n, 1, "2026-09-25 17:00", "To Do", "In Progress");
        }
    }

    private static void liveIssue(String key, String status, String statusName, boolean waiting) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, status_name, waiting, story_points, sprint_id, source, external_id,"
                + " synced_at, assignee_account_id) VALUES ('" + key + "', 'Live issue " + key + "', '" + status + "', '" + statusName
                + "', " + waiting + ", 3, (SELECT id FROM sprints WHERE number = 43), 'jira', '" + key + "', now(), '" + ACCOUNT_A + "')");
    }

    private static void liveTransition(String key, int n, String at, String from, String to) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + at + "+05:30', 'transition', 'status', '" + from + "', '"
                + to + "', 'Person A', 'Status → " + to + "', 'jira', '" + key + ":h" + n + "', now(), '" + ACCOUNT_A
                + "' FROM issues WHERE key = '" + key + "'");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    // ------------------------------------------------------------------ role matrix

    @Test
    void overviewFollowsVisibility() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/people/{person:priya@pulse.demo}/overview", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 403));
    }

    @Test
    void workItemsFollowVisibility() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/people/{person:priya@pulse.demo}/work-items?period=s:S42", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 403));
    }

    @Test
    void aPeersIssueDrawerIsRefused() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/issues/PLAT-2231", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 404));       // the same answer as a missing issue
    }

    // ------------------------------------------------------------------ overview

    @Test
    void theLiveOverviewHasKpisSignalsAndTheIndex() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya + "/overview", RoleMatrix.EMPLOYEE);

        assertTrue(body.getBoolean("live"));
        assertEquals("s:S43", body.getJsonObject("period").getString("key"));
        assertEquals("Priya Shah", body.getJsonObject("person").getString("name"));
        assertEquals("Rahul Nair", body.getJsonObject("person").getString("manager"));

        JsonObject kpis = body.getJsonObject("kpis");

        assertEquals(8, kpis.getInteger("tasks"));
        assertEquals(6.0, kpis.getDouble("focus"), 1e-9);

        JsonArray attention = body.getJsonArray("needsAttention");

        assertFalse(attention.isEmpty());
        assertTrue(attention.stream().allMatch(i -> !((JsonObject) i).getJsonArray("flags").isEmpty()), "only issues with a signal");

        assertEquals(8, body.getJsonObject("utilizationTrend").getJsonArray("sprints").size());
        assertNotNull(body.getJsonObject("index").getValue("value"));
        assertNotNull(body.getJsonObject("bugs"));
    }

    @Test
    void anOverloadedSprintStatesTheDaysOverAndItsBand() throws Exception
    {
        int overloaded = 0;

        for (String person : api.sql().queryList("SELECT id FROM people WHERE source = 'seed'").toCompletionStage().toCompletableFuture().get()
                .stream().map(p -> ((JsonObject) p).getString("id")).toList())
        {
            JsonObject body = get(API + "/people/" + person + "/overview", RoleMatrix.ADMIN);

            JsonObject kpis = body.getJsonObject("kpis");

            JsonObject alert = body.getJsonObject("alert");

            if (kpis.getInteger("utilization") > 100 && !kpis.getBoolean("onboarding"))
            {
                overloaded++;

                assertEquals("overloaded", alert.getString("kind"));
                assertEquals(kpis.getDouble("workDays") - kpis.getInteger("capacity"), alert.getDouble("daysOver"), 1e-9);
                assertEquals(kpis.getInteger("utilization") > 120, alert.getBoolean("critical"));
                assertEquals(kpis.getJsonArray("band"), alert.getJsonArray("band"));
            }
        }

        assertTrue(overloaded > 0, "the seed has an overloaded sprint");
    }

    @Test
    void aReleaseOverviewHasTheReleaseCard() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya + "/overview?period=r:8.3", RoleMatrix.EMPLOYEE);

        assertFalse(body.getBoolean("live"));

        JsonObject release = body.getJsonObject("release");

        assertEquals("8.3", release.getString("key"));
        assertTrue(release.getJsonArray("sprints").contains("s:S43"));
        assertTrue(release.getDouble("teamDone") >= release.getDouble("personDone"));
        assertNotNull(release.getValue("share"));
        assertNotNull(release.getValue("workingDaysLeft"));
    }

    @Test
    void aClosedSprintOverviewHasItsMetrics() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya + "/overview?period=s:S42", RoleMatrix.EMPLOYEE);

        assertFalse(body.getBoolean("live"));
        assertNotNull(body.getJsonObject("metrics").getValue("com"));
        assertEquals(1, body.getJsonArray("sprints").size());
        assertNull(body.getValue("release"));
    }

    // ------------------------------------------------------------------ work items

    @Test
    void filterAndSearchKeepOnlyMatchingStaleIssuesWithCountsOnTheChips() throws Exception
    {
        // two stale issues (PLAT-2217 "SNMP trap parser", PLAT-2271 "... dropped traps"); search matches key or summary, any case
        JsonObject body = get(API + "/people/" + priya + "/work-items?filter=stale&q=snmp", RoleMatrix.EMPLOYEE);

        JsonArray items = body.getJsonArray("items");

        assertEquals(1, items.size(), items.encode());

        JsonObject issue = items.getJsonObject(0);

        assertEquals("PLAT-2217", issue.getString("key"));

        assertTrue(issue.getJsonArray("flags").stream().map(f -> ((JsonArray) f).getString(1))
                .anyMatch(l -> l.equals("Stale") || l.equals("Not started")), issue.encode());

        JsonArray byKey = get(API + "/people/" + priya + "/work-items?filter=stale&q=plat-227", RoleMatrix.EMPLOYEE).getJsonArray("items");

        assertEquals(1, byKey.size(), byKey.encode());
        assertEquals("PLAT-2271", byKey.getJsonObject(0).getString("key"));

        JsonObject chips = body.getJsonObject("chips");

        assertEquals(8, chips.getInteger("all"));
        assertEquals(2, chips.getInteger("stale"));
        assertEquals(chips.getInteger("all"), chips.getInteger("open") + chips.getInteger("done"));
        assertNotNull(body.getJsonObject("dailyLoad").getJsonArray("days"));
    }

    @Test
    void theBottleneckedChipCountsAndListsReviewAndQaWaits() throws Exception
    {
        // spec work/work-items "Filter bottlenecked": 2 Review wait, 1 QA wait and 4 other open issues, in both views
        for (String view : List.of("", "&view=open"))
        {
            JsonObject body = get(API + "/people/" + personA + "/work-items?filter=bottlenecked" + view, RoleMatrix.ADMIN);

            JsonObject chips = body.getJsonObject("chips");

            assertEquals(7, chips.getInteger("all"), view + ": " + chips.encode());
            assertEquals(3, chips.getInteger("bottlenecked"), view + ": " + chips.encode());

            JsonArray items = body.getJsonArray("items");

            assertEquals(List.of("PROJ-21", "PROJ-22", "PROJ-23"), items.stream().map(i -> ((JsonObject) i).getString("key")).sorted()
                    .toList(), view + ": " + items.encode());

            for (Object item : items)
            {
                JsonObject issue = (JsonObject) item;

                String expected = "PROJ-23".equals(issue.getString("key")) ? "QA wait" : "Review wait";

                assertTrue(issue.getJsonArray("flags").stream().anyMatch(f -> expected.equals(((JsonArray) f).getString(1))),
                        issue.encode());
                assertFalse(issue.getJsonArray("flags").stream().anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1))),
                        "judged by the wait, not Stale: " + issue.encode());

                JsonObject bottleneck = issue.getJsonObject("phase").getJsonObject("bottleneck");

                assertEquals(expected, bottleneck.getString("flag"));
                assertTrue(bottleneck.getDouble("days") > 2.0, "working days waited: " + bottleneck.encode());
            }
        }
    }

    @Test
    void historyFiltersAndSprintsForAMonth() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya + "/work-items?period=m:2026-08&filter=done", RoleMatrix.EMPLOYEE);

        assertFalse(body.getBoolean("live"));
        assertTrue(body.getJsonArray("items").stream().allMatch(i -> "Done".equals(((JsonObject) i).getString("status"))));
        assertEquals(body.getJsonObject("chips").getInteger("done"), body.getJsonArray("items").size());
        assertFalse(body.getJsonArray("sprints").isEmpty());
    }

    @Test
    void badFiltersAndPeriodsAreRefused() throws Exception
    {
        HttpResponse<Buffer> filter = api.get(API + "/people/" + priya + "/work-items?filter=nonsense",
                RoleMatrix.session(api, RoleMatrix.EMPLOYEE));

        assertEquals(400, filter.statusCode());
        assertEquals("filter", TestApi.error(filter).getString("field"));

        HttpResponse<Buffer> period = api.get(API + "/people/" + priya + "/overview?period=x:1",
                RoleMatrix.session(api, RoleMatrix.EMPLOYEE));

        assertEquals(400, period.statusCode());
        assertEquals("period", TestApi.error(period).getString("field"));
    }

    // ------------------------------------------------------------------ drawer

    @Test
    void theDrawerShowsTimeChecksAndGreysOutBotAndPlanningEvents() throws Exception
    {
        JsonObject body = get(API + "/issues/PLAT-2271", RoleMatrix.EMPLOYEE);

        JsonObject checks = body.getJsonObject("checks");

        assertTrue(checks.getDouble("loggedShare") < 0.3, checks.encode());
        assertTrue(checks.getBoolean("lowLogged"));
        assertTrue(body.getJsonArray("flags").stream().anyMatch(f -> "Low logged time".equals(((JsonArray) f).getString(1))));
        assertEquals("Priya Shah", body.getJsonObject("assignee").getString("name"));

        JsonArray timeline = body.getJsonArray("timeline");

        assertTrue(timeline.stream().map(e -> (JsonObject) e).anyMatch(e -> e.getBoolean("isBot") && !e.getBoolean("counted")));
        assertTrue(timeline.stream().map(e -> (JsonObject) e).anyMatch(e -> "sprint_change".equals(e.getString("kind")) && !e.getBoolean("counted")));
        assertTrue(timeline.stream().map(e -> (JsonObject) e).anyMatch(e -> e.getBoolean("counted")));

        // a seed issue has only its synthetic "Status → In Progress" event: no phase times
        JsonObject phases = body.getJsonObject("phases");

        assertFalse(phases.getBoolean("hasHistory"), phases.encode());
        assertTrue(phases.getJsonObject("phases").isEmpty(), phases.encode());
    }

    @Test
    void theDrawerReturnsThePhaseBreakdown() throws Exception
    {
        JsonObject phases = get(API + "/issues/PROJ-21", RoleMatrix.ADMIN).getJsonObject("phases");

        assertTrue(phases.getBoolean("hasHistory"), phases.encode());
        assertEquals(8.0, phases.getJsonObject("phases").getJsonObject("dev").getDouble("hours"), "Mon 21 Sep 10:00-18:00");
        assertEquals(1.0, phases.getJsonObject("phases").getJsonObject("dev").getDouble("days"));
        assertTrue(phases.getJsonObject("phases").getJsonObject("review").getDouble("hours") > 0, phases.encode());

        JsonObject current = phases.getJsonObject("current");

        assertEquals("review", current.getString("phase"));
        assertEquals(OffsetDateTime.parse("2026-09-22T10:00+05:30").toInstant(), OffsetDateTime.parse(current.getString("since"))
                .toInstant(), "entered Code Review Tue 22 Sep 10:00 IST");
        assertEquals(current.getDouble("days"), phases.getJsonObject("phases").getJsonObject("review").getDouble("days"));
        assertEquals("Review wait", phases.getJsonObject("bottleneck").getString("flag"));
        assertEquals(2, phases.getJsonObject("bottleneck").getInteger("threshold"));
    }

    private static JsonObject get(String path, String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, RoleMatrix.session(api, email));

        assertEquals(200, res.statusCode(), path + ": " + res.bodyAsString());

        return res.bodyAsJsonObject();
    }
}
