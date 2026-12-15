package com.pulse.calc.core;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The calculation cache behind one or more {@link CalcService} instances: cached results with the topics
 * they read, closed-period snapshot rows, the rule version and the period calendar in force. {@code Main}
 * creates one per application and hands it to every verticle, so the HTTP verticles and the scheduler share
 * results, in-flight calculations and invalidations. A {@link CalcService} built without one gets its own.
 *
 * <p><b>Invalidation.</b> {@link #invalidate} drops every result that read one of the topics, as
 * {@link CalcService} always did. A calculation can also finish <em>after</em> an invalidation it should
 * have been dropped by: its query read the old data, or it learned a topic from a child only after the drop
 * ran. Each invalidation therefore stamps its topics with a sequence number, and each calculation records
 * the sequence number when it starts. A calculation that has read a topic stamped at or after its start
 * ({@link #finish}) is never kept, and callers that joined it while it ran ask again once. The stamp, the
 * drop, the final check of a calculation and the topics a parent takes from a child all run under one
 * lock, so none of them can interleave with another; lookups and inserts do not take it.
 *
 * <p>{@link #listen} registers the event-bus consumers once; the owner calls {@link #close} when the
 * application stops. A verticle that stops does not unregister them.
 */
public final class CalcCache
{
    /** One cached or in-flight calculation. */
    static final class Entry
    {
        /** Its key in the map, or null for a calculation that is never cached (a closed period recomputed live). */
        final String key;

        /** {@link #seq} when it started: a topic stamped at or after this makes it stale. */
        final long started;

        /** The topics it read: its formula's, then those of every formula it called. */
        final Set<String> topics = ConcurrentHashMap.newKeySet();

        final Promise<Object> promise = Promise.promise();

        /** Set under the lock when the calculation has finished. */
        private boolean done;

        /** Set under the lock when it finished stale; callers that joined it ask again. */
        private volatile boolean stale;

        Entry(String key, long started, Set<String> topics)
        {
            this.key = key;
            this.started = started;
            this.topics.addAll(topics);
        }

        Future<Object> future()
        {
            return promise.future();
        }

        boolean stale()
        {
            return stale;
        }
    }

    private record Dated(LocalDate day, Future<PeriodCalendar> value)
    {
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    private final Map<String, Future<JsonObject>> snapshots = new ConcurrentHashMap<>();

    private final AtomicReference<Future<JsonObject>> rules = new AtomicReference<>();

    private final AtomicReference<Dated> calendar = new AtomicReference<>();

    private final AtomicLong seq = new AtomicLong();

    /** Guards {@link #stamps}, {@link #allStamp}, {@link Entry#done} and the drop/check/inherit steps. */
    private final Object lock = new Object();

    /** The sequence number of each topic's last invalidation. */
    private final Map<String, Long> stamps = new HashMap<>();

    /** The sequence number of the last invalidation that dropped everything. */
    private long allStamp = -1;

    private final List<MessageConsumer<JsonObject>> consumers = new ArrayList<>();

    // ------------------------------------------------------------------ lifecycle

    /**
     * Listens for invalidation events on {@value CalcService#INVALIDATE_ADDRESS}, and for CSV import commits
     * and undos, which drop the topic {@link CalcService#importTopic importTopic(type)} ({@link CalcService#ALL}
     * for a users import). Registers once: later calls do nothing. Returns this.
     */
    public synchronized CalcCache listen(Vertx vertx)
    {
        if (!consumers.isEmpty())
        {
            return this;
        }

        consumers.add(vertx.eventBus().<JsonObject>consumer(CalcService.INVALIDATE_ADDRESS, msg ->
        {
            JsonArray topics = msg.body() == null ? null : msg.body().getJsonArray("topics");

            if (topics != null)
            {
                invalidate(topics.stream().map(String::valueOf).toArray(String[]::new));
            }
        }));

        for (String address : List.of(CalcService.IMPORT_COMMITTED_ADDRESS, CalcService.IMPORT_UNDONE_ADDRESS))
        {
            consumers.add(vertx.eventBus().<JsonObject>consumer(address, msg ->
            {
                String type = msg.body() == null ? null : msg.body().getString("type");

                if (type != null)
                {
                    // a users import changes rosters, joining dates and which person live tool accounts count for
                    invalidate("users".equals(type) ? CalcService.ALL : CalcService.importTopic(type));
                }
            }));
        }

        return this;
    }

    /** Stops listening; {@link #listen} may register again afterwards. */
    public synchronized Future<Void> close()
    {
        List<MessageConsumer<JsonObject>> registered = List.copyOf(consumers);

        consumers.clear();

        return Future.all(registered.stream().map(MessageConsumer::unregister).toList()).mapEmpty();
    }

    // ------------------------------------------------------------------ invalidation

    /**
     * Drops every cached result that read one of {@code topics}; {@link CalcService#RULES} and
     * {@link CalcService#ALL} drop everything, {@link CalcService#SPRINTS} the calendar and
     * {@link CalcService#SNAPSHOTS} the snapshot rows. A calculation still running that read one of them is
     * not kept when it finishes.
     */
    public void invalidate(String... topics)
    {
        Set<String> ts = Set.of(topics);

        boolean all = ts.contains(CalcService.RULES) || ts.contains(CalcService.ALL);

        synchronized (lock)
        {
            long stamp = seq.incrementAndGet();

            if (all)
            {
                allStamp = stamp;
                rules.set(null);
                calendar.set(null);
                snapshots.clear();
                entries.clear();
            }
            else
            {
                ts.forEach(t -> stamps.put(t, stamp));

                if (ts.contains(CalcService.SPRINTS))
                {
                    calendar.set(null);
                }

                if (ts.contains(CalcService.SNAPSHOTS))
                {
                    snapshots.clear();
                }

                entries.values().removeIf(e -> e.topics.stream().anyMatch(ts::contains));
            }

            // a calculation that started while the drop ran has started == stamp, and is stale by it; one that
            // starts from here on is not
            seq.incrementAndGet();
        }
    }

    /** Must hold {@link #lock}. */
    private boolean isStale(Entry e)
    {
        if (allStamp >= e.started)
        {
            return true;
        }

        for (String t : e.topics)
        {
            Long stamp = stamps.get(t);

            if (stamp != null && stamp >= e.started)
            {
                return true;
            }
        }

        return false;
    }

    /** Must hold {@link #lock}: drops {@code e} when stale. */
    private void check(Entry e)
    {
        if (isStale(e))
        {
            e.stale = true;

            if (e.key != null)
            {
                entries.remove(e.key, e);
            }
        }
    }

    // ------------------------------------------------------------------ entries

    /** A new calculation, not yet in the map: its start is now. */
    Entry begin(String key, Set<String> topics)
    {
        return new Entry(key, seq.get(), topics);
    }

    /** The calculation under {@code key}, or null. */
    Entry get(String key)
    {
        return entries.get(key);
    }

    /** Puts {@code fresh} under its key unless one is there; returns the one there, or null when {@code fresh} went in. */
    Entry putIfAbsent(Entry fresh)
    {
        return entries.putIfAbsent(fresh.key, fresh);
    }

    /**
     * The calculation succeeded: it stays cached unless it read a topic invalidated since it started. Call it
     * before completing the entry's promise, so nobody reads a value that is about to be dropped.
     */
    void finish(Entry e)
    {
        synchronized (lock)
        {
            e.done = true;

            check(e);
        }
    }

    /** The calculation failed: it is dropped, so the next request computes again. */
    void fail(Entry e)
    {
        synchronized (lock)
        {
            e.done = true;
        }

        if (e.key != null)
        {
            entries.remove(e.key, e);
        }
    }

    /**
     * {@code parent} read a calculation whose topics are {@code topics}: it takes them. When the parent has already finished
     * (it did not wait for this read) it is checked again with them.
     */
    void inherit(Entry parent, Set<String> topics)
    {
        synchronized (lock)
        {
            parent.topics.addAll(topics);

            if (parent.done)
            {
                check(parent);
            }
        }
    }

    /** {@code owner} read {@code topic} directly (the calendar, a snapshot). */
    void depend(Entry owner, String topic)
    {
        inherit(owner, Set.of(topic));
    }

    /** Cached results, for diagnostics and tests. */
    int size()
    {
        return entries.size();
    }

    /** The invalidation sequence number: each {@link #invalidate} adds 2. For tests. */
    long sequence()
    {
        return seq.get();
    }

    // ------------------------------------------------------------------ memoized inputs

    /**
     * The rule version in force, loading it with {@code loader} when none is held. A load that fails, or one
     * that an invalidation replaced while it ran, never clears or overwrites a newer one.
     */
    Future<JsonObject> rules(Supplier<Future<JsonObject>> loader)
    {
        while (true)
        {
            Future<JsonObject> held = rules.get();

            if (held != null)
            {
                return held;
            }

            Promise<JsonObject> promise = Promise.promise();

            Future<JsonObject> mine = promise.future();

            if (rules.compareAndSet(null, mine))
            {
                mine.onFailure(e -> rules.compareAndSet(mine, null));

                load(loader, promise);

                return mine;
            }
        }
    }

    /** The calendar of {@code today}, loading it with {@code loader} when none is held for that day. */
    Future<PeriodCalendar> calendar(LocalDate today, Supplier<Future<PeriodCalendar>> loader)
    {
        while (true)
        {
            Dated held = calendar.get();

            if (held != null && held.day().equals(today))
            {
                return held.value();
            }

            Promise<PeriodCalendar> promise = Promise.promise();

            Dated mine = new Dated(today, promise.future());

            if (calendar.compareAndSet(held, mine))
            {
                mine.value().onFailure(e -> calendar.compareAndSet(mine, null));

                load(loader, promise);

                return mine.value();
            }
        }
    }

    /** The snapshot row of {@code key} (null when the period was never frozen), loading it with {@code loader}. */
    Future<JsonObject> snapshot(String key, Function<String, Future<JsonObject>> loader)
    {
        Future<JsonObject> held = snapshots.get(key);

        if (held != null)
        {
            return held;
        }

        Promise<JsonObject> promise = Promise.promise();

        Future<JsonObject> mine = promise.future();

        held = snapshots.putIfAbsent(key, mine);

        if (held != null)
        {
            return held;
        }

        // attached outside the map's compute, so a load that fails at once cannot update the map re-entrantly
        mine.onFailure(e -> snapshots.remove(key, mine));

        load(() -> loader.apply(key), promise);

        return mine;
    }

    private static <T> void load(Supplier<Future<T>> loader, Promise<T> promise)
    {
        try
        {
            loader.get().onComplete(promise);
        }
        catch (RuntimeException e)
        {
            promise.fail(e);
        }
    }
}
