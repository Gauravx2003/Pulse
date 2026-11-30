package com.pulse.platform.live;

import com.pulse.platform.http.AccessLog;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.3 (change jira-scheduled-sync-and-webhooks): the public {@code POST /api/v1/webhooks/:tool/:token},
 * through the real server, with the probe module's webhook-capable stub ({@value StubWebhookConnector#TOOL}).
 * No request carries a session. The scheduler is not deployed in tests, so a sync request is observed on
 * the event bus and no sync runs.
 */
class WebhookRoutesTest
{
    private static final int PORT = 18_417;

    private static final int FROZEN_PORT = 18_418;

    private static final String TOOL = StubWebhookConnector.TOOL;

    private static final AtomicInteger IPS = new AtomicInteger();

    private static TestApi api;

    private static TestApi.Session admin;

    private static WebClient client;

    private static MessageConsumer<JsonObject> consumer;

    private static final List<JsonObject> requested = new CopyOnWriteArrayList<>();

    private static String token;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(WebhookSecrets.BASE_URL_KEY, "http://pulse.lan:8088"), "integrations");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        client = WebClient.create(api.vertx());

        consumer = api.vertx().eventBus().consumer(WebhookRoutes.SYNC_REQUESTED, m -> requested.add(m.body()));

        io.vertx.core.Promise<Void> registered = io.vertx.core.Promise.promise();

        consumer.completionHandler(registered);

        TestApi.await(registered.future());
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (consumer != null)
        {
            TestApi.await(consumer.unregister());
        }

        if (api != null)
        {
            api.close();
        }
    }

    @BeforeEach
    void connectAndGenerate() throws Exception
    {
        api.exec("DELETE FROM integration_connections");
        api.exec("DELETE FROM webhook_events");
        api.exec("DELETE FROM integration_settings WHERE tool = 'hook'");

        TestApi.await(context(api.config()).connections(api.sql())
                .save(TOOL, new JsonObject().put("baseUrl", "http://127.0.0.1:9"), "hook-Api-Token-Plain-9876", null));

        token = generate();

        requested.clear();
    }

    @AfterEach
    void settle() throws Exception
    {
        // a publish is asynchronous; give a stray one time to land before the next test clears the list
        Thread.sleep(50);
    }

    // ------------------------------------------------------------------ helpers

    private static ModuleContext context(JsonObject config)
    {
        return new ModuleContext(api.vertx(), config, api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new StubLiveConnector()).register(new StubWebhookConnector()));
    }

    private static String generate() throws Exception
    {
        HttpResponse<Buffer> res = api.post("/api/v1/integrations/hook/webhook-secret", admin, new JsonObject());

        assertEquals(200, res.statusCode(), res.bodyAsString());

        String url = res.bodyAsJsonObject().getString("url");

        return url.substring(url.lastIndexOf('/') + 1);
    }

    private static String ip()
    {
        return "10.9." + (IPS.get() / 250) + "." + (IPS.getAndIncrement() % 250 + 1);
    }

    private static Buffer event(String type)
    {
        return new JsonObject().put("type", type).put("issue", new JsonObject().put("id", "10001")).toBuffer();
    }

    private static String sign(String secret, Buffer body) throws Exception
    {
        Mac mac = Mac.getInstance("HmacSHA256");

        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));

        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes()));
    }

    /** A POST as the tool sends it: no session, no CSRF token, no Origin. */
    private static HttpResponse<Buffer> deliver(int port, String path, MultiMap headers, Buffer body, String ip) throws Exception
    {
        return client.post(port, "localhost", path)
                .putHeaders(headers)
                .putHeader("X-Real-IP", ip)
                .putHeader("Content-Type", "application/json")
                .sendBuffer(body)
                .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static HttpResponse<Buffer> deliver(String tool, String urlToken, MultiMap headers, Buffer body) throws Exception
    {
        return deliver(PORT, "/api/v1/webhooks/" + tool + "/" + urlToken, headers, body, ip());
    }

    private static HttpResponse<Buffer> deliver(String urlToken, Buffer body) throws Exception
    {
        return deliver(TOOL, urlToken, MultiMap.caseInsensitiveMultiMap(), body);
    }

    private static MultiMap headers(String name, String value)
    {
        return MultiMap.caseInsensitiveMultiMap().add(name, value);
    }

    private static String handling(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getString("handling");
    }

    private static long events() throws Exception
    {
        return api.count("SELECT count(*) FROM webhook_events");
    }

    private static void mode(String mode) throws Exception
    {
        api.exec("INSERT INTO integration_settings (tool, sync_mode) VALUES ('hook', '" + mode + "') "
                + "ON CONFLICT (tool) DO UPDATE SET sync_mode = EXCLUDED.sync_mode");
    }

    private static void noSyncRequested() throws Exception
    {
        Thread.sleep(100);

        assertTrue(requested.isEmpty(), requested.toString());
    }

    private static void oneSyncRequested() throws Exception
    {
        for (int i = 0; i < 50 && requested.isEmpty(); i++)
        {
            Thread.sleep(20);
        }

        Thread.sleep(50);

        assertEquals(List.of(new JsonObject().put("tool", TOOL)), requested);
    }

    // ------------------------------------------------------------------ authenticity

    @Test
    void aValidTokenIsQueuedRecordedAndRequestsOneSync() throws Exception
    {
        assertEquals("queued", handling(deliver(token, event("issue_updated"))));

        JsonObject row = api.queryOne("SELECT tool, type, handling FROM webhook_events");

        assertEquals(new JsonObject().put("tool", TOOL).put("type", "issue_updated").put("handling", "queued"), row);
        assertNotNull(api.queryOne("SELECT webhook_last_event_at AS at FROM integration_connections WHERE tool = 'hook'")
                .getValue("at"));

        oneSyncRequested();

        // the request never runs a sync itself
        assertEquals(0, api.count("SELECT count(*) FROM sync_log WHERE tool = 'hook'"));
    }

    @Test
    void aWrongTokenIs401AndRecordsNothing() throws Exception
    {
        HttpResponse<Buffer> res = deliver(token.substring(0, 42) + (token.endsWith("A") ? "B" : "A"), event("issue_updated"));

        assertEquals(401, res.statusCode(), res.bodyAsString());
        assertEquals("webhook_unauthorized", TestApi.error(res).getString("code"));
        assertEquals(0, events());
        assertNull(api.queryOne("SELECT webhook_last_event_at AS at FROM integration_connections WHERE tool = 'hook'")
                .getValue("at"));
        noSyncRequested();
    }

    @Test
    void aValidSignatureIsAcceptedAndABadOneIs401EvenWithTheRightToken() throws Exception
    {
        Buffer body = event("worklog_created");

        assertEquals("queued", handling(deliver(TOOL, token,
                headers(StubWebhookConnector.SIGNATURE_HEADER, sign(token, body)), body)));

        Buffer other = event("comment_created");

        HttpResponse<Buffer> bad = deliver(TOOL, token,
                headers(StubWebhookConnector.SIGNATURE_HEADER, sign(token, body)), other);

        assertEquals(401, bad.statusCode(), bad.bodyAsString());

        HttpResponse<Buffer> otherKey = deliver(TOOL, token,
                headers(StubWebhookConnector.SIGNATURE_HEADER, sign("another-secret", other)), other);

        assertEquals(401, otherKey.statusCode(), otherKey.bodyAsString());
        assertEquals(1, events(), "only the authentic delivery is recorded");
    }

    @Test
    void aRegeneratedSecretRefusesTheOldToken() throws Exception
    {
        String old = token;

        String fresh = generate();

        assertEquals(401, deliver(old, event("issue_updated")).statusCode());
        assertEquals("queued", handling(deliver(fresh, event("issue_updated"))));
    }

    @Test
    void aToolWithoutWebhooksIs404AndRecordsNothing() throws Exception
    {
        assertEquals(404, deliver(StubLiveConnector.TOOL, token, MultiMap.caseInsensitiveMultiMap(), event("x")).statusCode());
        assertEquals(404, deliver("sl", token, MultiMap.caseInsensitiveMultiMap(), event("x")).statusCode());
        assertEquals(404, deliver("nope", token, MultiMap.caseInsensitiveMultiMap(), event("x")).statusCode());
        assertEquals(0, events());
        noSyncRequested();
    }

    @Test
    void aToolWithNoSecretIs401() throws Exception
    {
        api.exec("UPDATE integration_connections SET webhook_secret_ciphertext = NULL, webhook_secret_iv = NULL, "
                + "webhook_secret_last4 = NULL WHERE tool = 'hook'");

        assertEquals(401, deliver(token, event("issue_updated")).statusCode());
        assertEquals(0, events());
    }

    @Test
    void aBodyThatIsNotAnEventIs400AndRecordsNothing() throws Exception
    {
        HttpResponse<Buffer> res = deliver(token, Buffer.buffer("not json"));

        assertEquals(400, res.statusCode(), res.bodyAsString());
        assertEquals("webhook_invalid", TestApi.error(res).getString("code"));
        assertEquals(0, events());
        noSyncRequested();
    }

    // ------------------------------------------------------------------ idempotency and the mode rule

    @Test
    void aRepeatedDeliveryIsADuplicateAndRequestsNoSecondSync() throws Exception
    {
        MultiMap delivery = headers("X-Stub-Delivery", "delivery-1");

        assertEquals("queued", handling(deliver(TOOL, token, delivery, event("issue_updated"))));
        assertEquals("duplicate", handling(deliver(TOOL, token, delivery, event("issue_updated"))));

        assertEquals(1, events());
        assertEquals("queued", api.queryOne("SELECT handling FROM webhook_events").getString("handling"));
        oneSyncRequested();
    }

    @Test
    void hourlyAndNightlyModesIgnoreTheEvent() throws Exception
    {
        mode("hourly");

        assertEquals("ignored", handling(deliver(TOOL, token, headers("X-Stub-Delivery", "h-1"), event("issue_updated"))));

        mode("nightly");

        assertEquals("ignored", handling(deliver(TOOL, token, headers("X-Stub-Delivery", "n-1"), event("issue_updated"))));

        assertEquals(2, api.count("SELECT count(*) FROM webhook_events WHERE handling = 'ignored'"));
        assertNotNull(api.queryOne("SELECT webhook_last_event_at AS at FROM integration_connections WHERE tool = 'hook'")
                .getValue("at"), "an ignored event is still an authentic event");
        noSyncRequested();
    }

    @Test
    void autoSyncOffIgnoresTheEvent() throws Exception
    {
        // the receiver on its own server, with automatic sync switched off
        Router router = Router.router(api.vertx());

        new WebhookRoutes(api.vertx()).mount(router, "/api/v1", true)
                .start(context(api.config().copy().put(LiveSyncDriver.AUTO_SYNC_KEY, false)));

        HttpServer server = TestApi.await(api.vertx().createHttpServer().requestHandler(router).listen(FROZEN_PORT));

        try
        {
            HttpResponse<Buffer> res = deliver(FROZEN_PORT, "/api/v1/webhooks/hook/" + token,
                    MultiMap.caseInsensitiveMultiMap(), event("issue_updated"), ip());

            assertEquals("ignored", handling(res));
            assertEquals("ignored", api.queryOne("SELECT handling FROM webhook_events").getString("handling"));
            noSyncRequested();
        }
        finally
        {
            TestApi.await(server.close());
        }
    }

    // ------------------------------------------------------------------ limits

    @Test
    void theLimitAnswers429AfterTheLimit() throws Exception
    {
        String ip = ip();

        String wrong = "x".repeat(43);

        for (int i = 0; i < WebhookRoutes.PER_MINUTE; i++)
        {
            assertEquals(401, deliver(PORT, "/api/v1/webhooks/hook/" + wrong, MultiMap.caseInsensitiveMultiMap(),
                    event("x"), ip).statusCode());
        }

        HttpResponse<Buffer> limited = deliver(PORT, "/api/v1/webhooks/hook/" + token, MultiMap.caseInsensitiveMultiMap(),
                event("issue_updated"), ip);

        assertEquals(429, limited.statusCode(), limited.bodyAsString());
        assertEquals(0, events());
        noSyncRequested();
    }

    @Test
    void aBodyOverTwoMegabytesIs413AndOneUnderItPassesTheGeneralLimit() throws Exception
    {
        Buffer over = Buffer.buffer(new JsonObject().put("type", "big")
                .put("pad", "a".repeat((int) WebhookRoutes.BODY_LIMIT_BYTES)).encode());

        HttpResponse<Buffer> res = deliver(token, over);

        assertEquals(413, res.statusCode(), res.bodyAsString());
        assertEquals(0, events());

        // 1.5 MB: over the platform's 1 MB JSON limit, under the receiver's own 2 MB cap
        Buffer under = Buffer.buffer(new JsonObject().put("type", "big")
                .put("pad", "a".repeat(1536 * 1024)).encode());

        assertEquals("queued", handling(deliver(token, under)));
    }

    // ------------------------------------------------------------------ logging

    @Test
    void theAccessLogNeverShowsTheToken()
    {
        assertEquals("/api/v1/webhooks/jira/:token", AccessLog.safePath("/api/v1/webhooks/jira/abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"));
        assertEquals("/api/v1/webhooks/jira/:token", AccessLog.safePath("/api/v1/webhooks/jira/short"));
        assertFalse(AccessLog.safePath("/api/v1/webhooks/hook/" + "Z".repeat(43)).contains("ZZZZ"));
    }
}
