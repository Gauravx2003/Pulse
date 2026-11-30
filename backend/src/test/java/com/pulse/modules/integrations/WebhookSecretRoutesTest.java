package com.pulse.modules.integrations;

import com.pulse.platform.live.LiveConnectorRegistry;
import com.pulse.platform.live.StubLiveConnector;
import com.pulse.platform.live.StubWebhookConnector;
import com.pulse.platform.live.WebhookSecrets;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.2 (change jira-scheduled-sync-and-webhooks): {@code POST /api/v1/integrations/:tool/webhook-secret}
 * and the {@code webhook} block of the tool detail, with the probe module's webhook-capable stub connector
 * ({@value StubWebhookConnector#TOOL}).
 */
class WebhookSecretRoutesTest
{
    private static final int PORT = 18_416;

    private static final String TOOL = StubWebhookConnector.TOOL;

    private static final String BASE_URL = "http://pulse.lan:8088";

    private static final String ROUTE = "/api/v1/integrations/" + TOOL + "/webhook-secret";

    private static TestApi api;

    private static TestApi.Session admin;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(WebhookSecrets.BASE_URL_KEY, BASE_URL + "/"), "integrations");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @BeforeEach
    void clean() throws Exception
    {
        api.exec("DELETE FROM integration_connections");
        api.exec("DELETE FROM credential_log WHERE tool IN ('hook', 'stub')");
        api.exec("DELETE FROM audit_log WHERE target_id IN ('hook', 'stub')");
    }

    // ------------------------------------------------------------------ helpers

    private static ModuleContext context(JsonObject config)
    {
        return new ModuleContext(api.vertx(), config, api.pool(), null, null, null,
                new LiveConnectorRegistry().register(new StubLiveConnector()).register(new StubWebhookConnector()));
    }

    /** Stores a connection for the tool, as a passing Save would. */
    private static void connect(String tool) throws Exception
    {
        TestApi.await(context(api.config()).connections(api.sql())
                .save(tool, new JsonObject().put("baseUrl", "http://127.0.0.1:9"), "hook-Api-Token-Plain-9876", null));
    }

    private static JsonObject generate() throws Exception
    {
        HttpResponse<Buffer> res = api.post(ROUTE, admin, new JsonObject());

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static String token(JsonObject generated)
    {
        String url = generated.getString("url");

        return url.substring(url.lastIndexOf('/') + 1);
    }

    private static String body(String path) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, admin);

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsString();
    }

    private static int status(Throwable err)
    {
        Throwable cause = err instanceof ExecutionException ? err.getCause() : err;

        return ((com.pulse.platform.http.ApiException) cause).status();
    }

    private static String code(Throwable err)
    {
        Throwable cause = err instanceof ExecutionException ? err.getCause() : err;

        return ((com.pulse.platform.http.ApiException) cause).code();
    }

    // ------------------------------------------------------------------ access

    @Test
    void adminOnly() throws Exception
    {
        connect(TOOL);

        RoleMatrix.assertRoleMatrix(api, "POST " + ROUTE, Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 403,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));
    }

    @Test
    void aToolThatAcceptsNoWebhooksIs404() throws Exception
    {
        connect(StubLiveConnector.TOOL);

        assertEquals(404, api.post("/api/v1/integrations/stub/webhook-secret", admin, new JsonObject()).statusCode());
        assertEquals(404, api.post("/api/v1/integrations/sl/webhook-secret", admin, new JsonObject()).statusCode());
        assertEquals(404, api.post("/api/v1/integrations/nope/webhook-secret", admin, new JsonObject()).statusCode());
        assertEquals(0, api.count("SELECT count(*) FROM credential_log WHERE tool = 'stub'"));
    }

    @Test
    void aToolNeverConnectedIs409AndNothingIsStored() throws Exception
    {
        HttpResponse<Buffer> res = api.post(ROUTE, admin, new JsonObject());

        assertEquals(409, res.statusCode(), res.bodyAsString());
        assertEquals("not_connected", res.bodyAsJsonObject().getJsonObject("error").getString("code"));
        assertEquals(0, api.count("SELECT count(*) FROM credential_log WHERE tool = 'hook'"));
        assertEquals(0, api.count("SELECT count(*) FROM audit_log WHERE target_id = 'hook'"));
    }

    // ------------------------------------------------------------------ generate

    @Test
    void generateAnswersTheUrlOnceWithLast4AndRecordsIt() throws Exception
    {
        connect(TOOL);

        JsonObject generated = generate();

        assertEquals(java.util.Set.of("url", "last4"), generated.fieldNames());

        String url = generated.getString("url");
        String token = token(generated);

        assertTrue(url.startsWith(BASE_URL + "/api/v1/webhooks/hook/"), url);
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"), "32 random bytes, base64url: " + token);
        assertEquals(token.substring(token.length() - 4), generated.getString("last4"));

        // stored sealed, and opened again only for verification
        JsonObject row = api.queryOne("SELECT webhook_secret_ciphertext::text AS c, webhook_secret_last4 AS last4 "
                + "FROM integration_connections WHERE tool = 'hook'");

        assertFalse(row.getString("c").contains(token));
        assertEquals(generated.getString("last4"), row.getString("last4"));
        assertEquals(token, TestApi.await(new WebhookSecrets(api.sql(), SecretBox.from(api.vertx(), api.config())).secret(TOOL)));

        // the credential activity log and the audit say a secret was generated, never the secret
        JsonObject log = api.queryOne("SELECT action, message, actor_id IS NOT NULL AS by FROM credential_log WHERE tool = 'hook'");

        assertEquals("added", log.getString("action"));
        assertEquals("Webhook secret generated", log.getString("message"));
        assertTrue(log.getBoolean("by"));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'credential.changed' AND target_id = 'hook' "
                + "AND summary->>'change' = 'webhook_secret_generated'"));
        assertEquals(0, api.count("SELECT count(*) FROM audit_log WHERE summary::text LIKE '%" + token + "%'"));

        // later reads show the last 4 characters only, never the URL or the secret
        JsonObject detail = new JsonObject(body("/api/v1/integrations/tools/hook"));
        JsonObject webhook = detail.getJsonObject("webhook");

        assertTrue(webhook.getBoolean("supported"));
        assertTrue(webhook.getBoolean("configured"));
        assertEquals(generated.getString("last4"), webhook.getString("last4"));
        assertNull(webhook.getString("lastEventAt"));
        assertTrue(webhook.containsKey("url"));
        assertNull(webhook.getString("url"));

        for (String path : List.of("/api/v1/integrations/tools/hook", "/api/v1/integrations/tools",
                "/api/v1/integrations/hook/connection", "/api/v1/integrations/credential-log"))
        {
            assertFalse(body(path).contains(token), path);
        }
    }

    @Test
    void regenerateReplacesTheSecretAndLogsAChange() throws Exception
    {
        connect(TOOL);

        String first = token(generate());
        String second = token(generate());

        assertNotEquals(first, second);
        assertEquals(second, TestApi.await(new WebhookSecrets(api.sql(), SecretBox.from(api.vertx(), api.config())).secret(TOOL)));

        JsonObject log = api.queryOne("SELECT action, message FROM credential_log WHERE tool = 'hook' ORDER BY at DESC LIMIT 1");

        assertEquals("changed", log.getString("action"));
        assertEquals("Webhook secret regenerated (the old webhook URL no longer works)", log.getString("message"));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE target_id = 'hook' "
                + "AND summary->>'change' = 'webhook_secret_regenerated'"));
    }

    @Test
    void aSeededToolDetailReportsNoWebhookSupport() throws Exception
    {
        JsonObject webhook = new JsonObject(body("/api/v1/integrations/tools/sl")).getJsonObject("webhook");

        assertFalse(webhook.getBoolean("supported"));
        assertFalse(webhook.getBoolean("configured"));
        assertNull(webhook.getString("url"));
    }

    // ------------------------------------------------------------------ refusals before anything is stored

    @Test
    void noSecretKeyNoBaseUrlOrABadBaseUrlIsRefusedAndNothingIsStored() throws Exception
    {
        connect(TOOL);

        JsonObject user = new JsonObject().put("id", UUID.randomUUID().toString());

        // empty values, so an environment variable on the test machine cannot fill them in
        JsonObject noKey = api.config().copy().put(SecretBox.CONFIG_KEY, "");

        ExecutionException missingKey = assertThrows(ExecutionException.class,
                () -> TestApi.await(new LiveConnectionsService(context(noKey)).webhookSecret(user, TOOL)));

        assertEquals(422, status(missingKey));
        assertEquals("secret_key_missing", code(missingKey));

        JsonObject noBase = api.config().copy().put(WebhookSecrets.BASE_URL_KEY, "");

        ExecutionException missingBase = assertThrows(ExecutionException.class,
                () -> TestApi.await(new LiveConnectionsService(context(noBase)).webhookSecret(user, TOOL)));

        assertEquals(422, status(missingBase));
        assertEquals("public_base_url_missing", code(missingBase));

        for (String bad : List.of("ftp://pulse.lan", "pulse.lan:8088", "http://pulse.lan/?x=1", "http://user@pulse.lan"))
        {
            JsonObject badBase = api.config().copy().put(WebhookSecrets.BASE_URL_KEY, bad);

            ExecutionException invalid = assertThrows(ExecutionException.class,
                    () -> TestApi.await(new LiveConnectionsService(context(badBase)).webhookSecret(user, TOOL)), bad);

            assertEquals(422, status(invalid), bad);
            assertEquals("public_base_url_invalid", code(invalid), bad);
        }

        assertEquals(0, api.count("SELECT count(*) FROM integration_connections WHERE webhook_secret_ciphertext IS NOT NULL"));
        assertEquals(0, api.count("SELECT count(*) FROM credential_log WHERE tool = 'hook'"));
    }

    @Test
    void publicBaseUrlIsTrimmedAndUrlIsBuilt()
    {
        assertEquals("https://pulse.example:8443/pulse", WebhookSecrets.publicBaseUrl(
                new JsonObject().put(WebhookSecrets.BASE_URL_KEY, " https://pulse.example:8443/pulse// ")));
        assertEquals("http://h/api/v1/webhooks/jira/abc", WebhookSecrets.url("http://h", "jira", "abc"));
        assertInstanceOf(IllegalArgumentException.class, assertThrows(RuntimeException.class,
                () -> WebhookSecrets.publicBaseUrl(new JsonObject().put(WebhookSecrets.BASE_URL_KEY, "mailto:x@y"))));
    }
}
