package com.pulse.platform.live;

import com.pulse.platform.jobs.SchedulerVerticle;
import com.pulse.platform.live.testkit.LiveMockServer;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.TestApi;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Task 4.4 (change jira-scheduled-sync-and-webhooks, spec jobs-scheduler "Webhook-requested syncs run in
 * the scheduler"): the real scheduler verticle consumes {@link WebhookRoutes#SYNC_REQUESTED}. Twenty
 * requests published from two verticle instances (two contexts, as two HTTP instances would) within the
 * window cause exactly one sync, written with trigger {@code webhook}. The probe module's webhook stub
 * ({@value StubWebhookConnector#TOOL}) syncs against the stub's mock server.
 */
class WebhookDebounceSchedulerTest
{
    private static final int PORT = 18_419;

    private static final long WINDOW = 500;

    private static TestApi api;

    private static LiveMockServer mock;

    private static String scheduler;

    @BeforeAll
    static void start() throws Exception
    {
        JsonObject config = new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true);

        api = TestApi.start(PORT, config, "integrations");

        mock = TestApi.await(LiveMockServer.start(api.vertx(), StubLiveConnector.TOOL));

        api.exec("CREATE TABLE IF NOT EXISTS stub_items (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), "
                + "source text NOT NULL, external_id text NOT NULL, synced_at timestamptz NOT NULL DEFAULT now(), "
                + "updated text, assignee_account_id text, UNIQUE (source, external_id))");

        api.exec("DELETE FROM integration_connections");
        api.exec("DELETE FROM sync_state");

        TestApi.await(new ModuleContext(api.vertx(), api.config(), api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new StubWebhookConnector()))
                .connections(api.sql())
                .save(StubWebhookConnector.TOOL, new JsonObject().put("baseUrl", mock.baseUrl()), "hook-Api-Token-Plain-9876", null));

        // the one scheduler instance, ticks off: only the webhook consumer matters here
        scheduler = TestApi.await(api.vertx().deployVerticle(new SchedulerVerticle(), new DeploymentOptions()
                .setConfig(api.config().copy()
                        .put("jobs.enabled", false)
                        .put(WebhookDebouncer.DEBOUNCE_KEY, WINDOW))));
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

    /** Publishes ten sync requests from its own context at start, as one HTTP instance would. */
    private static final class Publisher extends AbstractVerticle
    {
        @Override
        public void start()
        {
            for (int i = 0; i < 10; i++)
            {
                vertx.eventBus().publish(WebhookRoutes.SYNC_REQUESTED, new JsonObject().put("tool", StubWebhookConnector.TOOL));
            }
        }
    }

    private static long webhookSyncs() throws Exception
    {
        return api.count("SELECT count(*) FROM sync_log WHERE tool = 'hook' AND trigger = 'webhook'");
    }

    @Test
    void twentyRequestsFromTwoInstancesCauseOneWebhookSyncInTheScheduler() throws Exception
    {
        String publishers = TestApi.await(api.vertx().deployVerticle(Publisher::new, new DeploymentOptions().setInstances(2)));

        try
        {
            // nothing runs before the window closes
            Thread.sleep(WINDOW / 2);

            assertEquals(0, webhookSyncs());

            for (int i = 0; i < 100 && webhookSyncs() == 0; i++)
            {
                Thread.sleep(50);
            }

            // well past the window and the run: still exactly one
            Thread.sleep(WINDOW * 3);

            assertEquals(1, webhookSyncs());
            assertEquals("success", api.queryOne("SELECT outcome FROM sync_log WHERE tool = 'hook' AND trigger = 'webhook'")
                    .getString("outcome"));
            assertEquals(0, api.count("SELECT count(*) FROM sync_log WHERE tool = 'hook' AND trigger <> 'webhook'"));
        }
        finally
        {
            TestApi.await(api.vertx().undeploy(publishers));
        }
    }
}
