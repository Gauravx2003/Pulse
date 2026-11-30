package com.pulse.modules.work;

import com.pulse.platform.jobs.SchedulerVerticle;
import com.pulse.platform.live.LiveSyncService;
import com.pulse.platform.live.LoopbackFlag;
import com.pulse.platform.live.testkit.LiveMockServer;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.3 (change jira-hygiene-and-slippage, design.md decision 4): the job {@value WorkModule#HYGIENE_JOB} is
 * registered at {@code 20 * * * *}, and the real scheduler verticle runs it after a successful Sync now, which
 * {@link LiveSyncService} announces on {@link LiveSyncService#SYNC_SUCCEEDED}. The real Jira connector syncs the
 * hygiene fixtures ({@code live-fixtures/jira-hygiene/}, March 2026); Person A–D are linked to four seeded people,
 * and "today" is Fri 20 Mar 2026, after every grace period.
 */
class HygieneAfterSyncTest
{
    private static final int PORT = 18_420;

    private static final String SECRET = "jira-Hygiene-Password-Plain-420";

    private static final String JOB = "'" + WorkModule.HYGIENE_JOB + "'";

    private static TestApi api;

    private static TestApi.Session admin;

    private static LiveMockServer mock;

    private static String scheduler;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true)
                .put("today", "2026-03-20")
                .put("calc.closePeriods", false)
                .put("jobs.attempts", 1), "work", "integrations", "connectors");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "jira-hygiene"));

        api.exec("DELETE FROM jira_violations");
        api.exec("DELETE FROM issue_slippage");
        api.exec("DELETE FROM job_runs");
        api.exec("DELETE FROM sync_state");
        api.exec("DELETE FROM external_accounts WHERE tool = 'jira' AND tool_account_id IN"
                + " ('person.a', 'person.b', 'person.c', 'person.d')");

        // Person A–D, linked before the sync so the pass after it attributes their rows
        JsonArray people = TestApi.await(api.sql().queryList("SELECT id::text AS id FROM people WHERE source = 'seed'"
                + " ORDER BY external_id LIMIT 4"));

        List<String> logins = List.of("person.a", "person.b", "person.c", "person.d");

        for (int i = 0; i < logins.size(); i++)
        {
            api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ('"
                    + people.getJsonObject(i).getString("id") + "', 'jira', '" + logins.get(i) + "', '" + logins.get(i) + "')");
        }

        JsonObject values = new JsonObject()
                .put("config", new JsonObject()
                        .put("baseUrl", mock.baseUrl())
                        .put("authMode", "basic")
                        .put("username", "pulse.readonly")
                        .put("projectKeys", new JsonArray().add("PROJ"))
                        .put("storyPointsField", "customfield_10111")
                        .put("sprintField", "customfield_10108")
                        .put("devStartField", "customfield_10200")
                        .put("devEndField", "customfield_10201"))
                .put("secret", SECRET);

        JsonObject tested = ok(api.post("/api/v1/integrations/jira/test", admin, values));

        ok(api.put("/api/v1/integrations/jira/connection", admin, values.copy().put("proof", tested.getString("proof"))));

        // the one scheduler instance, ticks off: only the after-sync consumer matters here
        scheduler = TestApi.await(api.vertx().deployVerticle(new SchedulerVerticle(), new DeploymentOptions()
                .setConfig(api.config().copy().put("jobs.enabled", false))));
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (scheduler != null)
        {
            TestApi.await(api.vertx().undeploy(scheduler));
        }

        if (mock != null)
        {
            mock.close();
        }

        if (api != null)
        {
            api.close();
        }
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    @Test
    void theJobIsListedWithItsSchedule() throws Exception
    {
        JsonObject job = null;

        for (Object o : ok(api.get("/api/v1/jobs", admin)).getJsonArray("items"))
        {
            if (WorkModule.HYGIENE_JOB.equals(((JsonObject) o).getString("name")))
            {
                job = (JsonObject) o;
            }
        }

        assertTrue(job != null, "the hygiene job is listed");
        assertEquals("20 * * * *", job.getString("schedule"));
    }

    @Test
    void syncNowRunsTheRefreshAndStoresTheFixtureCases() throws Exception
    {
        JsonObject sync = ok(api.post("/api/v1/integrations/jira/sync", admin, new JsonObject())).getJsonObject("sync");

        assertEquals("success", sync.getString("outcome"), sync.encode());

        for (int i = 0; i < 200 && api.count("SELECT count(*) FROM job_runs WHERE job = " + JOB
                + " AND outcome = 'succeeded'") == 0; i++)
        {
            Thread.sleep(50);
        }

        JsonObject run = api.queryOne("SELECT trigger, outcome FROM job_runs WHERE job = " + JOB
                + " ORDER BY started_at DESC LIMIT 1");

        assertEquals("succeeded", run.getString("outcome"), run.encode());
        assertEquals("schedule", run.getString("trigger"));

        Set<String> found = new TreeSet<>();

        for (Object o : TestApi.await(api.sql().queryList("SELECT v.rule || ':' || coalesce(i.key, '-') AS k FROM jira_violations v"
                + " LEFT JOIN issues i ON i.id = v.issue_id WHERE v.detected AND v.ignored_reason IS NULL"
                + " AND (i.key IS NULL OR i.key LIKE 'PROJ-1__')")))
        {
            found.add(((JsonObject) o).getString("k"));
        }

        assertTrue(found.containsAll(Set.of("end_push:PROJ-101", "start_missing:PROJ-109", "end_missing:PROJ-110",
                "todo_done:PROJ-111", "reopened:PROJ-112", "qa_send_back:PROJ-113", "blocked_no_comment:PROJ-114",
                "wip_excess:-")), found.toString());

        // filled within the grace: no Missing Start
        assertTrue(!found.contains("start_missing:PROJ-108"), found.toString());

        // Person C's run is the only WIP run
        assertEquals(1, api.count("SELECT count(*) FROM jira_violations WHERE rule = 'wip_excess' AND detected"));

        // the pushed-twice issue: 2 pushes, 14 days
        JsonObject twice = api.queryOne("SELECT s.push_count, s.days_pushed FROM issue_slippage s JOIN issues i"
                + " ON i.id = s.issue_id WHERE i.source = 'jira' AND i.key = 'PROJ-120'");

        assertEquals(2, twice.getInteger("push_count"));
        assertEquals(14, twice.getInteger("days_pushed"));
    }
}
