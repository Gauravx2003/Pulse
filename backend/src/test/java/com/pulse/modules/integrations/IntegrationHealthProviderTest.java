package com.pulse.modules.integrations;

import com.pulse.modules.connectors.jira.JiraConnector;
import com.pulse.platform.jobs.JobRunner;
import com.pulse.platform.jobs.PlatformJobs;
import com.pulse.platform.live.LiveConnectorRegistry;
import com.pulse.platform.live.LoopbackFlag;
import com.pulse.platform.live.testkit.LiveMockServer;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 2.2 (change jira-scheduled-sync-and-webhooks, spec "Scheduled sync failures surface once"): a
 * scheduled live sync that fails puts Jira in "Sync failed · code" and yields exactly one High Action
 * center item, the tile's own; the job run itself succeeds, so no failed-job item joins it.
 */
class IntegrationHealthProviderTest
{
    private static final int PORT = 18_415;

    private static final String SECRET = "jira-Health-Password-Plain-415";

    private static TestApi api;

    private static TestApi.Session admin;

    private static LiveMockServer mock;

    private static JobRunner runner;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true)
                .put("jobs.attempts", 1), "work", "pull_requests", "bugs", "effort", "progress", "integrations", "connectors",
                "action_center");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "jira"));

        // the scheduler's context: the connectors module registers Jira on it at start
        ModuleContext ctx = new ModuleContext(api.vertx(), api.config(), api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new JiraConnector()));

        runner = new JobRunner(ctx);

        JsonObject values = new JsonObject()
                .put("config", new JsonObject()
                        .put("baseUrl", mock.baseUrl())
                        .put("authMode", "basic")
                        .put("username", "pulse.readonly")
                        .put("projectKeys", new JsonArray().add("PROJ"))
                        .put("storyPointsField", "customfield_10111")
                        .put("sprintField", "customfield_10108"))
                .put("secret", SECRET);

        JsonObject tested = ok(api.post("/api/v1/integrations/jira/test", admin, values));

        ok(api.put("/api/v1/integrations/jira/connection", admin, values.copy().put("proof", tested.getString("proof"))));
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (mock != null)
        {
            mock.close();
        }

        if (api != null)
        {
            api.close();
        }
    }

    @BeforeEach
    void clean() throws Exception
    {
        mock.reset();

        api.exec("UPDATE integration_settings SET sync_mode = 'webhooks_hourly' WHERE tool = 'jira'");
        api.exec("DELETE FROM sync_state");
        api.exec("DELETE FROM sync_log WHERE tool = 'jira'");
        api.exec("DELETE FROM job_runs");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    /** The Admin's Action center items that this provider adds (tile items and failed-job items). */
    private static List<JsonObject> integrationItems() throws Exception
    {
        return ok(api.get("/api/v1/action_center/items", admin)).getJsonArray("items").stream()
                .map(o -> (JsonObject) o)
                .filter(i -> IntegrationHealthProvider.KEY.equals(i.getString("key"))
                        || IntegrationHealthProvider.JOB_KEY.equals(i.getString("key")))
                .toList();
    }

    private static List<JsonObject> high(List<JsonObject> items)
    {
        return items.stream().filter(i -> "High".equals(i.getString("priority"))).toList();
    }

    /** The items that point at the Jira tile. */
    private static List<JsonObject> jira(List<JsonObject> items)
    {
        return items.stream().filter(i -> "jira".equals(i.getJsonObject("target").getString("id"))).toList();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void aFailedScheduledSyncYieldsExactlyOneHighItemTheTiles() throws Exception
    {
        // the demo seed has its own failing tool (HRMS), so count what this failure adds
        List<JsonObject> before = high(integrationItems());

        assertTrue(jira(before).isEmpty(), "no Jira item before the failure: " + before);

        mock.faultOn("/rest/api/2/search", LiveMockServer.status(401));

        JsonObject run = TestApi.await(runner.run(PlatformJobs.LIVE_HOURLY_POLL, JobRunner.SCHEDULE, null));

        assertEquals("succeeded", run.getString("outcome"), run.encode());
        assertNull(run.getString("error"));

        List<JsonObject> after = high(integrationItems());

        assertEquals(before.size() + 1, after.size(), "exactly one more High item: " + after);
        assertEquals(1, jira(after).size(), "exactly one High item for Jira: " + after);

        JsonObject item = jira(after).get(0);

        assertEquals(IntegrationHealthProvider.KEY, item.getString("key"), "the tile item, not a failed-job item");
        assertEquals("Sync failed · 401", item.getString("text"));
        assertEquals("Fix", item.getString("button"));
        assertEquals(new JsonObject().put("module", "integrations").put("id", "jira"), item.getJsonObject("target"));

        assertTrue(integrationItems().stream().noneMatch(i -> IntegrationHealthProvider.JOB_KEY.equals(i.getString("key"))),
                "the job run succeeded, so no failed-job item");
    }

    @Test
    void aScheduledSyncSkippedOnTheLockRaisesNoItem() throws Exception
    {
        api.exec("INSERT INTO sync_state (tool, status, last_run_at) VALUES ('jira', 'running', now())");

        JsonObject run = TestApi.await(runner.run(PlatformJobs.LIVE_HOURLY_POLL, JobRunner.SCHEDULE, null));

        assertEquals("succeeded", run.getString("outcome"), run.encode());
        assertEquals("skipped", run.getJsonObject("counts").getJsonArray("tools").getJsonObject(0).getString("outcome"));
        assertTrue(jira(integrationItems()).isEmpty(), "a skipped sync does not mark the tool failed: " + integrationItems());
        assertTrue(integrationItems().stream().noneMatch(i -> IntegrationHealthProvider.JOB_KEY.equals(i.getString("key"))));
    }
}
