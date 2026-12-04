package com.pulse.platform.live;

import com.pulse.modules.connectors.jira.JiraConnector;
import com.pulse.platform.jobs.JobRunner;
import com.pulse.platform.jobs.PlatformJobs;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 2.1 (change jira-scheduled-sync-and-webhooks): the {@code live.hourly-poll} and
 * {@code live.nightly-reconcile} jobs, run through {@link JobRunner} with the real Jira connector against
 * the contract tests' mock Jira. The stub connector is registered too but never connected, so it must
 * not be listed; seeded tools have no live connector and are never listed either.
 */
class LiveSyncJobsTest
{
    private static final int PORT = 18_414;

    private static final String SECRET = "jira-Jobs-Password-Plain-414";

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
                .put("jobs.attempts", 1), "work", "pull_requests", "bugs", "effort", "progress", "integrations", "connectors");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "jira"));

        // the scheduler's context: the connectors module registers Jira on it at start
        ModuleContext ctx = new ModuleContext(api.vertx(), api.config(), api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new JiraConnector()).register(new StubLiveConnector()));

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
        api.exec("DELETE FROM job_runs");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    /** Runs {@code job} as a scheduled tick would; returns the closed run row. */
    private static JsonObject run(String job) throws Exception
    {
        JsonObject row = TestApi.await(runner.run(job, JobRunner.SCHEDULE, null));

        assertEquals("succeeded", row.getString("outcome"), row.encode());

        return row;
    }

    /** The run's only listed tool, which must be Jira. */
    private static JsonObject jira(JsonObject run)
    {
        JsonArray tools = run.getJsonObject("counts").getJsonArray("tools");

        assertEquals(1, tools.size(), "only the connected live tool is listed: " + tools.encode());
        assertEquals("jira", tools.getJsonObject(0).getString("tool"));

        return tools.getJsonObject(0);
    }

    private static String jql(int request)
    {
        return search().getJsonObject(request).getJsonObject("query").getString("jql");
    }

    private static JsonArray search()
    {
        return new JsonArray(mock.requests().stream()
                .filter(r -> r.getString("path").endsWith("/search"))
                .toList());
    }

    private static long liveIssues() throws Exception
    {
        return api.count("SELECT count(*) FROM issues WHERE source = 'jira'");
    }

    private static String trigger(String syncLogId) throws Exception
    {
        return api.queryOne("SELECT trigger FROM sync_log WHERE id = '" + syncLogId + "'").getString("trigger");
    }

    private static JsonObject tile() throws Exception
    {
        for (Object o : ok(api.get("/api/v1/integrations/tools", admin)).getJsonArray("tiles"))
        {
            if ("jira".equals(((JsonObject) o).getString("id")))
            {
                return (JsonObject) o;
            }
        }

        throw new AssertionError("no Jira tile");
    }

    // ------------------------------------------------------------------ tests

    @Test
    void bothJobsAreRegisteredWithTheirSchedules()
    {
        assertEquals("5 * * * *", runner.job(PlatformJobs.LIVE_HOURLY_POLL).spec().schedule());
        assertEquals("0 1 * * *", runner.job(PlatformJobs.LIVE_NIGHTLY_RECONCILE).spec().schedule());
        assertEquals("*/15 * * * *", runner.job(PlatformJobs.LIVE_QUARTER_HOURLY_POLL).spec().schedule());
    }

    /** Change tfs-live-connector 2.3: a tool in the 15-minute mode is polled by that job, and skipped by the hourly one. */
    @Test
    void theQuarterHourlyPollTakesToolsInItsModeAndTheHourlyPollSkipsThem() throws Exception
    {
        run(PlatformJobs.LIVE_NIGHTLY_RECONCILE);

        api.exec("INSERT INTO integration_settings (tool, sync_mode) VALUES ('jira', 'quarter_hourly') "
                + "ON CONFLICT (tool) DO UPDATE SET sync_mode = EXCLUDED.sync_mode");

        try
        {
            mock.reset();

            assertEquals("not_due", jira(run(PlatformJobs.LIVE_HOURLY_POLL)).getString("outcome"));

            JsonObject quarter = jira(run(PlatformJobs.LIVE_QUARTER_HOURLY_POLL));

            assertEquals("success", quarter.getString("outcome"), quarter.encode());
            assertEquals("quarter_hourly", trigger(quarter.getString("syncLogId")));
        }
        finally
        {
            api.exec("UPDATE integration_settings SET sync_mode = 'webhooks_hourly' WHERE tool = 'jira'");
        }
    }

    @Test
    void theHourlyPollIngestsFromTheCursor() throws Exception
    {
        // a first read stores the cursor
        run(PlatformJobs.LIVE_NIGHTLY_RECONCILE);

        String cursor = api.queryOne("SELECT cursor FROM sync_state WHERE tool = 'jira'").getString("cursor");

        assertNotNull(cursor);

        mock.reset();

        JsonObject jira = jira(run(PlatformJobs.LIVE_HOURLY_POLL));

        assertEquals("success", jira.getString("outcome"), jira.encode());
        assertTrue(jira.getInteger("total") > 0);
        assertEquals("hourly", trigger(jira.getString("syncLogId")));
        assertTrue(jql(0).contains("updated >= "), "an incremental read is time-bound: " + jql(0));
    }

    @Test
    void theNightlyReconcileReReadsEverythingWithNoDuplicates() throws Exception
    {
        run(PlatformJobs.LIVE_HOURLY_POLL);

        long issues = liveIssues();

        assertTrue(issues > 0);

        mock.reset();

        JsonObject jira = jira(run(PlatformJobs.LIVE_NIGHTLY_RECONCILE));

        assertEquals("success", jira.getString("outcome"), jira.encode());
        assertEquals("nightly", trigger(jira.getString("syncLogId")));

        // a stored cursor exists, yet every search is unbounded: the full scope is read again
        for (int i = 0; i < search().size(); i++)
        {
            assertFalse(jql(i).contains("updated >= "), jql(i));
        }

        assertEquals(issues, liveIssues(), "repeated issues upsert, never duplicate");
    }

    @Test
    void aJira401LeavesTheJobSucceededWithJiraFailed() throws Exception
    {
        mock.faultOn("/rest/api/2/search", LiveMockServer.status(401));

        JsonObject run = run(PlatformJobs.LIVE_HOURLY_POLL);

        assertNull(run.getString("error"));

        JsonObject jira = jira(run);

        assertEquals("failed", jira.getString("outcome"), jira.encode());
        assertEquals("401", api.queryOne("SELECT message FROM sync_log WHERE id = '" + jira.getString("syncLogId") + "'")
                .getString("message"));
        assertEquals("sync_failed", tile().getString("state"));
    }

    @Test
    void anHourlyPollDuringAHeldJiraLockSkipsJiraAndLeavesItsStateUntouched() throws Exception
    {
        // a first read stores the cursor, then a Sync now (or the nightly read) holds the lock
        run(PlatformJobs.LIVE_NIGHTLY_RECONCILE);

        assertNotNull(TestApi.await(new SyncStateRepository(api.sql()).lock("jira", LiveSyncService.STALE_LOCK_SECONDS)));

        JsonObject before = api.queryOne("SELECT * FROM sync_state WHERE tool = 'jira'");

        long logs = api.count("SELECT count(*) FROM sync_log WHERE tool = 'jira'");

        mock.reset();

        JsonObject run = run(PlatformJobs.LIVE_HOURLY_POLL);

        assertNull(run.getString("error"));

        JsonObject jira = jira(run);

        assertEquals("skipped", jira.getString("outcome"), jira.encode());
        assertNull(jira.getString("syncLogId"));
        assertEquals(before, api.queryOne("SELECT * FROM sync_state WHERE tool = 'jira'"));
        assertEquals(logs, api.count("SELECT count(*) FROM sync_log WHERE tool = 'jira'"), "a skipped sync writes no log entry");
        assertTrue(mock.requests().isEmpty(), "a skipped sync sends no request");
        assertNotEquals("sync_failed", tile().getString("state"), "a skipped sync does not mark the tool failed");
    }

    @Test
    void aNightlyModeToolIsNotDueInTheHourlyPollButSyncsAtNight() throws Exception
    {
        api.exec("UPDATE integration_settings SET sync_mode = 'nightly' WHERE tool = 'jira'");

        JsonObject hourly = jira(run(PlatformJobs.LIVE_HOURLY_POLL));

        assertEquals("not_due", hourly.getString("outcome"));
        assertNull(hourly.getString("syncLogId"));
        assertTrue(mock.requests().isEmpty());

        assertEquals("success", jira(run(PlatformJobs.LIVE_NIGHTLY_RECONCILE)).getString("outcome"));
    }
}
