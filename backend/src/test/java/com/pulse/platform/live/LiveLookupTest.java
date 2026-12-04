package com.pulse.platform.live;

import com.pulse.modules.work.WorkModule;
import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LiveContext#lookup} (change tfs-live-connector, task 2.2): a connector reads back columns of rows it stored
 * earlier, by external id, under its own source only; an id never stored returns nothing. Fixtures are anonymized.
 */
class LiveLookupTest
{
    private static TestDb db;

    private static Vertx vertx;

    private static LiveContext live;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        await(MigrationRunner.migrate(db.ownerPool(),
                ScriptCatalog.load(LiveLookupTest.class.getClassLoader(), ScriptCatalog.sourcesFor(List.of(new WorkModule())))));

        await(db.ownerPool().query("""
                INSERT INTO pull_requests (number, tool, repo, title, status, opened_at, lines_changed, size_commit_id,
                                           source, external_id) VALUES
                    ('!1', 'TFS', 'core', 'ABC-1 | one', 'Active', now(), 12, 'aaa111', 'tfs', 'tfs|r|1'),
                    ('!2', 'TFS', 'core', 'ABC-2 | two', 'Active', now(), 0, NULL, 'tfs', 'tfs|r|2'),
                    ('!3', 'TFS', 'core', 'ABC-3 | seed', 'Active', now(), 5, 'ccc333', 'seed', 'tfs|r|3')""").execute());

        vertx = Vertx.vertx();

        SqlExecutor sql = new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE));

        live = LiveContext.of("tfs", new JsonObject(), "secret", new GuardedHttp(vertx, "tfs", new JsonArray()),
                new InMemoryExternalAccountService(), new LiveLookupRepository(sql)::rows);
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (live != null)
        {
            live.close();
        }

        if (vertx != null)
        {
            await(vertx.close());
        }

        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void readsStoredColumnsByExternalId() throws Exception
    {
        JsonArray rows = await(live.lookup("pull_requests", List.of("tfs|r|1", "tfs|r|2", "tfs|r|9"), List.of("size_commit_id")));

        assertEquals(2, rows.size(), rows.encode());

        JsonObject one = rows.stream().map(JsonObject.class::cast).filter(r -> "tfs|r|1".equals(r.getString("external_id")))
                .findFirst().orElseThrow();

        assertEquals("aaa111", one.getString("size_commit_id"));
    }

    @Test
    void anUnknownIdAndAnotherSourceReturnNothing() throws Exception
    {
        assertTrue(await(live.lookup("pull_requests", List.of("tfs|r|9"), List.of("size_commit_id"))).isEmpty());

        assertTrue(await(live.lookup("pull_requests", List.of("tfs|r|3"), List.of("size_commit_id"))).isEmpty(),
                "a seed row is not the connector's");
    }

    @Test
    void namesMustBePlainIdentifiers()
    {
        assertTrue(live.lookup("pull_requests; DROP TABLE people", List.of("tfs|r|1"), List.of("size_commit_id"))
                .toCompletionStage().toCompletableFuture().isCompletedExceptionally());

        assertTrue(live.lookup("pull_requests", List.of("tfs|r|1"), List.of("x\" FROM people --"))
                .toCompletionStage().toCompletableFuture().isCompletedExceptionally());
    }

    @Test
    void withoutALookupNothingIsStored() throws Exception
    {
        LiveContext bare = LiveContext.of("tfs", new JsonObject(), "secret", new GuardedHttp(vertx, "tfs", new JsonArray()),
                new InMemoryExternalAccountService());

        assertTrue(await(bare.lookup("pull_requests", List.of("tfs|r|1"), List.of("size_commit_id"))).isEmpty());

        bare.close();
    }
}
