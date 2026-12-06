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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 5.1 of tfs-live-connector against the database: every page {@link TfsConnector#fetchPages} emits is accepted by
 * {@link IngestService} (columns of V399, reviews and comments referring to their PR), and a second sync reads the
 * stored size back through {@link LiveLookupRepository} and leaves every row unchanged.
 */
class TfsIngestTest
{
    private static Vertx vertx;

    private static LiveMockServer mock;

    private static TestDb db;

    private static SqlExecutor sql;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "tfs"));

        db = TestDb.open();

        await(MigrationRunner.migrate(db.ownerPool(),
                ScriptCatalog.load(TfsIngestTest.class.getClassLoader(), ScriptCatalog.sourcesFor(List.of(new WorkModule())))));

        sql = new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE));
    }

    @AfterAll
    static void stop() throws Exception
    {
        mock.close();

        await(vertx.close());

        db.close();
    }

    @Test
    void everyPageIngestsAndASecondSyncChangesNothing() throws Exception
    {
        String cursor = sync(null).getString("cursor");

        JsonObject counts = await(sql.queryOne("""
                SELECT (SELECT count(*) FROM pull_requests WHERE source = 'tfs') AS prs,
                       (SELECT count(*) FROM pr_reviews WHERE source = 'tfs') AS reviews,
                       (SELECT count(*) FROM pr_comments WHERE source = 'tfs') AS comments,
                       (SELECT count(*) FROM commit_days WHERE source = 'tfs') AS days,
                       (SELECT lines_changed FROM pull_requests WHERE number = '!102') AS lines,
                       (SELECT build_state FROM pull_requests WHERE number = '!102') AS build,
                       (SELECT count(*) FROM build_runs b JOIN pull_requests p ON p.id = b.pull_request_id
                         WHERE b.source = 'tfs' AND b.reason = 'pullRequest' AND b.policy_blocking) AS builds,
                       (SELECT max(version) FROM pull_requests WHERE source = 'tfs') AS version""", io.vertx.sqlclient.Tuple.tuple()));

        assertEquals(5L, counts.getLong("prs"));

        assertTrue(counts.getLong("reviews") > 0 && counts.getLong("comments") > 0 && counts.getLong("days") > 0, counts.encode());

        assertEquals(14, counts.getInteger("lines"));

        // Task 2.2 of tfs-build-attribution-and-pr-cleanup: one build_runs row per evaluated build (9101-9103),
        // linked to its PR.
        assertEquals(3L, counts.getLong("builds"));

        mock.reset();

        sync(cursor);

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").endsWith("/items")), "sizes read back");

        JsonObject after = await(sql.queryOne("SELECT max(version) AS version, max(lines_changed) FILTER (WHERE number = '!102') AS lines"
                + " FROM pull_requests WHERE source = 'tfs'", io.vertx.sqlclient.Tuple.tuple()));

        assertEquals(counts.getInteger("version"), after.getInteger("version"), "no row changed");

        assertEquals(14, after.getInteger("lines"), "the stored size is kept");
    }

    private static JsonObject sync(String since) throws Exception
    {
        TfsConnector connector = new TfsConnector(0, Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC), 30);

        JsonObject config = TfsConnectorTest.config(mock.baseUrl());

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        LiveContext ctx = LiveContext.of(connector.tool(), config, TfsConnectorTest.SECRET, http,
                new InMemoryExternalAccountService(), new LiveLookupRepository(sql)::rows);

        IngestService ingest = new IngestService(sql);

        Promise<JsonObject> done = Promise.promise();

        vertx.runOnContext(v -> connector.fetchPages(ctx, since, page -> ingest.ingest(page).mapEmpty()).onComplete(done));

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
