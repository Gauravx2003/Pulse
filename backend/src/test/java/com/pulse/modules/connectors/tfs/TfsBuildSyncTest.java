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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tasks 2.3 and 2.4 of tfs-build-attribution-and-pr-cleanup: build evidence captured by {@link TfsConnector#fetchPages}
 * through the anonymized fixture server {@code live-fixtures/tfs-builds/} (shapes and messages from the 2026-12-04
 * probe), pages applied to an in-memory store that also answers {@link LiveContext#lookup}. Today is 1 Dec 2026.
 *
 * <ul>
 *   <li>PR 301: build 9301 failed on its Publish Test Results task, with 2 failed tests of 8.</li>
 *   <li>PR 302: build 9302 is gone (404); its evaluation's preview carries an agent timeout.</li>
 *   <li>PR 303: build 9303 has an empty timeline and 450 failed tests.</li>
 *   <li>Nightly: 9401 green then 9402 red on {@code master} on the same commit, 9403 a manual build, 9404 a scheduled
 *       build on a feature branch.</li>
 * </ul>
 */
class TfsBuildSyncTest
{
    private static final Instant TODAY = Instant.parse("2026-12-01T00:00:00Z");

    private static final String BUILDS = "/DefaultCollection/PRJ/_apis/build/builds";

    private static final String TEST_RUNS = "/DefaultCollection/PRJ/_apis/test/runs";

    private static Vertx vertx;

    private static LiveMockServer mock;

    /** entity → external id → the stored record. */
    private final Map<String, Map<String, JsonObject>> store = new LinkedHashMap<>();

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "tfs-builds"));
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

    // ------------------------------------------------------------------ task 2.3: PR builds

    @Test
    void aFailedPrBuildIsCapturedWithItsStageTaskAndFailedTests() throws Exception
    {
        sync(null, new JsonObject());

        JsonObject run = build(9301);

        assertEquals("failed", run.getString("result"));
        assertEquals("test", run.getString("category"));
        assertTrue(run.getBoolean("detail_captured"));
        assertFalse(run.getBoolean("tests_truncated"));
        assertEquals("refs/pull/301/merge", run.getString("branch"));
        assertEquals("3".repeat(40), run.getString("commit_id"));
        assertEquals("a1a1a1a1-0000-4000-8000-00000000000a", run.getString("requested_for_account_id"));
        assertEquals("pullRequest", run.getString("reason"), "a PR build keeps its evaluation's reason");
        assertEquals("rejected", run.getString("evaluation_status"));
        assertNotNull(run.getString("finished_at"));

        // the failed stage, job and task; the succeeded task and the Phase record are not kept
        List<JsonObject> steps = children("build_failed_steps", 9301);

        assertEquals(List.of("Stage:Build", "Job:Build job", "Task:Publish Test Results"),
                steps.stream().map(s -> s.getString("record_type") + ":" + s.getString("name")).toList());

        JsonObject task = steps.get(2);

        assertEquals("j1", task.getString("parent_record_id"));

        assertEquals(1, task.getJsonArray("errors").size(), "errors only, not warnings");

        assertTrue(task.getJsonArray("errors").getString(0).startsWith("There are one or more test failures detected"));

        assertEquals(TfsMapper.ref("build_runs", "tfs|9301"), task.getJsonObject("build_run_id"));

        // the 2 failed tests of 8, with their run's name
        List<JsonObject> tests = children("build_test_failures", 9301);

        assertEquals(2, tests.size());

        assertEquals("Core.Service.Tests.AlertTests.Test000", tests.get(0).getString("automated_test_name"));
        assertEquals("Assert.AreEqual failed. Expected:<0>. Actual:<1>.", tests.get(0).getString("error_message"));
        assertEquals("VSTest Test Run release any cpu", tests.get(0).getString("test_run_name"));
        assertEquals("tfs|9301|7301|100001", tests.get(1).getString("external_id"));
    }

    @Test
    void aDeletedBuildIsStoredFromItsPreview() throws Exception
    {
        sync(null, new JsonObject());

        JsonObject run = build(9302);

        assertTrue(mock.requests().stream().anyMatch(r -> r.getString("path").equals(BUILDS + "/9302")), "asked once");

        assertEquals("infra", run.getString("category"), "the preview's agent timeout");
        assertNull(run.getString("result"), "never read");
        assertNull(run.getValue("detail_captured"), "no timeline or test was read");
        assertEquals("Build job", run.getJsonObject("preview").getString("taskName"));

        assertTrue(children("build_failed_steps", 9302).isEmpty());

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").startsWith(BUILDS + "/9302/")
                || "vstfs:///Build/Build/9302".equals(r.getJsonObject("query").getString("buildUri"))));
    }

    @Test
    void manyFailedTestsAreCappedAt200() throws Exception
    {
        sync(null, new JsonObject());

        JsonObject run = build(9303);

        assertEquals(TfsBuildReader.MAX_TESTS, children("build_test_failures", 9303).size());
        assertTrue(run.getBoolean("tests_truncated"));
        assertTrue(run.getBoolean("detail_captured"));
        assertEquals("test", run.getString("category"), "an empty timeline, but the run counts failed tests");
        assertTrue(children("build_failed_steps", 9303).isEmpty(), "an empty timeline body is no records");

        JsonObject results = mock.requests().stream()
                .filter(r -> r.getString("path").equals(TEST_RUNS + "/7303/results")).findFirst().orElseThrow();

        assertEquals("200", results.getJsonObject("query").getString("$top"));
        assertEquals("Failed", results.getJsonObject("query").getString("outcomes"));
    }

    @Test
    void aSecondSyncMakesNoBuildCallForACompleteRow() throws Exception
    {
        JsonObject first = sync(null, new JsonObject());

        JsonObject before = snapshot();

        mock.reset();

        JsonObject second = sync(null, new JsonObject());

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").startsWith(BUILDS + "/")
                || r.getString("path").startsWith(TEST_RUNS)), "no build, timeline or test call: "
                + mock.requests().stream().map(r -> r.getString("path")).toList());

        assertEquals(before, snapshot(), "no stored row changes");

        assertEquals(first.getInteger("builds"), second.getInteger("builds"));
    }

    @Test
    void everyRequestIsAGetWithThePinnedApiVersion() throws Exception
    {
        sync(null, new JsonObject());

        assertTrue(mock.requests().stream().anyMatch(r -> r.getString("path").startsWith(TEST_RUNS)));

        mock.requests().forEach(r ->
        {
            assertEquals("GET", r.getString("method"), r.encode());

            assertEquals(TfsConnector.apiVersion(r.getString("path")), r.getJsonObject("query").getString("api-version"),
                    r.getString("path"));
        });
    }

    @Test
    void testResultsUnreadableStillStoreTheBuild() throws Exception
    {
        mock.faultOn(TEST_RUNS, LiveMockServer.status(401));

        JsonObject result = sync(null, new JsonObject());

        JsonObject run = build(9301);

        assertEquals("test", run.getString("category"), "from the Publish Test Results error");
        assertTrue(run.getBoolean("detail_captured"));
        assertEquals(3, children("build_failed_steps", 9301).size());
        assertTrue(children("build_test_failures", 9301).isEmpty());
        assertTrue(result.getInteger("buildsTestsUnreadable") > 0);
    }

    // ------------------------------------------------------------------ task 2.4: nightly and CI builds

    @Test
    void nightlyBuildsOnSharedBranchesAreStoredWithTheRedRunsFailedTest() throws Exception
    {
        sync(null, new JsonObject());

        JsonObject list = mock.requests().stream().filter(r -> r.getString("path").equals(BUILDS)).findFirst()
                .orElseThrow().getJsonObject("query");

        assertEquals("schedule,individualCI,batchedCI", list.getString("reasonFilter"));
        assertEquals("completed", list.getString("statusFilter"));
        assertEquals("finishTimeAscending", list.getString("queryOrder"));
        // a full read: 30 days back, less the 24-hour overlap
        assertEquals(TODAY.minusSeconds(31L * 86_400).toString(), list.getString("minTime"));

        JsonObject green = build(9401);

        JsonObject red = build(9402);

        assertEquals("succeeded", green.getString("result"));
        assertNull(green.getString("category"));
        assertEquals("schedule", green.getString("reason"));
        assertEquals("12", green.getString("definition_id"));
        assertEquals("core-service-nightly", green.getString("definition_name"));
        assertNull(green.getValue("pull_request_id"));
        assertNull(green.getValue("policy_blocking"));

        assertEquals("failed", red.getString("result"));
        assertEquals("test", red.getString("category"));
        assertEquals("refs/heads/master", red.getString("branch"));
        assertEquals(green.getString("commit_id"), red.getString("commit_id"), "the same commit");
        assertTrue(red.getString("url").endsWith("/_build/results?buildId=9402"));

        List<JsonObject> tests = children("build_test_failures", 9402);

        assertEquals(1, tests.size());
        assertEquals("Core.Service.Tests.SchedulerTests.Test000", tests.get(0).getString("automated_test_name"));

        // the green run gets no detail call
        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").startsWith(BUILDS + "/9401")));

        // a manual build is not stored
        assertNull(build(9403));

        // a scheduled build on a feature branch is not stored and gets no detail call
        assertNull(build(9404));

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").contains("9404")
                || "vstfs:///Build/Build/9404".equals(r.getJsonObject("query").getString("buildUri"))));
    }

    @Test
    void reReadingTheOverlapChangesNothing() throws Exception
    {
        String cursor = sync(null, new JsonObject()).getString("cursor");

        JsonObject before = snapshot();

        mock.reset();

        sync(cursor, new JsonObject());

        assertTrue(mock.requests().stream().anyMatch(r -> r.getString("path").equals(BUILDS)), "the list is read again");

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").startsWith(BUILDS + "/")
                || r.getString("path").startsWith(TEST_RUNS)), "complete rows get no detail call");

        assertEquals(before, snapshot(), "ingest counts unchanged: no stored row changes");
    }

    @Test
    void theRulesListDecidesTheSharedBranches() throws Exception
    {
        sync(null, new JsonObject(), new JsonObject().put("buildHealthBranches", new JsonArray().add("release/10.0")));

        assertNull(build(9401));
        assertNull(build(9402));

        assertTrue(mock.requests().stream().noneMatch(r -> r.getString("path").startsWith(BUILDS + "/940")));

        assertEquals(Set.of("master", "main", "dev"), TfsBuildReader.branches(new JsonObject()));

        assertEquals(Set.of("release/10.0", "dev"), TfsBuildReader.branches(new JsonObject()
                .put("buildHealthBranches", new JsonArray().add(" refs/heads/Release/10.0 ").add("dev").add(""))));

        Set<String> master = Set.of("master");

        assertTrue(TfsBuildReader.shared(new JsonObject().put("reason", "individualCI").put("sourceBranch", "refs/heads/Master"), master));
        assertFalse(TfsBuildReader.shared(new JsonObject().put("reason", "manual").put("sourceBranch", "refs/heads/master"), master));
        assertFalse(TfsBuildReader.shared(new JsonObject().put("reason", "schedule").put("sourceBranch", "refs/heads/master-old"), master));
        assertFalse(TfsBuildReader.shared(new JsonObject().put("reason", "schedule").put("sourceBranch", "refs/pull/3/merge"), master));
    }

    @Test
    void completeRowsAndTruncation()
    {
        assertFalse(TfsBuildReader.complete(null));
        assertFalse(TfsBuildReader.complete(new JsonObject().put("result", "failed")), "failed, detail not read yet");
        assertFalse(TfsBuildReader.complete(new JsonObject()), "running");
        assertTrue(TfsBuildReader.complete(new JsonObject().put("result", "failed").put("detail_captured", true)));
        assertTrue(TfsBuildReader.complete(new JsonObject().put("category", "unknown")), "deleted, from its preview");
        assertTrue(TfsBuildReader.complete(new JsonObject().put("result", "succeeded")));

        assertEquals(500, TfsBuildReader.truncate("x".repeat(900), 500).length());
        assertEquals(499, TfsBuildReader.truncate("x".repeat(499) + "😀" + "y", 500).length(),
                "a surrogate pair is never split");
        assertNull(TfsBuildReader.truncate(null, 10));

        JsonObject step = TfsBuildReader.failedSteps("tfs|1", new JsonArray().add(new JsonObject()
                .put("id", "t").put("type", "Task").put("name", "Build").put("result", "failed")
                .put("issues", new JsonArray().add(error("a".repeat(800))).add(error("b")).add(error("c"))
                        .add(error("d")).add(error("e")).add(error("f"))))).getJsonObject(0);

        assertEquals(TfsBuildReader.MAX_STEP_ERRORS, step.getJsonArray("errors").size());
        assertEquals(TfsBuildReader.STEP_ERROR_LENGTH, step.getJsonArray("errors").getString(0).length());

        JsonObject test = TfsBuildReader.testFailure("tfs|1", new JsonObject().put("id", 5),
                new JsonObject().put("id", 6).put("testCaseTitle", "Only title").put("errorMessage", "e".repeat(1500)));

        assertEquals("Only title", test.getString("automated_test_name"));
        assertEquals(TfsBuildReader.TEST_ERROR_LENGTH, test.getString("error_message").length());
    }

    // ------------------------------------------------------------------ helpers

    // ------------------------------------------------------------------ task 4.3: on-demand commit range

    /**
     * A red nightly run's commit range: one {@code git/commits} GET between the two commits, first lines only and no
     * author (context, never attribution); bad ids never reach the tool.
     */
    @Test
    void theCommitRangeOfARedRunIsReadOnDemandWithoutAuthors() throws Exception
    {
        TfsConnector connector = new TfsConnector();

        LiveContext ctx = context(new JsonObject(), new JsonObject());

        try
        {
            JsonObject range = await(onContext(() -> connector.query(ctx, TfsConnector.COMMIT_RANGE, new JsonObject()
                    .put("repositoryId", "5e3a1b7c-9d2f-4a6e-8b0c-1f4d7a2e9c11")
                    .put("fromCommit", "a".repeat(40))
                    .put("toCommit", "b".repeat(40)))));

            assertFalse(range.getBoolean("truncated"));
            assertEquals(2, range.getJsonArray("commits").size());

            JsonObject first = range.getJsonArray("commits").getJsonObject(0);

            assertEquals("b".repeat(40), first.getString("commitId"));
            assertEquals("Merged PR 302: PROJ-12 Fix order totals", first.getString("message"), "the first line only");
            assertFalse(range.encode().contains("Person") || range.encode().contains("example.com"), "no author is returned");
            assertEquals(1, mock.requests().size());

            mock.reset();

            Exception bad = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> await(onContext(() -> connector.query(ctx,
                    TfsConnector.COMMIT_RANGE, new JsonObject().put("repositoryId", "../x").put("fromCommit", "zz").put("toCommit", "b".repeat(40))))));

            assertNotNull(bad);
            assertTrue(mock.requests().isEmpty(), "bad ids never reach the tool");
        }
        finally
        {
            ctx.close();
        }
    }

    private static JsonObject error(String message)
    {
        return new JsonObject().put("type", "error").put("message", message);
    }

    private JsonObject sync(String since, JsonObject extra) throws Exception
    {
        return sync(since, extra, new JsonObject());
    }

    /** One fetchPages on a Vert.x context, its pages applied to {@link #store}. */
    private JsonObject sync(String since, JsonObject extra, JsonObject rules) throws Exception
    {
        TfsConnector connector = new TfsConnector(0, Clock.fixed(TODAY, ZoneOffset.UTC), 30);

        LiveContext ctx = context(extra, rules);

        try
        {
            return await(onContext(() -> connector.fetchPages(ctx, since, page ->
            {
                apply(page);

                return Future.succeededFuture();
            })));
        }
        finally
        {
            ctx.close();
        }
    }

    private LiveContext context(JsonObject extra, JsonObject rules)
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
                },
                () -> Future.succeededFuture(rules));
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

    private JsonObject build(long id)
    {
        return store.getOrDefault("build_runs", Map.of()).get(TfsMapper.buildExternalId(id));
    }

    /** The stored child records of one build, in insertion order. */
    private List<JsonObject> children(String entity, long buildId)
    {
        String prefix = TfsMapper.buildExternalId(buildId) + "|";

        return store.getOrDefault(entity, Map.of()).values().stream()
                .filter(r -> r.getString("external_id").startsWith(prefix)).toList();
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
