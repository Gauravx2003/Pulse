package com.pulse.modules.connectors.tfs;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.live.GuardedHttp;
import com.pulse.platform.live.LiveConfig;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.1 of tfs-live-connector: the TFS connector's config, secret, origin, authorization header and pinned
 * API version, against {@code live-fixtures/tfs/}. The token never shows in a log line, an answer or an error.
 */
class TfsConnectorTest
{
    static final String SECRET = "tfs-test-pat-3c9e7a51b2";

    private static Vertx vertx;

    private static LiveMockServer mock;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "tfs"));
    }

    @AfterAll
    static void stop() throws Exception
    {
        mock.close();

        await(vertx.close());
    }

    @BeforeEach
    void reset()
    {
        mock.reset();
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    static JsonObject config(String baseUrl)
    {
        return new JsonObject()
                .put("collectionUrl", baseUrl + "/DefaultCollection")
                .put("project", "PRJ");
    }

    private static LiveContext context(JsonObject config)
    {
        TfsConnector connector = new TfsConnector();

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        return LiveContext.of(connector.tool(), config, SECRET, http, new InMemoryExternalAccountService());
    }

    /** The connection data and the repositories, the two calls Test connection makes. */
    private static List<JsonObject> readBoth(LiveContext ctx) throws Exception
    {
        List<JsonObject> answers = new ArrayList<>();

        answers.add(await(TfsConnector.get(ctx, "/_apis/connectionData", null)));

        answers.add(await(TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/git/repositories", null)));

        return answers;
    }

    // ------------------------------------------------------------------ shape

    @Test
    void toolAndSourceAreTfs()
    {
        TfsConnector connector = new TfsConnector();

        assertEquals("tfs", connector.tool());
        assertEquals("tfs", connector.source());
        assertEquals(new JsonArray().add("pat"), connector.secretSpec().getJsonArray("authModes"));
    }

    @Test
    void configSchemaValidatesACollectionWithItsPath()
    {
        JsonObject submitted = new JsonObject()
                .put("collectionUrl", "https://tfs.example.local:8443/tfs/DefaultCollection/")
                .put("project", "PRJ")
                .put("repositories", new JsonArray().add("core-service").add("web-ui"))
                .put("backfillDays", "395");

        JsonObject config = LiveConfig.validate(new TfsConnector(), submitted, SECRET, false).getJsonObject("config");

        assertEquals("https://tfs.example.local:8443/tfs/DefaultCollection", config.getString("collectionUrl"));
        assertEquals(new JsonArray().add("core-service").add("web-ui"), config.getJsonArray("repositories"));
        assertEquals("395", config.getString("backfillDays"));
    }

    @Test
    void configSchemaRefusesAMissingProjectAndABadBackfill()
    {
        JsonObject noProject = new JsonObject().put("collectionUrl", "https://tfs.example.local:8443/DefaultCollection");

        assertThrows(ApiException.class, () -> LiveConfig.validate(new TfsConnector(), noProject, SECRET, false));

        JsonObject badBackfill = noProject.copy().put("project", "PRJ").put("backfillDays", "0");

        assertThrows(ApiException.class, () -> LiveConfig.validate(new TfsConnector(), badBackfill, SECRET, false));
    }

    @Test
    void allowedOriginIsTheCollectionWithItsPathPrefix()
    {
        JsonArray origins = new TfsConnector().allowedOrigins(new JsonObject()
                .put("collectionUrl", "https://tfs.example.local:8443/tfs/DefaultCollection"));

        assertEquals(1, origins.size());

        JsonObject origin = origins.getJsonObject(0);

        assertEquals("https", origin.getString("scheme"));
        assertEquals("tfs.example.local", origin.getString("host"));
        assertEquals(8443, origin.getInteger("port"));
        assertEquals("/tfs/DefaultCollection", origin.getString("pathPrefix"));
    }

    @Test
    void urlEncodesTheProjectAndPutsTheApiVersionLast()
    {
        JsonObject config = new JsonObject()
                .put("collectionUrl", "https://tfs.example.local:8443/DefaultCollection")
                .put("project", "Team Project");

        try (LiveContext ctx = context(config))
        {
            Map<String, String> query = new LinkedHashMap<>();

            query.put("searchCriteria.status", "all");
            query.put("$top", "100");

            assertEquals("https://tfs.example.local:8443/DefaultCollection/Team%20Project/_apis/git/pullrequests"
                            + "?searchCriteria.status=all&%24top=100&api-version=6.0",
                    TfsConnector.url(ctx, TfsConnector.project(ctx) + "/_apis/git/pullrequests", query));
        }
    }

    // ------------------------------------------------------------------ test connection (task 3.2)

    @Test
    void testConnectionPassesWithTheAccountServerAndRepositories() throws Exception
    {
        JsonObject result;

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            result = await(new TfsConnector().testConnection(ctx));
        }

        assertTrue(result.getBoolean("ok"));
        assertEquals(200, result.getInteger("status"));
        assertEquals("Pulse Reader", result.getJsonObject("account").getString("displayName"));
        assertEquals("EXAMPLE\\pulse.reader", result.getJsonObject("account").getString("login"));
        assertEquals("Azure DevOps Server (on-premises), REST API 6.0", result.getString("serverVersion"));
        assertTrue(result.getString("scopeNote").startsWith("Azure DevOps Server (on-premises), REST API 6.0."));
        assertEquals(new JsonArray().add("core-service").add("web-ui"), result.getJsonArray("repositories"));
        assertEquals(new JsonArray().add("core-service").add("web-ui"),
                result.getJsonObject("fields").getJsonArray("repositories"), "proposed for the Repositories field");
        assertEquals(List.of("/DefaultCollection/_apis/connectionData", "/DefaultCollection/PRJ/_apis/git/repositories",
                        "/DefaultCollection/PRJ/_apis/test/runs"),
                mock.requests().stream().map(r -> r.getString("path")).toList(),
                "the test-results probe last (change tfs-build-attribution-and-pr-cleanup, task 2.5)");
        assertTrue(result.getJsonArray("warnings").isEmpty(), "test results readable: no warning");
    }

    /** Change tfs-build-attribution-and-pr-cleanup, task 2.5: a token without Test Management (Read). */
    @Test
    void testConnectionPassesWithAWarningWhenTestResultsAreUnreadable() throws Exception
    {
        for (int status : new int[] {401, 403})
        {
            mock.reset();

            mock.faultOn("/DefaultCollection/PRJ/_apis/test/runs", LiveMockServer.status(status));

            JsonObject result;

            try (LiveContext ctx = context(config(mock.baseUrl())))
            {
                result = await(new TfsConnector().testConnection(ctx));
            }

            assertTrue(result.getBoolean("ok"), status + ": a warning, not a failure");
            assertEquals(200, result.getInteger("status"));
            assertNull(result.getString("hint"));
            assertEquals(new JsonArray().add(new JsonObject()
                            .put("code", "tfs_test_results_unreadable")
                            .put("message", "Test results can't be read: add Test Management (Read) to the token")),
                    result.getJsonArray("warnings"), String.valueOf(status));
        }
    }

    @Test
    void testConnectionIgnoresOtherTestResultAnswers() throws Exception
    {
        mock.faultOn("/DefaultCollection/PRJ/_apis/test/runs", LiveMockServer.status(500));

        JsonObject result;

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            result = await(new TfsConnector().testConnection(ctx));
        }

        assertTrue(result.getBoolean("ok"));
        assertTrue(result.getJsonArray("warnings").isEmpty(), "the probe is about the scope only");
    }

    /** Change tfs-build-attribution-and-pr-cleanup, task 2.5: the PAT checklist names the five Read scopes. */
    @Test
    void theTokenHelpAndRequiredScopesListTheFiveReadScopes()
    {
        TfsConnector connector = new TfsConnector();

        assertEquals(new JsonArray().add("Code (Read)").add("Build (Read)").add("Identity (Read)")
                .add("Project and Team (Read)").add("Test Management (Read)"), connector.requiredScopes());

        String help = connector.secretSpec().getString("help");

        for (String scope : new String[] {"Code", "Build", "Identity", "Project and Team", "Test Management"})
        {
            assertTrue(help.contains(scope), scope + " in: " + help);
        }

        assertTrue(help.contains("Read scopes only"));
    }

    @Test
    void aFailedTestAsksNothingAboutTestResults() throws Exception
    {
        mock.faultOn("/DefaultCollection/PRJ/_apis/git/repositories", LiveMockServer.status(404));

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            await(new TfsConnector().testConnection(ctx));
        }

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").endsWith("/_apis/test/runs")));
    }

    @Test
    void testConnectionFailsOn401WithoutAskingForRepositories() throws Exception
    {
        mock.faultOn("/DefaultCollection/_apis/connectionData", LiveMockServer.status(401));

        JsonObject result;

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            result = await(new TfsConnector().testConnection(ctx));
        }

        assertFalse(result.getBoolean("ok"));
        assertEquals(401, result.getInteger("status"));
        assertTrue(result.getString("hint").contains("token is wrong, expired or revoked"));
        assertEquals(1, mock.requests().size(), "the repositories are not asked for");
    }

    @Test
    void testConnectionFailsWhenTheTokenCannotReadCode() throws Exception
    {
        mock.faultOn("/DefaultCollection/PRJ/_apis/git/repositories", LiveMockServer.status(403));

        JsonObject result;

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            result = await(new TfsConnector().testConnection(ctx));
        }

        assertFalse(result.getBoolean("ok"));
        assertEquals(403, result.getInteger("status"), "the status of the repositories call");
        assertEquals("The repositories call answered 403. The token needs Code (Read) to list the repositories.",
                result.getString("hint"));
        assertEquals("Pulse Reader", result.getJsonObject("account").getString("displayName"),
                "the collection answered, so the account is still shown");
        assertTrue(result.getJsonObject("fields").isEmpty());
    }

    // ------------------------------------------------------------------ auth and version on the wire

    @Test
    void authorizationIsBasicWithAnEmptyUserName() throws Exception
    {
        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            readBoth(ctx).forEach(answer -> assertEquals(200, answer.getInteger("status")));
        }

        String expected = "Basic " + Base64.getEncoder().encodeToString((":" + SECRET).getBytes(StandardCharsets.UTF_8));

        assertEquals(2, mock.requests().size());

        mock.requests().forEach(r -> assertEquals(expected, r.getJsonObject("headers").getString("authorization")));
    }

    @Test
    void everyRequestCarriesApiVersion60OrItsPreviewForPreviewOnlyResources() throws Exception
    {
        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            readBoth(ctx);
        }

        assertFalse(mock.requests().isEmpty());

        mock.requests().forEach(r -> assertEquals(r.getString("path").endsWith("/_apis/connectionData")
                        ? "6.0-preview" : "6.0", r.getJsonObject("query").getString("api-version"),
                "api-version on " + r.getString("path")));
    }

    /**
     * Azure DevOps Server 2020 serves {@code connectionData} and {@code policy/evaluations} only as previews: a
     * released {@code 6.0} (or 5.x, 4.1) is refused with a 400 {@code VssInvalidPreviewVersionException}, seen
     * against the real server in task 10.1. Every other resource keeps the released {@code 6.0}.
     */
    @Test
    void previewOnlyResourcesCarryTheVersionWithItsPreviewFlag()
    {
        try (LiveContext ctx = context(config("https://tfs.example.local:8443")))
        {
            String project = TfsConnector.project(ctx);

            assertTrue(TfsConnector.url(ctx, "/_apis/connectionData", null).endsWith("?api-version=6.0-preview"));
            assertTrue(TfsConnector.url(ctx, project + "/_apis/policy/evaluations", Map.of("artifactId", "a"))
                    .endsWith("&api-version=6.0-preview"));

            assertTrue(TfsConnector.url(ctx, project + "/_apis/git/repositories", null).endsWith("?api-version=6.0"));
            assertTrue(TfsConnector.url(ctx, "/_apis/identities", null).endsWith("?api-version=6.0"));
        }
    }

    /**
     * TFS sends some absent values as an explicit null (a human thread's {@code "properties": null} on the real server,
     * task 10.1), and a Vert.x default applies only to a missing key: the mapper then threw a NullPointerException and
     * the whole sync failed as {@code bad_payload}. Every answer drops its null members first, at any depth, including
     * nested values a decoded body holds as plain maps and lists.
     */
    @Test
    void answersDropNullMembersAtAnyDepth()
    {
        JsonObject thread = new JsonObject("{\"id\": 7, \"status\": \"fixed\", \"properties\": null,"
                + " \"comments\": [{\"id\": 1, \"commentType\": \"text\", \"content\": null, \"author\": {\"id\": \"x\", \"imageUrl\": null}}]}");

        JsonObject raw = new JsonObject().put("value", new JsonArray().add(thread.getMap()));

        TfsConnector.withoutNulls(raw);

        JsonObject cleaned = raw.getJsonArray("value").getJsonObject(0);

        assertFalse(cleaned.containsKey("properties"));
        assertFalse(cleaned.getJsonArray("comments").getJsonObject(0).containsKey("content"));
        assertEquals(new JsonObject().put("id", "x"), cleaned.getJsonArray("comments").getJsonObject(0).getJsonObject("author"));
        assertEquals(7, cleaned.getInteger("id"));

        // with the null gone, the mapper's defaults apply: a thread with no properties is a human thread
        assertEquals(null, TfsMapper.threadType(cleaned));
    }

    @Test
    void theTokenIsInNoLogAnswerOrError() throws Exception
    {
        List<String> forms = List.of(SECRET,
                Base64.getEncoder().encodeToString((":" + SECRET).getBytes(StandardCharsets.UTF_8)));

        ListAppender<ILoggingEvent> appender = new ListAppender<>();

        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

        Level level = root.getLevel();

        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.DEBUG);

        List<String> outputs = new ArrayList<>();

        try (LiveContext ctx = context(config(mock.baseUrl())))
        {
            readBoth(ctx).forEach(answer -> outputs.add(answer.encode()));

            mock.faultOn("/DefaultCollection/_apis/connectionData", LiveMockServer.status(401));

            outputs.add(await(TfsConnector.get(ctx, "/_apis/connectionData", null)).encode());

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> await(ctx.http().getOk(TfsConnector.url(ctx, "/_apis/connectionData", null),
                            TfsConnector.headers(ctx))));

            for (Throwable t = failure; t != null; t = t.getCause())
            {
                outputs.add(String.valueOf(t.getMessage()));
            }

            outputs.add(ctx.toString());
        }
        finally
        {
            root.detachAppender(appender);
            root.setLevel(level);
            appender.stop();
        }

        for (ILoggingEvent event : appender.list)
        {
            StringBuilder line = new StringBuilder(String.valueOf(event.getFormattedMessage()));

            for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause())
            {
                line.append(' ').append(t.getMessage());
            }

            outputs.add(line.toString());
        }

        assertTrue(outputs.size() > 4);

        for (String out : outputs)
        {
            forms.forEach(form -> assertFalse(out.contains(form), "the token appears in: " + out));
        }
    }
}
