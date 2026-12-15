package com.pulse.calc.core;

import com.pulse.HttpServerVerticle;
import com.pulse.calc.work.ProbeFormulas;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.TestDb;
import com.pulse.platform.jobs.SchedulerVerticle;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Two HTTP verticle instances and the scheduler on one {@link CalcCache}, wired as {@code Main} wires them:
 * the cache listens once, outside any verticle, and each verticle's CalcService calculates through it. A
 * result computed in one verticle is a hit in the others, one published event invalidates once, and a
 * verticle that is undeployed leaves the shared consumers in place.
 */
class SharedCalcCacheVerticlesTest
{
    private static TestDb db;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        ScriptCatalog catalog = ScriptCatalog.load(SharedCalcCacheVerticlesTest.class.getClassLoader(),
                List.of(ScriptCatalog.PLATFORM));

        await(MigrationRunner.migrate(db.ownerPool(), catalog));
        await(MigrationRunner.seed(db.ownerPool(), catalog, true));
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void httpInstancesAndTheSchedulerShareOneCache() throws Exception
    {
        JsonObject config = new JsonObject()
                .put("http.port", freePort())
                .put("db.searchPath", db.schema())
                .put("jobs.enabled", false)
                .put("calc.closePeriods", false);

        CalcCache cache = new CalcCache().listen(db.vertx());

        List<HttpServerVerticle> https = Collections.synchronizedList(new ArrayList<>());

        String httpId = await(db.vertx().deployVerticle(() ->
        {
            HttpServerVerticle v = new HttpServerVerticle(cache);

            https.add(v);

            return v;
        }, new DeploymentOptions().setConfig(config).setInstances(2)));

        SchedulerVerticle scheduler = new SchedulerVerticle(cache);

        String schedulerId = await(db.vertx().deployVerticle(scheduler, new DeploymentOptions().setConfig(config)));

        assertEquals(2, https.size());

        CalcService http0 = field(https.get(0), HttpServerVerticle.class, "calc");
        CalcService http1 = field(https.get(1), HttpServerVerticle.class, "calc");
        CalcService jobs = field(scheduler, SchedulerVerticle.class, "calc");

        // one service per verticle, one cache for all of them
        assertNotSame(http0, http1);
        assertNotSame(http0, jobs);

        for (CalcService calc : List.of(http0, http1, jobs))
        {
            assertSame(cache, field(calc, CalcService.class, "cache"));
        }

        Context ctx0 = field(https.get(0), AbstractVerticle.class, "context");
        Context ctx1 = field(https.get(1), AbstractVerticle.class, "context");
        Context ctxJobs = field(scheduler, AbstractVerticle.class, "context");

        // computed in one HTTP instance, a hit in the other and in the scheduler
        int runs = ProbeFormulas.RUNS.get();

        Object first = await(on(ctx0, () -> http0.get("work.probe", new JsonObject())));

        assertEquals(first, await(on(ctx1, () -> http1.get("work.probe", new JsonObject()))));
        assertEquals(first, await(on(ctxJobs, () -> jobs.get("work.probe", new JsonObject()))));
        assertEquals(runs + 1, ProbeFormulas.RUNS.get());

        // one published event: three services, one consumer set, one invalidation
        publishAndAwaitOneInvalidation(cache);

        Object second = await(on(ctx1, () -> http1.get("work.probe", new JsonObject())));

        assertEquals(second, await(on(ctx0, () -> http0.get("work.probe", new JsonObject()))));
        assertEquals(runs + 2, ProbeFormulas.RUNS.get());

        // the scheduler stops (closing its CalcService): the shared consumers stay
        await(db.vertx().undeploy(schedulerId));

        publishAndAwaitOneInvalidation(cache);

        // and so do they when every HTTP instance goes
        await(db.vertx().undeploy(httpId));

        publishAndAwaitOneInvalidation(cache);

        await(cache.close());
    }

    private static void publishAndAwaitOneInvalidation(CalcCache cache) throws Exception
    {
        long before = cache.sequence();

        CalcService.publish(db.vertx(), ProbeFormulas.PROBE_TOPIC);

        long until = System.currentTimeMillis() + 10_000;

        while (cache.sequence() < before + 2 && System.currentTimeMillis() < until)
        {
            Thread.sleep(5);
        }

        Thread.sleep(200);

        assertEquals(before + 2, cache.sequence(), "one invalidation per published event");
    }

    private static <T> Future<T> on(Context ctx, Supplier<Future<T>> work)
    {
        Promise<T> p = Promise.promise();

        ctx.runOnContext(v -> work.get().onComplete(p));

        return p.future();
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, Class<?> owner, String name) throws Exception
    {
        Field f = owner.getDeclaredField(name);

        f.setAccessible(true);

        return (T) f.get(target);
    }

    private static int freePort() throws Exception
    {
        try (ServerSocket socket = new ServerSocket(0))
        {
            return socket.getLocalPort();
        }
    }
}
