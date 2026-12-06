package com.pulse.modules.integrations;

import com.pulse.platform.live.LoopbackFlag;
import com.pulse.platform.live.testkit.LiveMockServer;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change tfs-build-attribution-and-pr-cleanup, task 2.5, through the real server with the real TFS connector and its
 * fixture server ({@code live-fixtures/tfs/}): a token that can't read test results passes Test connection with the
 * Test Management (Read) warning, the warning is recorded on the connection at Save for the Action center (task 5.1),
 * and the token help lists the five Read scopes.
 */
class TfsConnectionRoutesTest
{
    private static final int PORT = 18_471;

    private static final String BASE = "/api/v1/integrations/tfs";

    private static final String SECRET = "tfs-route-pat-6d2b9e41c7";

    private static final String WARNING = "Test results can't be read: add Test Management (Read) to the token";

    private static TestApi api;

    private static TestApi.Session admin;

    private static LiveMockServer mock;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true), "integrations", "connectors");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "tfs"));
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

        api.exec("DELETE FROM integration_connections WHERE tool = 'tfs'");
    }

    private JsonObject values()
    {
        return new JsonObject()
                .put("config", new JsonObject()
                        .put("collectionUrl", mock.baseUrl() + "/DefaultCollection")
                        .put("project", "PRJ"))
                .put("secret", SECRET);
    }

    private JsonObject test() throws Exception
    {
        HttpResponse<Buffer> res = api.post(BASE + "/test", admin, values());

        assertEquals(200, res.statusCode(), res.bodyAsString());

        assertFalse(res.bodyAsString().contains(SECRET));

        return res.bodyAsJsonObject();
    }

    private JsonObject save(String proof) throws Exception
    {
        HttpResponse<Buffer> res = api.put(BASE + "/connection", admin, values().put("proof", proof));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getJsonObject("connection");
    }

    @Test
    void aTokenWithoutTestManagementPassesWithTheWarningRecordedOnTheConnection() throws Exception
    {
        mock.faultOn("/DefaultCollection/PRJ/_apis/test/runs", LiveMockServer.status(401));

        JsonObject answer = test();

        assertTrue(answer.getBoolean("ok"), answer.encode());
        assertNotNull(answer.getString("proof"), "a passing test");
        assertTrue(answer.getJsonArray("warnings").stream().anyMatch(w -> WARNING.equals(((JsonObject) w).getString("message"))
                && "tfs_test_results_unreadable".equals(((JsonObject) w).getString("code"))), answer.encode());

        JsonObject connection = save(answer.getString("proof"));

        assertEquals(new JsonArray().add(new JsonObject().put("code", "tfs_test_results_unreadable").put("message", WARNING)),
                connection.getJsonArray("testWarnings"), "recorded for the Action center");

        assertEquals(1, api.count("SELECT count(*) FROM integration_connections WHERE tool = 'tfs' "
                + "AND test_warnings @> '[{\"code\": \"tfs_test_results_unreadable\"}]'"));

        // a later test with a full token, saved, clears it
        mock.reset();

        JsonObject clean = test();

        assertTrue(clean.getJsonArray("warnings").stream()
                .noneMatch(w -> "tfs_test_results_unreadable".equals(((JsonObject) w).getString("code"))));

        assertTrue(save(clean.getString("proof")).getJsonArray("testWarnings").isEmpty());
    }

    @Test
    void theTokenHelpListsTheFiveReadScopes() throws Exception
    {
        JsonObject described = api.get(BASE + "/connection", admin).bodyAsJsonObject();

        String help = described.getJsonObject("secretSpec").getString("help");

        for (String scope : new String[] {"Code", "Build", "Identity", "Project and Team", "Test Management"})
        {
            assertTrue(help.contains(scope), scope + " in: " + help);
        }

        assertEquals(5, described.getJsonArray("requiredScopes").size());
        assertTrue(described.getJsonArray("requiredScopes").contains("Test Management (Read)"));
    }
}
