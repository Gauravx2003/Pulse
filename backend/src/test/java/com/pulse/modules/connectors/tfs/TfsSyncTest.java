package com.pulse.modules.connectors.tfs;

import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.live.GuardedHttp;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 5.1 of tfs-live-connector: {@link TfsConnector#fetchPages} through the fixture server
 * ({@code live-fixtures/tfs/}), pages applied to an in-memory store that also answers {@link LiveContext#lookup}.
 * Today is 1 Dec 2026: the first sync's 30-day window holds every fixture PR.
 *
 * <ul>
 *   <li>The first sync: one page per PR, oldest first, each carrying its creation date as the page cursor, the sizes
 *       measured (PR 201, over 100 files, by count), then the commit days, the accounts, and the latest creation as
 *       the cursor.</li>
 *   <li>A second sync from that cursor with nothing changed: only the still-active PRs come back, no iteration,
 *       change or item is read (their size was measured at the same head), and no stored row changes.</li>
 *   <li>A full read resumed from a page cursor starts at that PR.</li>
 * </ul>
 */
class TfsSyncTest
{
    private static final Instant TODAY = Instant.parse("2026-12-01T00:00:00Z");

    private static final String CORE = "5e3a1b7c-9d2f-4a6e-8b0c-1f4d7a2e9c11";

    private static final String WEB = "6f4b2c8d-0e3a-4b7f-9c1d-2a5e8b3f0d12";

    private static Vertx vertx;

    private static LiveMockServer mock;

    /** entity → external id → the stored record. */
    private final Map<String, Map<String, JsonObject>> store = new LinkedHashMap<>();

    private final List<JsonObject> pages = new ArrayList<>();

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

    @Test
    void theFirstSyncReadsEveryPrOldestFirstWithItsSize() throws Exception
    {
        JsonObject result = sync(null, new JsonObject());

        assertEquals("2026-11-30T10:00:00Z", result.getString("cursor"), "the latest creation or close");

        assertEquals(5, result.getInteger("pullRequests"));

        // one page per PR, oldest first, then the commit days
        List<String> order = new ArrayList<>();

        List<String> cursors = new ArrayList<>();

        for (JsonObject page : pages.subList(0, 5))
        {
            JsonObject pr = records(page, "pull_requests").getJsonObject(0);

            order.add(pr.getString("number"));

            cursors.add(page.getString("cursor"));
        }

        assertEquals(List.of("!103", "!201", "!102", "!101", "!104"), order);

        assertEquals(cursors.stream().sorted().toList(), cursors, "page cursors ascend: " + cursors);

        assertEquals("commit_days", pages.get(5).getJsonArray("entities").getJsonObject(0).getString("entity"));

        // sizes (PrSizer): App.java 4 + Helper.java 7 (added) + old.md 3 (deleted); logo.png is binary
        assertSize(pr(CORE, 102), 14, 4, false);
        assertSize(pr(CORE, 101), 3, 1, false);
        assertSize(pr(CORE, 103), 1, 1, false);
        assertSize(pr(CORE, 104), 5, 1, false);
        assertSize(pr(WEB, 201), 0, 101, true);

        assertEquals("d08c851b385dacba84189175a5984a8d7c5164ac", pr(CORE, 102).getString("size_commit_id"));

        // PR 201's 101 files are counted, never read
        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").endsWith("/items")
                && r.getJsonObject("query").getString("path", "").startsWith("/src/tiles/")), "no item of the capped PR");

        // reviews and comments land with their PR; commit days carry the commit e-mail as account
        assertFalse(store.getOrDefault("pr_reviews", Map.of()).isEmpty());

        assertFalse(store.get("commit_days").isEmpty());

        store.get("commit_days").values().forEach(d -> assertTrue(d.getString("account_id").contains("@"), d.encode()));

        assertTrue(result.getInteger("accounts") > 0);

        // every call carries the pinned API version (6.0-preview on the preview-only resources) and is a GET
        mock.requests().forEach(r ->
        {
            assertEquals("GET", r.getString("method"), r.encode());

            assertEquals(TfsConnector.apiVersion(r.getString("path")), r.getJsonObject("query").getString("api-version"),
                    r.getString("path"));
        });
    }

    @Test
    void aSecondSyncWithNoChangesReadsNoSizeAndChangesNoRow() throws Exception
    {
        String cursor = sync(null, new JsonObject()).getString("cursor");

        JsonObject before = snapshot();

        mock.reset();

        pages.clear();

        JsonObject second = sync(cursor, new JsonObject());

        assertEquals(cursor, second.getString("cursor"), "nothing newer: the cursor stays");

        // only the still-active PRs, 101 and 104, come back
        assertEquals(2, second.getInteger("pullRequests"));

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").contains("/iterations")
                || r.getString("path").endsWith("/items")), "an unchanged head is not measured again");

        assertEquals(before, snapshot(), "no stored row changes");
    }

    @Test
    void aFullReadResumesFromItsPageCursor() throws Exception
    {
        sync(null, new JsonObject());

        String third = pages.get(2).getString("cursor");

        assertEquals("2026-11-25T04:00:00Z", third, "PR 102's creation");

        pages.clear();

        sync(third, new JsonObject());

        List<String> order = pages.stream().filter(p -> records(p, "pull_requests") != null)
                .map(p -> records(p, "pull_requests").getJsonObject(0).getString("number")).toList();

        assertEquals(List.of("!102", "!101", "!104"), order, "from PR 102 on; 103 and 201 closed before it");
    }

    @Test
    void theWindowAndTheCommitDays()
    {
        Instant from = Instant.parse("2026-11-25T04:00:00Z");

        assertTrue(TfsReader.inWindow(new JsonObject().put("status", "active").put("creationDate", "2025-01-01T00:00:00Z"), from),
                "an active PR is always read");

        assertTrue(TfsReader.inWindow(new JsonObject().put("status", "completed").put("creationDate", "2026-11-01T00:00:00Z")
                .put("closedDate", "2026-11-26T00:00:00Z"), from), "closed in the window");

        assertFalse(TfsReader.inWindow(new JsonObject().put("status", "abandoned").put("creationDate", "2026-11-20T00:00:00Z")
                .put("closedDate", "2026-11-22T00:00:00Z"), from));

        // whole company days: 25 Nov 09:30 IST is in the day of 25 Nov, so commits are read from 24 Nov 00:00 IST
        assertEquals("2026-11-23T18:30:00Z", TfsReader.historyFrom(from));
    }

    @Test
    void aBackfillWidensTheFullRead() throws Exception
    {
        TfsReader reader = new TfsReader(context(new JsonObject().put("backfillDays", "10")), vertx, 0,
                Clock.fixed(TODAY, ZoneOffset.UTC), 30);

        assertEquals(TODAY.minusSeconds(10L * 86_400), reader.from(null));

        TfsReader plain = new TfsReader(context(new JsonObject()), vertx, 0, Clock.fixed(TODAY, ZoneOffset.UTC), 30);

        assertEquals(TODAY.minusSeconds(30L * 86_400), plain.from(null));

        assertEquals(Instant.parse("2026-11-28T00:00:00Z"), plain.from("2026-11-28T00:00:00Z"), "a cursor wins");
    }

    /** Change culture-data-coverage task 1.2: with no cursor and no backfill, PRs are read from 90 days back. */
    @Test
    void theDefaultFullReadCoversAQuarter() throws Exception
    {
        assertEquals(90, TfsConnector.FULL_READ_DAYS);

        TfsReader reader = new TfsReader(context(new JsonObject()), vertx, 0, Clock.fixed(TODAY, ZoneOffset.UTC),
                TfsConnector.FULL_READ_DAYS);

        assertEquals(TODAY.minusSeconds(90L * 86_400), reader.from(null));
    }

    @Test
    void theDefaultSyncModeIsEvery15Minutes()
    {
        assertEquals("quarter_hourly", new TfsConnector().defaultSyncMode());
    }

    // ------------------------------------------------------------------ helpers

    /** One fetchPages on a Vert.x context, its pages applied to {@link #store}. */
    private JsonObject sync(String since, JsonObject extra) throws Exception
    {
        TfsConnector connector = new TfsConnector(0, Clock.fixed(TODAY, ZoneOffset.UTC), 30);

        LiveContext ctx = context(extra);

        try
        {
            return await(onContext(() -> connector.fetchPages(ctx, since, page ->
            {
                pages.add(page);

                apply(page);

                return Future.succeededFuture();
            })));
        }
        finally
        {
            ctx.close();
        }
    }

    private LiveContext context(JsonObject extra)
    {
        JsonObject config = TfsConnectorTest.config(mock.baseUrl()).mergeIn(extra);

        TfsConnector connector = new TfsConnector();

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        return LiveContext.of(connector.tool(), config, TfsConnectorTest.SECRET, http, new InMemoryExternalAccountService(),
                (entity, source, ids, columns) ->
                {
                    JsonArray out = new JsonArray();

                    Map<String, JsonObject> rows = store.getOrDefault(entity, Map.of());

                    for (String id : ids)
                    {
                        JsonObject row = rows.get(id);

                        if (row != null)
                        {
                            JsonObject picked = new JsonObject().put("external_id", id);

                            columns.forEach(c -> picked.put(c, row.getValue(c)));

                            out.add(picked);
                        }
                    }

                    return Future.succeededFuture(out);
                });
    }

    /** Upserts a page's records: the given columns replace the stored ones, as IngestService does. */
    private void apply(JsonObject page)
    {
        for (Object e : page.getJsonArray("entities"))
        {
            JsonObject entity = (JsonObject) e;

            Map<String, JsonObject> rows = store.computeIfAbsent(entity.getString("entity"), k -> new LinkedHashMap<>());

            for (Object r : entity.getJsonArray("records"))
            {
                JsonObject record = (JsonObject) r;

                rows.computeIfAbsent(record.getString("external_id"), k -> new JsonObject()).mergeIn(record);
            }
        }
    }

    private JsonObject snapshot()
    {
        JsonObject out = new JsonObject();

        store.forEach((entity, rows) -> out.put(entity, new JsonObject(new LinkedHashMap<>(rows))));

        return out.copy();
    }

    private JsonObject pr(String repo, int id)
    {
        return store.get("pull_requests").get(TfsMapper.prExternalId(repo, id));
    }

    private static JsonArray records(JsonObject page, String entity)
    {
        for (Object e : page.getJsonArray("entities"))
        {
            if (entity.equals(((JsonObject) e).getString("entity")))
            {
                return ((JsonObject) e).getJsonArray("records");
            }
        }

        return null;
    }

    private static void assertSize(JsonObject pr, int lines, int files, boolean approximate)
    {
        String what = pr.getString("number");

        assertEquals(lines, pr.getInteger("lines_changed"), what + " lines");
        assertEquals(files, pr.getInteger("files_changed"), what + " files");
        assertEquals(approximate, pr.getBoolean("size_approximate"), what + " approximate");
        assertNull(pr.getValue("size_error"), what);
    }

    private static <T> Future<T> onContext(Supplier<Future<T>> work)
    {
        Promise<T> promise = Promise.promise();

        vertx.runOnContext(v -> work.get().onComplete(promise));

        return promise.future();
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(60, TimeUnit.SECONDS);
    }
}
