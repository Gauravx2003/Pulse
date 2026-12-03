package com.pulse.modules.bugs;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.EffortFormulas;
import com.pulse.modules.connectors.jira.JiraMapperAccess;
import com.pulse.platform.ingest.IngestService;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live Jira bugs (V390/V392, Jira mapping version 12) on 28 Sep 2026, written by the Jira connector's own batch
 * through IngestService and shown by assignee (change bugs-support-live-redesign). Jira accounts {@code priya.lb}
 * and {@code arjun.lb} are linked to Priya and Arjun.
 *
 * <ul>
 *   <li>LB-CAUSE: a Story assigned to Priya, which LB-1 and LB-2 link as their cause (the link is not used).</li>
 *   <li>LB-1: a High Bug labelled PROD, moved from unassigned to himself and fixed by Arjun, reopened once: a
 *       self-picked fix.</li>
 *   <li>LB-2: a Bug In Progress with Priya: open, assigned to her.</li>
 *   <li>LB-3: an open Bug nobody is assigned to: anyone may pick it up.</li>
 *   <li>LB-4: an open Bug assigned in Jira to a user no person is linked to (another team): not in the pool.</li>
 *   <li>LB-5: an open Bug that Arjun is fixing.</li>
 *   <li>LB-SUB: a Sub-task labelled bug: sprint work only.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveBugsTest
{

    private static final int PORT = 18_437;

    private static final String TODAY = "2026-09-28";

    private static final String BASE = "http://jira.test";

    private static final String CAUSES = "causes";

    private static TestApi api;

    private static String priya;

    private static String arjun;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY), "work", "pull_requests", "bugs", "effort", "progress");

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        arjun = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'am'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES "
                + "('jira', 'priya.lb', 'priya.lb', '" + priya + "'), ('jira', 'arjun.lb', 'arjun.lb', '" + arjun + "')");

        sync(issues("Login fails on SSO"));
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
    void everyBugIsABugRowAndStaysSprintWork() throws Exception
    {
        assertEquals(5, api.count("SELECT count(*) FROM bugs WHERE source = 'jira'"), "LB-1 to LB-5");
        assertEquals(0, api.count("SELECT count(*) FROM bugs WHERE key = 'LB-SUB'"), "a sub-task is no bug");
        assertEquals(7, api.count("SELECT count(*) FROM issues_with_assignee WHERE source = 'jira'"), "all of them stay issues");

        JsonObject fixed = bug("LB-1");

        assertEquals("Resolved", fixed.getString("status"));
        assertEquals("High", fixed.getString("severity"));
        assertEquals("Production", fixed.getString("environment"));
        assertEquals(arjun, fixed.getString("fixer"));
        assertTrue(fixed.getBoolean("fixed"));
        assertTrue(fixed.getBoolean("selfPicked"), "Arjun moved it from unassigned to himself");
        assertTrue(fixed.getBoolean("proactive"), "a self-picked fix");
        assertEquals("Caused by LB-CAUSE", fixed.getString("ref"));
        assertEquals(1, fixed.getInteger("reopens"));

        JsonObject mine = bug("LB-2");

        assertEquals("In Progress", mine.getString("status"));
        assertEquals("Staging", mine.getString("environment"));
        assertEquals(priya, mine.getString("assignee"));
        assertFalse(mine.getBoolean("proactive"));

        JsonObject unlinked = bug("LB-3");

        assertEquals("Open", unlinked.getString("status"));
        assertNull(unlinked.getValue("assignee"), "nobody has it");
        assertEquals(1, api.count("SELECT count(*) FROM issues WHERE key = 'LB-1' AND reopened"), "the reopen rate reads it");
    }

    @Test
    @Order(2)
    void bugsAndSupportListTheLiveBugsByAssignee() throws Exception
    {
        JsonObject her = get("/api/v1/bugs/people/" + priya, RoleMatrix.EMPLOYEE);

        assertTrue(keys(her.getJsonArray("open")).contains("LB-2"), "assigned to her");
        assertFalse(keys(her.getJsonArray("open")).contains("LB-1"), "resolved, and Arjun's");

        JsonObject his = get("/api/v1/bugs/people/" + arjun, RoleMatrix.PEER);

        assertTrue(keys(his.getJsonArray("open")).contains("LB-5"));
        assertTrue(keys(his.getJsonArray("toPickUp")).contains("LB-3"), "nobody is assigned");
        assertFalse(keys(his.getJsonArray("toPickUp")).contains("LB-4"), "assigned in Jira to someone outside Pulse");
        assertFalse(keys(his.getJsonArray("toPickUp")).contains("LB-5"), "being fixed");
        assertFalse(keys(his.getJsonArray("toPickUp")).contains("LB-2"), "Priya has it");

        JsonObject stats = his.getJsonObject("stats");

        assertTrue(stats.getInteger("resolved") >= 1, "LB-1 fixed this quarter");
        assertTrue(stats.getInteger("selfPicked") >= 1);
        assertTrue(stats.getInteger("prod") >= 1, "labelled PROD");
        assertTrue(stats.getInteger("reopened") >= 1, "reopened once");
    }

    @Test
    @Order(3)
    void theTeamTabShowsTheUnassignedBugs() throws Exception
    {
        JsonObject team = get("/api/v1/bugs/team?period=m:2026-09", RoleMatrix.MANAGER);

        List<String> unassigned = keys(team.getJsonArray("unassigned"));

        assertTrue(unassigned.contains("LB-3"), "nobody's: " + unassigned);
        assertFalse(unassigned.contains("LB-4"), "another team's");
        assertFalse(unassigned.contains("LB-5"), "Arjun has it");

        JsonObject kpis = team.getJsonObject("kpis");

        int assigned = team.getJsonArray("people").stream().mapToInt(p -> ((JsonObject) p).getJsonObject("stats").getInteger("open")).sum();

        assertEquals(assigned + kpis.getInteger("unassigned"), kpis.getInteger("openBugs"));
        assertEquals(unassigned.size(), kpis.getInteger("unassigned"));
    }

    @Test
    @Order(3)
    void aSyncedProactiveFixAwaitsTheManagerAtOneAndAHalfPoints() throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        JsonArray detected = (JsonArray) ResultGuard.unguard(TestApi.await(calc.get(EffortFormulas.DETECTED,
                new JsonObject().put("person", arjun).put("period", "m:2026-09"))));

        JsonObject item = detected.stream().map(JsonObject.class::cast)
                .filter(i -> "proactivefix".equals(i.getString("kind")) && "LB-1".equals(i.getString("ref")))
                .findFirst().orElseThrow(() -> new AssertionError("no proactive fix of LB-1 in " + detected.encode()));

        assertEquals("proactivefix:LB-1:" + arjun, item.getString("detectionKey"), "the key a fix resolved in Pulse uses");
        assertEquals(1.5, ((Number) item.getValue("points")).doubleValue());
    }

    @Test
    @Order(4)
    void pickingUpAnUnassignedLiveBugIsSelfPicked() throws Exception
    {
        HttpResponse<Buffer> taken = post("/api/v1/bugs/items/LB-3/pick-up", RoleMatrix.EMPLOYEE, new JsonObject());

        assertEquals(200, taken.statusCode(), taken.bodyAsString());

        JsonObject bug = api.queryOne("SELECT assignee_id::text AS assignee, proactive, self_picked, assigned FROM bugs_current WHERE key = 'LB-3'");

        assertEquals(priya, bug.getString("assignee"));
        assertTrue(bug.getBoolean("self_picked"), "picked from the pool");
        assertTrue(bug.getBoolean("assigned"));

        HttpResponse<Buffer> outsider = post("/api/v1/bugs/items/LB-4/pick-up", RoleMatrix.EMPLOYEE, new JsonObject());

        assertEquals(409, outsider.statusCode(), "someone outside Pulse has it");
        assertEquals("already_assigned", TestApi.error(outsider).getString("code"));

        assertEquals(409, post("/api/v1/bugs/items/LB-5/pick-up", RoleMatrix.EMPLOYEE, new JsonObject()).statusCode(), "Arjun has it");
    }

    @Test
    @Order(5)
    void theNextSyncUpdatesTheSameRowAndKeepsThePickUp() throws Exception
    {
        String id = bug("LB-2").getString("id");

        sync(issues("Login fails on SSO (renamed in Jira)"));

        assertEquals(id, bug("LB-2").getString("id"), "the sync updates the same row");
        assertEquals("Login fails on SSO (renamed in Jira)",
                api.queryOne("SELECT title FROM bugs WHERE key = 'LB-2'").getString("title"));
        assertEquals(priya, bug("LB-3").getString("assignee"), "Pulse's pick-up stays over the unassigned Jira bug");

        HttpResponse<Buffer> resolved = post("/api/v1/bugs/items/LB-3/resolve", RoleMatrix.EMPLOYEE, new JsonObject());

        assertEquals(200, resolved.statusCode(), resolved.bodyAsString());
        assertTrue(resolved.bodyAsJsonObject().getBoolean("pendingItem"), "a self-picked fix: Proactive fix item");
    }

    @Test
    @Order(6)
    void aBugRetypedInJiraLeavesBugs() throws Exception
    {
        JsonArray retyped = issues("Login fails on SSO");

        retyped.stream().map(JsonObject.class::cast).filter(h -> "LB-3".equals(h.getString("key")))
                .forEach(h -> h.getJsonObject("fields").getJsonObject("issuetype").put("name", "Story"));

        sync(retyped);

        assertEquals(0, api.count("SELECT count(*) FROM bugs_current WHERE key = 'LB-3'"));
        assertEquals(1, api.count("SELECT count(*) FROM issues WHERE key = 'LB-3'"));
    }

    // ------------------------------------------------------------------ data

    private static JsonArray issues(String lb2Title)
    {
        JsonObject causedBy = new JsonObject().put("name", "Cause").put("inward", "is caused by").put("outward", CAUSES);

        JsonArray link = new JsonArray().add(new JsonObject().put("type", causedBy)
                .put("inwardIssue", new JsonObject().put("key", "LB-CAUSE")));

        JsonObject lb1 = hit("LB-1", "Bug", "Webhook retries twice", "Done", "done", "arjun.lb", "2026-09-18T10:00:00.000+0530");

        lb1.getJsonObject("fields").put("priority", new JsonObject().put("name", "High"))
                .put("labels", new JsonArray().add("PROD")).put("issuelinks", link.copy())
                .put("resolutiondate", "2026-09-21T16:00:00.000+0530");

        lb1.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(change("1", "2026-09-19T11:00:00.000+0530", "arjun.lb",
                        new JsonObject().put("field", "assignee").put("from", null).put("to", "arjun.lb").put("toString", "Arjun")))
                .add(change("2", "2026-09-20T11:00:00.000+0530", "arjun.lb", status("In QA", "Done")))
                .add(change("3", "2026-09-20T15:00:00.000+0530", "qa.lb", status("Done", "In Progress")))
                .add(change("4", "2026-09-21T16:00:00.000+0530", "arjun.lb", status("In QA", "Done")))));

        JsonObject lb2 = hit("LB-2", "Bug", lb2Title, "In Progress", "indeterminate", "priya.lb", "2026-09-22T10:00:00.000+0530");

        lb2.getJsonObject("fields").put("issuelinks", link.copy());

        JsonObject sub = hit("LB-SUB", "Sub-task", "Fix the bug label", "To Do", "new", "priya.lb", "2026-09-22T10:00:00.000+0530");

        sub.getJsonObject("fields").put("labels", new JsonArray().add("bug")).getJsonObject("issuetype").put("subtask", true);

        return new JsonArray()
                .add(hit("LB-CAUSE", "Story", "SSO login", "Done", "done", "priya.lb", "2026-09-01T10:00:00.000+0530"))
                .add(lb1)
                .add(lb2)
                .add(hit("LB-3", "Bug", "Typo on the help page", "To Do", "new", null, "2026-09-23T10:00:00.000+0530"))
                .add(hit("LB-4", "Bug", "Export misses a column", "To Do", "new", "outsider.lb", "2026-09-23T11:00:00.000+0530"))
                .add(hit("LB-5", "Bug", "Chart legend overlaps", "In Progress", "indeterminate", "arjun.lb", "2026-09-24T10:00:00.000+0530"))
                .add(sub);
    }

    private static JsonObject hit(String key, String type, String summary, String status, String category, String assignee,
                                  String created)
    {
        JsonObject fields = new JsonObject()
                .put("summary", summary)
                .put("issuetype", new JsonObject().put("name", type))
                .put("status", new JsonObject().put("name", status).put("statusCategory", new JsonObject().put("key", category)))
                .put("created", created)
                .put("updated", "2026-09-25T10:00:00.000+0530");

        if (assignee != null)
        {
            fields.put("assignee", new JsonObject().put("name", assignee).put("displayName", assignee));
        }

        return new JsonObject().put("key", key).put("fields", fields);
    }

    private static JsonObject change(String id, String at, String author, JsonObject item)
    {
        return new JsonObject().put("id", id).put("created", at).put("author", new JsonObject().put("name", author))
                .put("items", new JsonArray().add(item));
    }

    private static JsonObject status(String from, String to)
    {
        return new JsonObject().put("field", "status").put("fromString", from).put("toString", to);
    }

    // ------------------------------------------------------------------ helpers

    private static void sync(JsonArray issues) throws Exception
    {
        TestApi.await(new IngestService(api.sql()).ingest(JiraMapperAccess.batch(new JsonObject(), BASE, issues)));

        api.vertx().eventBus().publish(CalcService.INVALIDATE_ADDRESS, new JsonObject().put("topics", new JsonArray().add(CalcService.ALL)));
    }

    private static JsonObject bug(String key) throws Exception
    {
        return api.queryOne("SELECT id::text AS id, status, severity, environment, assignee_id::text AS assignee,"
                + " fixed_by_id::text AS fixer, fixed, self_picked AS \"selfPicked\", proactive, origin_ref AS ref,"
                + " reopen_count AS reopens FROM bugs_current WHERE key = '" + key + "'");
    }

    private static List<String> keys(JsonArray rows)
    {
        return rows == null ? List.of() : rows.stream().map(r -> ((JsonObject) r).getString("key")).toList();
    }

    private static JsonObject get(String path, String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, api.signIn(email, TestApi.DEMO_PASSWORD));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> post(String path, String email, JsonObject body) throws Exception
    {
        return api.post(path, api.signIn(email, TestApi.DEMO_PASSWORD), body);
    }
}
