package com.pulse.modules.connectors.tfs;

import com.pulse.modules.work.WorkModule;
import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import com.pulse.platform.ingest.IngestService;
import com.pulse.platform.live.GuardedHttp;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.LiveLookupRepository;
import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tasks 2.3 and 2.4 of tfs-build-attribution-and-pr-cleanup against the database: the build pages of the
 * {@code tfs-builds} fixtures are accepted by {@link IngestService} (V389's columns, failed steps and tests referring
 * to their build), the stored rows are read back through {@link LiveLookupRepository}, and re-reading the overlap
 * leaves every ingest count at unchanged.
 */
class TfsBuildIngestTest
{
    private static Vertx vertx;

    private static LiveMockServer mock;

    private static TestDb db;

    private static SqlExecutor sql;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "tfs-builds"));

        db = TestDb.open();

        await(MigrationRunner.migrate(db.ownerPool(), ScriptCatalog.load(TfsBuildIngestTest.class.getClassLoader(),
                ScriptCatalog.sourcesFor(List.of(new WorkModule())))));

        sql = new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE));
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (mock != null)
        {
            mock.close();
        }

        await(vertx.close());

        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void buildPagesIngestAndReReadingTheOverlapChangesNothing() throws Exception
    {
        JsonObject changed = new JsonObject();

        String cursor = sync(null, changed).getString("cursor");

        JsonObject counts = await(sql.queryOne("""
                SELECT (SELECT count(*) FROM build_runs WHERE source = 'tfs') AS builds,
                       (SELECT count(*) FROM build_runs WHERE source = 'tfs' AND reason = 'schedule') AS nightly,
                       (SELECT count(*) FROM build_failed_steps WHERE source = 'tfs') AS steps,
                       (SELECT count(*) FROM build_test_failures WHERE source = 'tfs') AS tests,
                       (SELECT category FROM build_runs WHERE external_id = 'tfs|9301') AS c9301,
                       (SELECT category FROM build_runs WHERE external_id = 'tfs|9302') AS c9302,
                       (SELECT tests_truncated FROM build_runs WHERE external_id = 'tfs|9303') AS truncated,
                       (SELECT count(*) FROM build_test_failures t JOIN build_runs b ON b.id = t.build_run_id
                         WHERE b.external_id = 'tfs|9402') AS red_tests,
                       (SELECT errors[1] FROM build_failed_steps WHERE external_id = 'tfs|9301|t2') AS task_error,
                       (SELECT count(*) FROM build_runs b JOIN pull_requests p ON p.id = b.pull_request_id
                         WHERE b.source = 'tfs') AS linked""", Tuple.tuple()));

        assertEquals(5L, counts.getLong("builds"), "3 PR builds, the green and the red nightly run: " + counts.encode());
        assertEquals(2L, counts.getLong("nightly"));
        assertEquals(6L, counts.getLong("steps"), "stage, job and task of 9301 and of 9402");
        assertEquals(203L, counts.getLong("tests"), "2 + 200 (capped) + 1");
        assertEquals("test", counts.getString("c9301"));
        assertEquals("infra", counts.getString("c9302"));
        assertTrue(counts.getBoolean("truncated"));
        assertEquals(1L, counts.getLong("red_tests"));
        assertTrue(counts.getString("task_error").startsWith("There are one or more test failures detected"));
        assertEquals(3L, counts.getLong("linked"));

        mock.reset();

        JsonObject again = new JsonObject();

        sync(cursor, again);

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").matches(".*/_apis/build/builds/\\d+.*")
                || r.getString("path").contains("/_apis/test/")), "complete rows are read back, not fetched");

        for (String table : List.of("build_runs", "build_failed_steps", "build_test_failures"))
        {
            assertEquals(0, again.getInteger(table, 0), table + ": no row inserted or updated by the re-read");
        }

        // the rule set in force is readable for the connector (none saved in this database: an empty object)
        assertNotNull(await(new LiveLookupRepository(sql).ruleSet()));
    }

    /** One sync; {@code changed} sums, per table, the rows each page inserted or updated. */
    private static JsonObject sync(String since, JsonObject changed) throws Exception
    {
        TfsConnector connector = new TfsConnector(0, Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC), 30);

        JsonObject config = TfsConnectorTest.config(mock.baseUrl());

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        LiveLookupRepository stored = new LiveLookupRepository(sql);

        LiveContext ctx = LiveContext.of(connector.tool(), config, TfsConnectorTest.SECRET, http,
                new InMemoryExternalAccountService(), stored::rows, stored::ruleSet);

        IngestService ingest = new IngestService(sql);

        Promise<JsonObject> done = Promise.promise();

        vertx.runOnContext(v -> connector.fetchPages(ctx, since, page -> ingest.ingest(page).map(result ->
        {
            JsonObject entities = result.getJsonObject("entities");

            for (String table : entities.fieldNames())
            {
                JsonObject c = entities.getJsonObject(table);

                changed.put(table, changed.getInteger(table, 0) + c.getInteger("inserted") + c.getInteger("updated"));
            }

            return (Void) null;
        })).onComplete(done));

        try
        {
            return await(done.future());
        }
        finally
        {
            ctx.close();
        }
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    }
}
