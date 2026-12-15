package com.pulse.calc.core;

import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One {@link CalcCache} shared by several {@link CalcService} instances on different event loops: shared
 * results and in-flight calculations, invalidation from either side, failures, stale in-flight results,
 * late dependencies, the memoized rules, calendar and snapshots, and the context callers resume on. The
 * formulas are test-only and gated, so a test decides when each calculation finishes; rules come from the
 * migrated base seed.
 */
class SharedCalcCacheTest
{
    private static final String TODAY = "2026-09-28";

    private static TestDb db;

    private static SqlExecutor sql;

    private static FormulaRegistry registry;

    private static Context a;

    private static Context b;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        ScriptCatalog catalog = ScriptCatalog.load(SharedCalcCacheTest.class.getClassLoader(), List.of(ScriptCatalog.PLATFORM));

        await(MigrationRunner.migrate(db.ownerPool(), catalog));
        await(MigrationRunner.seed(db.ownerPool(), catalog, true));

        sql = new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE));

        registry = FormulaRegistry.of(List.of(new Gates()));

        a = context();
        b = context();

        assertNotEquals(thread(a), thread(b), "the two contexts must run on different event loops");
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @BeforeEach
    void reset()
    {
        Gates.RUNS.clear();
        Gates.GATES.clear();
        Gates.FAIL.clear();
        Gates.DATA.set(0);
    }

    // ------------------------------------------------------------------ sharing

    @Test
    void twoInstancesShareResultsAndAPrivateCacheDoesNot() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        JsonObject first = (JsonObject) await(on(a, () -> one.get("gate.leaf", key("k"))));
        JsonObject second = (JsonObject) await(on(b, () -> two.get("gate.leaf", key("k"))));

        assertEquals(1, runs("leaf:k"));
        assertEquals(first, second);

        // the parent reuses the leaf the other instance computed
        await(on(b, () -> two.get("gate.parent", key("k"))));

        assertEquals(1, runs("leaf:k"));
        assertEquals(1, runs("parent:k"));

        // isolation: another cache, or a service with its own, shares nothing
        await(calc(new CalcCache()).get("gate.leaf", key("k")));
        await(new CalcService(sql, clock(), registry).get("gate.leaf", key("k")));

        assertEquals(3, runs("leaf:k"));

        // and an invalidation of one cache leaves another's results alone
        CalcService other = calc(new CalcCache());

        await(other.get("gate.leaf", key("x")));

        one.invalidate(Gates.LEAF);

        await(other.get("gate.leaf", key("x")));

        assertEquals(1, runs("leaf:x"));
    }

    @Test
    void concurrentRequestsFromTwoEventLoopsRunOnceAndResumeOnTheirOwnContext() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        Promise<Void> gate = gate("leaf:k");

        AtomicReference<Context> seenA = new AtomicReference<>();
        AtomicReference<Context> seenB = new AtomicReference<>();

        Future<Object> fromA = on(a, () -> one.get("gate.leaf", key("k")), seenA);

        awaitTrue(() -> runs("leaf:k") == 1);

        Future<Object> fromB = on(b, () -> two.get("gate.leaf", key("k")), seenB);

        Thread.sleep(50);

        assertFalse(fromA.isComplete());
        assertFalse(fromB.isComplete());

        // finish it from a's event loop: b's caller must still resume on b
        a.runOnContext(v -> gate.complete());

        assertEquals(await(fromA), await(fromB));
        assertEquals(1, runs("leaf:k"));
        assertSame(a, seenA.get());
        assertSame(b, seenB.get());
    }

    @Test
    void anInvalidationFromEitherInstanceOrTheEventBusReachesBoth() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache).listen(db.vertx());
        CalcService two = calc(cache).listen(db.vertx());

        await(one.get("gate.leaf", key("k")));

        two.invalidate(Gates.LEAF);

        await(one.get("gate.leaf", key("k")));

        assertEquals(2, runs("leaf:k"));

        one.invalidate(Gates.LEAF);

        await(two.get("gate.leaf", key("k")));

        assertEquals(3, runs("leaf:k"));

        // two listen() calls, one consumer set: a published event invalidates once
        long before = cache.sequence();

        CalcService.publish(db.vertx(), Gates.LEAF);

        awaitTrue(() -> cache.sequence() >= before + 2);

        Thread.sleep(200);

        assertEquals(before + 2, cache.sequence());

        await(one.get("gate.leaf", key("k")));

        assertEquals(4, runs("leaf:k"));

        // closing a sharer leaves the shared consumers registered
        await(two.close());

        long after = cache.sequence();

        CalcService.publish(db.vertx(), Gates.LEAF);

        awaitTrue(() -> cache.sequence() >= after + 2);

        await(cache.close());
    }

    @Test
    void aChildTopicDropsTheParentForBothInstances() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        await(one.get("gate.parent", key("k")));

        // the parent's own topic is not the leaf's: it is dropped through what it read
        two.invalidate(Gates.LEAF);

        await(one.get("gate.parent", key("k")));

        assertEquals(2, runs("parent:k"));
        assertEquals(2, runs("leaf:k"));

        // the grandparent learned the leaf's topic through the parent
        await(two.get("gate.grandparent", key("k")));

        one.invalidate(Gates.LEAF);

        await(two.get("gate.grandparent", key("k")));

        assertEquals(2, runs("grandparent:k"));
        assertEquals(3, runs("parent:k"));
    }

    @Test
    void aFailureReachesEveryWaiterAndIsNotCached() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        Gates.FAIL.add("k");

        Promise<Void> gate = gate("leaf:k");

        Future<Object> fromA = on(a, () -> one.get("gate.leaf", key("k")));

        awaitTrue(() -> runs("leaf:k") == 1);

        Future<Object> fromB = on(b, () -> two.get("gate.leaf", key("k")));

        // b joins the running calculation before it fails
        Thread.sleep(50);

        gate.complete();

        assertThrows(Exception.class, () -> await(fromA));
        assertThrows(Exception.class, () -> await(fromB));
        assertEquals(1, runs("leaf:k"));
        assertEquals(0, cache.size());

        Gates.FAIL.remove("k");

        assertNotNull(await(two.get("gate.leaf", key("k"))));
        assertEquals(2, runs("leaf:k"));
    }

    // ------------------------------------------------------------------ stale in-flight results

    @Test
    void aCalculationInvalidatedWhileRunningIsNotCached() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        Promise<Void> gate = gate("leaf:k");

        Future<Object> running = on(a, () -> one.get("gate.leaf", key("k")));

        awaitTrue(() -> runs("leaf:k") == 1);

        two.invalidate(Gates.LEAF);

        gate.complete();

        // its caller asked before the invalidation and gets the value; nobody after does
        assertEquals(1, ((JsonObject) await(running)).getInteger("run"));

        assertEquals(2, ((JsonObject) await(two.get("gate.leaf", key("k")))).getInteger("run"));
        assertEquals(2, ((JsonObject) await(one.get("gate.leaf", key("k")))).getInteger("run"));
    }

    @Test
    void aParentThatLearnsAnInvalidatedTopicAfterTheDropIsNotCachedAndItsLateJoinerAsksAgain() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        Promise<Void> leafGate = gate("leaf:k");

        // the parent waits on its leaf; it does not know the leaf's topic yet
        Future<Object> creator = on(a, () -> one.get("gate.parent", key("k")));

        awaitTrue(() -> runs("leaf:k") == 1);

        Gates.DATA.incrementAndGet();

        two.invalidate(Gates.LEAF);

        // joins the running parent after the invalidation: it must not get the parent's pre-invalidation value
        Future<Object> joiner = on(b, () -> two.get("gate.parent", key("k")));

        Thread.sleep(50);

        leafGate.complete();

        assertEquals(0, ((JsonObject) await(creator)).getInteger("data"));
        assertEquals(1, ((JsonObject) await(joiner)).getInteger("data"));

        // the stale parent was not kept; the joiner's recomputation was
        assertEquals(2, runs("parent:k"));

        assertEquals(1, ((JsonObject) await(one.get("gate.parent", key("k")))).getInteger("data"));
        assertEquals(2, runs("parent:k"));
    }

    @Test
    void aDependencyRegisteredAfterTheParentFinishedStillDropsIt() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache);
        CalcService two = calc(cache);

        // the parent finishes without waiting for its leaf, which is still running
        Promise<Void> leafGate = gate("leaf:k");

        await(on(a, () -> one.get("gate.detached", key("k"))));

        two.invalidate(Gates.LEAF);

        leafGate.complete();

        // the leaf's topic reached the finished parent after the invalidation: the parent goes
        awaitTrue(() -> cache.size() == 0 || runs("leaf:k") >= 1);

        Thread.sleep(50);

        await(one.get("gate.detached", key("k")));

        assertEquals(2, runs("detached:k"));

        // with no invalidation in between, the late topic still ties the cached parent to the leaf
        awaitTrue(() -> runs("leaf:k") == 2);

        Thread.sleep(50);

        two.invalidate(Gates.LEAF);

        await(one.get("gate.detached", key("k")));

        assertEquals(3, runs("detached:k"));
    }

    /**
     * Readers on two event loops and writers that change the data and then invalidate, all overlapping,
     * with calculations that read the data when they start and finish a little later: once it is quiet,
     * no cached value may be older than the data.
     */
    @Test
    void underOverlappingWritesAndReadsNoStaleValueStaysCached() throws Exception
    {
        CalcCache cache = new CalcCache();

        CalcService one = calc(cache).listen(db.vertx());
        CalcService two = calc(cache);

        Context writer = context();

        List<String> keys = List.of("k0", "k1", "k2");

        for (int batch = 0; batch < 40; batch++)
        {
            List<Future<?>> ops = new ArrayList<>();

            for (int i = 0; i < 30; i++)
            {
                String k = keys.get(ThreadLocalRandom.current().nextInt(keys.size()));

                ops.add(on(a, () -> one.get("gate.slowParent", key(k)).recover(e -> Future.succeededFuture())));
                ops.add(on(b, () -> two.get("gate.slowLeaf", key(k)).recover(e -> Future.succeededFuture())));
                ops.add(on(b, () -> two.get("gate.slowParent", key(k)).recover(e -> Future.succeededFuture())));

                if (i % 3 == 0)
                {
                    int kind = ThreadLocalRandom.current().nextInt(10);

                    ops.add(on(writer, () ->
                    {
                        // the write commits, then it is announced
                        Gates.DATA.incrementAndGet();

                        if (kind == 0)
                        {
                            one.invalidate(CalcService.ALL);
                        }
                        else if (kind < 4)
                        {
                            CalcService.publish(db.vertx(), Gates.SLOW);
                        }
                        else
                        {
                            (kind % 2 == 0 ? one : two).invalidate(Gates.SLOW);
                        }

                        return Future.succeededFuture();
                    }));
                }
            }

            await(Future.join(ops.stream().map(f -> (Future<?>) f).toList()));

            assertNothingStale(cache, one, two, keys, batch);
        }

        await(cache.close());
    }

    /** Once quiet (published invalidations landed), every key reads the current data through both services. */
    private static void assertNothingStale(CalcCache cache, CalcService one, CalcService two, List<String> keys, int batch)
            throws Exception
    {
        long seq;

        do
        {
            seq = cache.sequence();

            Thread.sleep(30);
        }
        while (seq != cache.sequence());

        int data = Gates.DATA.get();

        for (String k : keys)
        {
            String where = "batch " + batch + ", " + k;

            assertEquals(data, ((JsonObject) await(on(a, () -> one.get("gate.slowLeaf", key(k))))).getInteger("data"), where);
            assertEquals(data, ((JsonObject) await(on(b, () -> two.get("gate.slowParent", key(k))))).getInteger("data"), where);
            assertEquals(data, ((JsonObject) await(on(a, () -> one.get("gate.slowParent", key(k))))).getInteger("data"), where);
        }
    }

    // ------------------------------------------------------------------ memoized inputs

    @Test
    void anOldRulesLoadNeitherOverwritesNorClearsANewerOne() throws Exception
    {
        CalcCache cache = new CalcCache();

        List<Promise<JsonObject>> loads = new ArrayList<>();

        Supplier<Future<JsonObject>> loader = () ->
        {
            Promise<JsonObject> p = Promise.promise();

            loads.add(p);

            return p.future();
        };

        Future<JsonObject> old = cache.rules(loader);

        assertSame(old, cache.rules(loader));

        cache.invalidate(CalcService.RULES);

        Future<JsonObject> newer = cache.rules(loader);

        assertNotEquals(old, newer);
        assertEquals(2, loads.size());

        // the old load succeeds late: it does not replace the newer one
        loads.get(0).complete(new JsonObject().put("version", 1));

        assertSame(newer, cache.rules(loader));

        // nor, after another invalidation, does an old failure clear the newest
        cache.invalidate(CalcService.RULES);

        Future<JsonObject> newest = cache.rules(loader);

        loads.get(1).fail("old load failed");

        assertSame(newest, cache.rules(loader));
        assertEquals(3, loads.size());

        // the newest one's own failure clears it, so the next call loads again
        loads.get(2).fail("newest failed");

        Future<JsonObject> retry = cache.rules(loader);

        assertEquals(4, loads.size());

        loads.get(3).complete(new JsonObject().put("version", 2));

        assertEquals(2, await(retry).getInteger("version"));
        assertSame(retry, cache.rules(loader));

        // a loader that throws fails the call and leaves nothing held
        assertThrows(Exception.class, () -> await(new CalcCache().rules(() ->
        {
            throw new IllegalStateException("boom");
        })));
    }

    @Test
    void anOldCalendarLoadNeitherOverwritesNorClearsANewerOne() throws Exception
    {
        CalcCache cache = new CalcCache();

        LocalDate day = LocalDate.parse(TODAY);

        List<Promise<PeriodCalendar>> loads = new ArrayList<>();

        Supplier<Future<PeriodCalendar>> loader = () ->
        {
            Promise<PeriodCalendar> p = Promise.promise();

            loads.add(p);

            return p.future();
        };

        Future<PeriodCalendar> old = cache.calendar(day, loader);

        // a topic other than the sprints keeps it
        cache.invalidate(Gates.LEAF);

        assertSame(old, cache.calendar(day, loader));

        cache.invalidate(CalcService.SPRINTS);

        Future<PeriodCalendar> newer = cache.calendar(day, loader);

        assertNotEquals(old, newer);

        loads.get(0).fail("old");

        assertSame(newer, cache.calendar(day, loader));

        // a new day loads its own; the old day's late completion does not bring it back
        Future<PeriodCalendar> tomorrow = cache.calendar(day.plusDays(1), loader);

        assertNotEquals(newer, tomorrow);

        loads.get(1).fail("yesterday failed");

        assertSame(tomorrow, cache.calendar(day.plusDays(1), loader));
        assertEquals(3, loads.size());
    }

    @Test
    void anOldSnapshotLoadNeitherOverwritesNorClearsANewerOne() throws Exception
    {
        CalcCache cache = new CalcCache();

        Map<String, List<Promise<JsonObject>>> loads = new ConcurrentHashMap<>();

        java.util.function.Function<String, Future<JsonObject>> loader = k ->
        {
            Promise<JsonObject> p = Promise.promise();

            loads.computeIfAbsent(k, x -> new ArrayList<>()).add(p);

            return p.future();
        };

        Future<JsonObject> old = cache.snapshot("s:S42", loader);

        cache.invalidate(CalcService.SNAPSHOTS);

        Future<JsonObject> newer = cache.snapshot("s:S42", loader);

        assertNotEquals(old, newer);

        loads.get("s:S42").get(0).complete(new JsonObject().put("old", true));

        assertSame(newer, cache.snapshot("s:S42", loader));

        cache.invalidate(CalcService.SNAPSHOTS);

        Future<JsonObject> newest = cache.snapshot("s:S42", loader);

        loads.get("s:S42").get(1).fail("old failed");

        assertSame(newest, cache.snapshot("s:S42", loader));

        // a loader that fails at once: no re-entrant map update, nothing held
        AtomicInteger calls = new AtomicInteger();

        java.util.function.Function<String, Future<JsonObject>> failing = k ->
        {
            calls.incrementAndGet();

            return Future.failedFuture("no db");
        };

        assertThrows(Exception.class, () -> await(cache.snapshot("q:2026-Q2", failing)));
        assertThrows(Exception.class, () -> await(cache.snapshot("q:2026-Q2", failing)));
        assertEquals(2, calls.get());
    }

    // ------------------------------------------------------------------ contexts

    @Test
    void callersResumeOnTheirOwnContextOrAtOnce() throws Exception
    {
        // completed: answered at once, on the caller's thread, with no hop
        Future<String> done = CalcService.onCaller(Future.succeededFuture("x"));

        assertTrue(done.isComplete());
        assertEquals("x", done.result());

        Future<String> failed = CalcService.onCaller(Future.failedFuture("no"));

        assertTrue(failed.failed());

        // pending, asked on b, completed on a: resumes on b
        Promise<String> shared = Promise.promise();

        AtomicReference<Context> seen = new AtomicReference<>();

        Future<String> fromB = on(b, () -> CalcService.onCaller(shared.future()), seen);

        Thread.sleep(20);

        a.runOnContext(v -> shared.complete("y"));

        assertEquals("y", await(fromB));
        assertSame(b, seen.get());

        // pending, asked with no context: answered on the completing thread
        Promise<String> bare = Promise.promise();

        AtomicReference<Thread> where = new AtomicReference<>();

        CalcService.onCaller(bare.future()).onComplete(ar -> where.set(Thread.currentThread()));

        a.runOnContext(v -> bare.complete("z"));

        awaitTrue(() -> where.get() != null);

        assertEquals(thread(a), where.get());
    }

    // ------------------------------------------------------------------ helpers

    private static CalcService calc(CalcCache cache)
    {
        return new CalcService(sql, clock(), registry, cache);
    }

    private static PulseClock clock()
    {
        return PulseClock.of(Clock.systemUTC(), TODAY, false);
    }

    private static JsonObject key(String k)
    {
        return new JsonObject().put("key", k);
    }

    private static int runs(String name)
    {
        AtomicInteger n = Gates.RUNS.get(name);

        return n == null ? 0 : n.get();
    }

    private static Promise<Void> gate(String name)
    {
        Promise<Void> p = Promise.promise();

        Gates.GATES.put(name, p);

        return p;
    }

    private static <T> Future<T> on(Context ctx, Supplier<Future<T>> work)
    {
        return on(ctx, work, new AtomicReference<>());
    }

    /** Runs {@code work} on {@code ctx}; {@code seen} gets the context its result came back on. */
    private static <T> Future<T> on(Context ctx, Supplier<Future<T>> work, AtomicReference<Context> seen)
    {
        Promise<T> p = Promise.promise();

        ctx.runOnContext(v -> work.get().onComplete(ar ->
        {
            seen.set(Vertx.currentContext());

            p.handle(ar);
        }));

        return p.future();
    }

    /** A verticle's context: each deployment gets the next event loop, as each verticle of the application does. */
    private static Context context() throws Exception
    {
        Promise<Context> p = Promise.promise();

        await(db.vertx().deployVerticle(new AbstractVerticle()
        {
            @Override
            public void start()
            {
                p.complete(context);
            }
        }));

        return await(p.future());
    }

    private static Thread thread(Context ctx) throws Exception
    {
        Promise<Thread> p = Promise.promise();

        ctx.runOnContext(v -> p.complete(Thread.currentThread()));

        return await(p.future());
    }

    private static void awaitTrue(Supplier<Boolean> condition) throws Exception
    {
        long until = System.currentTimeMillis() + 10_000;

        while (!condition.get())
        {
            if (System.currentTimeMillis() > until)
            {
                throw new AssertionError("condition not met within 10 s");
            }

            Thread.sleep(5);
        }
    }

    /**
     * Test-only formulas (not named {@code *Formulas}, so discovery never finds them). Each counts its runs;
     * a gate set for {@code <formula>:<key>} holds the next run until completed. {@link #DATA} stands for the
     * stored data: a formula reads it when it starts, as a query would.
     */
    static final class Gates implements FormulaModule
    {
        static final String LEAF = "t.leaf";

        static final String SLOW = "t.slow";

        static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();

        static final Map<String, Promise<Void>> GATES = new ConcurrentHashMap<>();

        static final Set<String> FAIL = ConcurrentHashMap.newKeySet();

        static final AtomicInteger DATA = new AtomicInteger();

        @Override
        public String id()
        {
            return "gate";
        }

        @Override
        public List<Formula> formulas()
        {
            return List.of(
                    Formula.of("gate.leaf", Set.of("key"), Set.of(LEAF), Gates::leaf),
                    Formula.of("gate.parent", Set.of("key"), Set.of("t.parent"), Gates::parent),
                    Formula.of("gate.grandparent", Set.of("key"), Set.of("t.grandparent"), Gates::grandparent),
                    Formula.of("gate.detached", Set.of("key"), Set.of("t.detached"), Gates::detached),
                    Formula.of("gate.slowLeaf", Set.of("key"), Set.of(SLOW), Gates::slowLeaf),
                    Formula.of("gate.slowParent", Set.of("key"), Set.of("t.slowParent"), Gates::slowParent));
        }

        private static int run(String name)
        {
            return RUNS.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
        }

        private static Future<Void> held(String name)
        {
            Promise<Void> gate = GATES.remove(name);

            return gate == null ? Future.succeededFuture() : gate.future();
        }

        private static Future<Object> leaf(CalcContext ctx, JsonObject params)
        {
            String k = params.getString("key");

            int run = run("leaf:" + k);

            int data = DATA.get();

            return held("leaf:" + k).compose(v -> FAIL.contains(k)
                    ? Future.failedFuture(new IllegalStateException("leaf " + k + " failed"))
                    : Future.succeededFuture(new JsonObject().put("run", run).put("data", data)));
        }

        private static Future<Object> parent(CalcContext ctx, JsonObject params)
        {
            String k = params.getString("key");

            int run = run("parent:" + k);

            return ctx.get("gate.leaf", params).compose(leaf -> held("parent:" + k).map(v -> (Object) new JsonObject()
                    .put("run", run)
                    .put("leafRun", ((JsonObject) leaf).getInteger("run"))
                    .put("data", ((JsonObject) leaf).getInteger("data"))));
        }

        private static Future<Object> grandparent(CalcContext ctx, JsonObject params)
        {
            int run = run("grandparent:" + params.getString("key"));

            return ctx.get("gate.parent", params).map(p -> new JsonObject().put("run", run).put("parent", p));
        }

        /** Asks for its leaf and finishes without waiting for it. */
        private static Future<Object> detached(CalcContext ctx, JsonObject params)
        {
            int run = run("detached:" + params.getString("key"));

            ctx.get("gate.leaf", params);

            return Future.succeededFuture(new JsonObject().put("run", run));
        }

        private static Future<Object> slowLeaf(CalcContext ctx, JsonObject params)
        {
            int data = DATA.get();

            return later().map(v -> new JsonObject().put("data", data));
        }

        private static Future<Object> slowParent(CalcContext ctx, JsonObject params)
        {
            return ctx.get("gate.slowLeaf", params).compose(leaf -> later().map(v -> leaf));
        }

        /** Completes after 0–2 ms, on the current context's event loop. */
        private static Future<Void> later()
        {
            Context ctx = Vertx.currentContext();

            int ms = ThreadLocalRandom.current().nextInt(3);

            if (ctx == null || ms == 0)
            {
                return Future.succeededFuture();
            }

            Promise<Void> p = Promise.promise();

            ctx.owner().setTimer(ms, id -> p.complete());

            return p.future();
        }
    }
}
