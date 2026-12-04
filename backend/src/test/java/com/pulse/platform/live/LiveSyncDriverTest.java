package com.pulse.platform.live;

import com.pulse.platform.ingest.SyncLogRepository;
import com.pulse.platform.live.testkit.LiveMockServer;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 1.3 (change jira-scheduled-sync-and-webhooks): the live sync driver, its sync mode and trigger table
 * (design.md decision 1), the {@code live.autoSync} switch, a locked tool and a disconnected tool. Runs the
 * stub connector against the mock server through the real {@link LiveSyncService}.
 */
class LiveSyncDriverTest
{
    private static final int PORT = 18_413;

    private static final String TOOL = StubLiveConnector.TOOL;

    private static final String CURSOR = "2026-11-21T11:15:00Z";

    private static final List<String> MODES = List.of("webhooks_hourly", "hourly", "nightly", "quarter_hourly");

    private static final List<String> TRIGGERS = List.of("webhook", "hourly", "nightly", "manual", "quarter_hourly");

    /**
     * Design decision 1, and the 15-minute mode of change tfs-live-connector (decision 6): mode -> trigger -> runs.
     * Only quarter_hourly takes the 15-minute poll, and it skips the hourly poll and webhooks.
     */
    private static final Map<String, Map<String, Boolean>> TABLE = Map.of(
            "webhooks_hourly", Map.of("webhook", true, "hourly", true, "nightly", true, "manual", true, "quarter_hourly", false),
            "hourly", Map.of("webhook", false, "hourly", true, "nightly", true, "manual", true, "quarter_hourly", false),
            "nightly", Map.of("webhook", false, "hourly", false, "nightly", true, "manual", true, "quarter_hourly", false),
            "quarter_hourly", Map.of("webhook", false, "hourly", false, "nightly", true, "manual", true, "quarter_hourly", true));

    private static TestApi api;

    private static LiveMockServer mock;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true), "integrations");

        mock = TestApi.await(LiveMockServer.start(api.vertx(), TOOL));

        api.exec("CREATE TABLE IF NOT EXISTS stub_items (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), "
                + "source text NOT NULL, external_id text NOT NULL, synced_at timestamptz NOT NULL DEFAULT now(), "
                + "updated text, assignee_account_id text, UNIQUE (source, external_id))");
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

        api.exec("DELETE FROM integration_connections");
        api.exec("DELETE FROM integration_settings WHERE tool = 'stub'");
        api.exec("DELETE FROM sync_state");
        api.exec("DELETE FROM sync_log WHERE tool = 'stub'");
        api.exec("DELETE FROM stub_items");
    }

    // ------------------------------------------------------------------ helpers

    private static ModuleContext context(JsonObject extraConfig)
    {
        return new ModuleContext(api.vertx(), api.config().copy().mergeIn(extraConfig), api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new StubLiveConnector()));
    }

    private static LiveSyncDriver driver()
    {
        return new LiveSyncDriver(context(new JsonObject()));
    }

    private static void connect() throws Exception
    {
        TestApi.await(context(new JsonObject()).connections(api.sql())
                .save(TOOL, new JsonObject().put("baseUrl", mock.baseUrl()), "stub-Driver-Token-7", null));
    }

    private static void mode(String mode) throws Exception
    {
        api.exec("INSERT INTO integration_settings (tool, sync_mode) VALUES ('stub', '" + mode + "') "
                + "ON CONFLICT (tool) DO UPDATE SET sync_mode = EXCLUDED.sync_mode");
    }

    private static long logs() throws Exception
    {
        return api.count("SELECT count(*) FROM sync_log WHERE tool = 'stub'");
    }

    private static JsonObject state() throws Exception
    {
        return api.queryOne("SELECT cursor, status FROM sync_state WHERE tool = 'stub'");
    }

    // ------------------------------------------------------------------ the table

    @Test
    void acceptsMatchesTheDesignTable()
    {
        for (String mode : MODES)
        {
            for (String trigger : TRIGGERS)
            {
                assertEquals(TABLE.get(mode).get(trigger), LiveSyncDriver.accepts(mode, trigger), mode + " / " + trigger);
            }
        }
    }

    @Test
    void everyCellOfTheTableThroughTheDriver() throws Exception
    {
        connect();

        // a stored cursor, so a full read (no since) and an incremental one (since = cursor) differ
        api.exec("INSERT INTO sync_state (tool, cursor, status) VALUES ('stub', '" + CURSOR + "', 'succeeded')");

        for (String mode : MODES)
        {
            mode(mode);

            for (String trigger : TRIGGERS)
            {
                String cell = mode + " / " + trigger;

                mock.reset();

                long before = logs();

                boolean full = SyncLogRepository.NIGHTLY.equals(trigger);

                JsonObject out = TestApi.await(driver().sync(TOOL, trigger, full));

                assertEquals(TOOL, out.getString("tool"), cell);
                assertEquals(trigger, out.getString("trigger"), cell);

                if (TABLE.get(mode).get(trigger))
                {
                    assertEquals("success", out.getString("outcome"), cell);
                    assertEquals(4, out.getInteger("total"), cell);
                    assertNotNull(out.getString("syncLogId"), cell);
                    assertEquals(before + 1, logs(), cell);
                    assertEquals(trigger, api.queryOne("SELECT trigger FROM sync_log WHERE id = '"
                            + out.getString("syncLogId") + "'").getString("trigger"), cell);
                    assertEquals(full ? null : CURSOR, mock.requests().get(0).getJsonObject("query").getString("since"), cell);
                }
                else
                {
                    assertEquals("not_due", out.getString("outcome"), cell);
                    assertNull(out.getString("syncLogId"), cell);
                    assertEquals(before, logs(), cell);
                    assertTrue(mock.requests().isEmpty(), cell);
                }
            }
        }
    }

    @Test
    void aToolNeverSavedInSettingsHasTheDefaultMode() throws Exception
    {
        connect();

        assertEquals("success", TestApi.await(driver().sync(TOOL, "webhook", false)).getString("outcome"));
    }

    // ------------------------------------------------------------------ live.autoSync

    @Test
    void autoSyncOffMakesEveryAutomaticTriggerNotDueButManualRuns() throws Exception
    {
        connect();

        LiveSyncDriver frozen = new LiveSyncDriver(context(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, false)));

        for (String trigger : List.of("webhook", "hourly", "nightly"))
        {
            assertEquals("not_due", TestApi.await(frozen.sync(TOOL, trigger, "nightly".equals(trigger))).getString("outcome"),
                    trigger);
            assertFalse(TestApi.await(frozen.due(TOOL, trigger)), trigger);
        }

        assertEquals(0, logs());
        assertTrue(mock.requests().isEmpty());

        JsonObject manual = TestApi.await(frozen.sync(TOOL, "manual", false));

        assertEquals("success", manual.getString("outcome"));
        assertEquals(1, logs());
    }

    @Test
    void autoSyncSwitchValues()
    {
        assertTrue(LiveSyncDriver.autoSync(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, true)));
        assertTrue(LiveSyncDriver.autoSync(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, "on")));
        assertFalse(LiveSyncDriver.autoSync(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, false)));
        assertFalse(LiveSyncDriver.autoSync(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, "False")));
        assertThrows(IllegalStateException.class,
                () -> LiveSyncDriver.autoSync(new JsonObject().put(LiveSyncDriver.AUTO_SYNC_KEY, "sometimes")));

        if (System.getenv(LiveSyncDriver.AUTO_SYNC_ENV) == null)
        {
            assertTrue(LiveSyncDriver.autoSync(new JsonObject()), "on by default");
        }
    }

    // ------------------------------------------------------------------ refusals

    @Test
    void aLockedToolIsSkippedAndItsStateIsUntouched() throws Exception
    {
        connect();

        api.exec("INSERT INTO sync_state (tool, cursor, status) VALUES ('stub', '" + CURSOR + "', 'succeeded')");

        // an Admin's Sync now (or the nightly read) holds the lock
        assertNotNull(TestApi.await(new SyncStateRepository(api.sql()).lock(TOOL, LiveSyncService.STALE_LOCK_SECONDS)));

        JsonObject before = state();

        JsonObject out = TestApi.await(driver().sync(TOOL, "hourly", false));

        assertEquals(new JsonObject().put("tool", TOOL).put("trigger", "hourly").put("outcome", "skipped"), out);
        assertEquals(before, state());
        assertEquals("running", state().getString("status"));
        assertEquals(0, logs());
        assertTrue(mock.requests().isEmpty());
    }

    @Test
    void aDisconnectedToolIsNotConnectedAndNothingIsSent() throws Exception
    {
        JsonObject never = TestApi.await(driver().sync(TOOL, "nightly", true));

        assertEquals("not_connected", never.getString("outcome"));

        connect();

        TestApi.await(context(new JsonObject()).connections(api.sql()).clearSecret(TOOL));

        JsonObject cleared = TestApi.await(driver().sync(TOOL, "hourly", false));

        assertEquals("not_connected", cleared.getString("outcome"));
        assertEquals(0, logs());
        assertNull(state());
        assertTrue(mock.requests().isEmpty());
    }

    @Test
    void aFailedRunResolvesWithFailedAndItsLogEntry() throws Exception
    {
        connect();

        mock.faultAt(1, LiveMockServer.status(401));

        JsonObject out = TestApi.await(driver().sync(TOOL, "hourly", false));

        assertEquals("failed", out.getString("outcome"));
        assertEquals(0, out.getInteger("total"));
        assertEquals("401", api.queryOne("SELECT message FROM sync_log WHERE id = '" + out.getString("syncLogId") + "'")
                .getString("message"));
        assertEquals("failed", state().getString("status"));
    }

    @Test
    void anUnknownTriggerOrToolFails()
    {
        ExecutionException trigger = assertThrows(ExecutionException.class,
                () -> TestApi.await(driver().sync(TOOL, "cron", false)));

        assertInstanceOf(IllegalArgumentException.class, trigger.getCause());

        ExecutionException seeded = assertThrows(ExecutionException.class,
                () -> TestApi.await(driver().sync("sl", "hourly", false)));

        assertInstanceOf(IllegalArgumentException.class, seeded.getCause());
    }
}
