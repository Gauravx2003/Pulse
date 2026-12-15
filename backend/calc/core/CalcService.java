package com.pulse.calc.core;

import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * The only public entry to the calculation library (task 4.10, spec platform/calculation-engine,
 * design.md decision 5). Screens and endpoints read every number through {@link #get}; no module
 * computes a formula itself.
 *
 * <p><b>Formulas</b> come from the {@link FormulaModule} descriptors of {@code calc/core},
 * {@code calc/work} and {@code calc/people} ({@link FormulaRegistry}).
 *
 * <p><b>Cache.</b> A result is cached by formula, parameters, rule version and today. It is dropped
 * when one of the topics it read changes, its own or those of the formulas it called:
 * {@link #invalidate} locally, or {@link #publish} on the event bus ({@value #INVALIDATE_ADDRESS},
 * body {@code {"topics": [...]}}) after an import commit, a confirmation, an override or a rule change.
 * {@link #RULES} drops everything. The cache ({@link CalcCache}) may be shared: {@code Main} hands one to
 * every verticle, so instances share results, coalesce on one another's running calculations and see one
 * another's invalidations. A result computed by another instance's formulas is handed to a formula body as
 * is: a formula never changes a value it read.
 *
 * <p><b>Closed periods.</b> A periodic formula ({@link Formula#periodKinds}) asked for a closed sprint
 * or quarter answers from that period's snapshot ({@link SnapshotStore}, kind {@code period}, result
 * {@code {"<formula>": {"<person id or _>": value}}}). {@link #closeEndedPeriods} freezes every ended
 * sprint and quarter that has periodic formulas and no snapshot yet, with the rule version in force;
 * a later rule edit does not change it.
 *
 * <p>Results leave {@link #get} guarded ({@link ResultGuard}): never null, NaN, an infinity or −0.
 */
public final class CalcService
{
    private static final Logger log = LoggerFactory.getLogger(CalcService.class);

    /** Event-bus address of invalidation events: {@code {"topics": ["work.issues"]}}. */
    public static final String INVALIDATE_ADDRESS = "calc.invalidate";

    /** Rules &amp; thresholds changed: every cached result is dropped. */
    public static final String RULES = "rules";

    /** Invalidation topic that drops every cached result, e.g. after a connector sync (task 5.4). */
    public static final String ALL = "all";

    /** Sprints or releases changed (the period calendar). */
    public static final String SPRINTS = "sprints";

    /** People, joining dates or reporting lines changed. */
    public static final String PEOPLE = "people";

    /** Seeded pillars, published 360° culture ratings or culture signals changed. */
    public static final String PERFORMANCE = "performance";

    /** A snapshot was stored or replaced. */
    public static final String SNAPSHOTS = "snapshots";

    /** Published by the imports module after a CSV import commits: {@code {type, importId}} (task 16.2). */
    public static final String IMPORT_COMMITTED_ADDRESS = "pulse.imports.committed";

    /** Published by the imports module after an import is undone: {@code {type, importId}}. */
    public static final String IMPORT_UNDONE_ADDRESS = "pulse.imports.undone";

    /** No person: the subject key of a periodic formula without a {@code person} parameter. */
    public static final String NO_SUBJECT = "_";

    private final SqlExecutor sql;

    private final PulseClock clock;

    private final FormulaRegistry registry;

    /** Results, snapshot rows, rules and calendar: this instance's own, or shared with other instances. */
    private final CalcCache cache;

    /** True when {@link #cache} was created for this instance, which then also closes it. */
    private final boolean ownsCache;

    /** A service with its own cache. */
    public CalcService(SqlExecutor sql, PulseClock clock, FormulaRegistry registry)
    {
        this(sql, clock, registry, new CalcCache(), true);
    }

    /**
     * A service over {@code cache}, which other instances share (one per application, created by
     * {@code Main}). Every sharer must use the same formulas; the cache's owner listens and closes it.
     */
    public CalcService(SqlExecutor sql, PulseClock clock, FormulaRegistry registry, CalcCache cache)
    {
        this(sql, clock, registry, cache, false);
    }

    private CalcService(SqlExecutor sql, PulseClock clock, FormulaRegistry registry, CalcCache cache, boolean ownsCache)
    {
        this.sql = sql;
        this.clock = clock;
        this.registry = registry;
        this.cache = Objects.requireNonNull(cache, "cache");
        this.ownsCache = ownsCache;
    }

    /**
     * Has the cache listen for invalidation events on {@value #INVALIDATE_ADDRESS}, and for CSV import
     * commits and undos, which drop the topic {@link #importTopic importTopic(type)} ({@link CalcCache#listen});
     * a cache that already listens is left as it is. Returns this.
     */
    public CalcService listen(Vertx vertx)
    {
        cache.listen(vertx);

        return this;
    }

    /** The topic a CSV import of {@code type} changes ({@code "imports.holidays"}); list it in a formula's topics. */
    public static String importTopic(String type)
    {
        return "imports." + type;
    }

    /** Stops listening, when this instance owns its cache; a shared cache is closed by its owner. */
    public Future<Void> close()
    {
        return ownsCache ? cache.close() : Future.succeededFuture();
    }

    /** Publishes an invalidation event, e.g. after an import commit: {@code publish(vertx, "people.attendance")}. */
    public static void publish(Vertx vertx, String... topics)
    {
        vertx.eventBus().publish(INVALIDATE_ADDRESS, new JsonObject().put("topics", new JsonArray(List.of(topics))));
    }

    public FormulaRegistry registry()
    {
        return registry;
    }

    public PulseClock clock()
    {
        return clock;
    }

    // ------------------------------------------------------------------ reads

    /**
     * A formula's guarded result. Fails with {@link IllegalArgumentException} for an unknown formula or
     * period key (the HTTP layer answers 400).
     */
    public Future<Object> get(String formula, JsonObject params)
    {
        return raw(formula, params == null ? new JsonObject() : params, null, null).map(ResultGuard::guard);
    }

    /** {@link #get} for a formula known to resolve to an object. */
    public Future<JsonObject> getObject(String formula, JsonObject params)
    {
        return get(formula, params).map(v -> v instanceof JsonObject o ? o : new JsonObject().put("value", v));
    }

    /** True when a module registers {@code formula}. */
    public boolean has(String formula)
    {
        return registry.formula(formula) != null;
    }

    // ------------------------------------------------------------------ invalidation

    /** Drops every cached result that read one of {@code topics}; {@link #RULES} and {@link #ALL} drop everything. */
    public void invalidate(String... topics)
    {
        cache.invalidate(topics);
    }

    // ------------------------------------------------------------------ period close

    /**
     * Freezes every sprint and quarter that ended before today, has periodic formulas and has no
     * snapshot yet: each periodic formula for that kind, per person when it takes one, with the rule
     * version in force. A period another run froze first is skipped.
     *
     * @return the snapshot keys frozen by this call
     */
    public Future<JsonArray> closeEndedPeriods()
    {
        return rules().compose(r -> calendar().compose(cal -> raw("core.people", new JsonObject(), null, null).compose(people ->
        {
            List<JsonObject> ended = endedPeriods(cal);

            JsonArray frozen = new JsonArray();

            Future<Void> chain = Future.succeededFuture();

            for (JsonObject period : ended)
            {
                chain = chain.compose(v -> close(period, (JsonArray) people, r.getInteger("version"))
                        .map(key ->
                        {
                            if (key != null)
                            {
                                frozen.add(key);
                            }

                            return null;
                        }));
            }

            return chain.map(v ->
            {
                if (!frozen.isEmpty())
                {
                    invalidate(SNAPSHOTS);

                    log.info("Froze {} closed period(s): {}", frozen.size(), frozen);
                }

                return frozen;
            });
        })));
    }

    /** The snapshot key of a period: {@code s:S42} for a sprint, {@code q:2026-Q2} for a quarter. */
    public static String snapshotKey(JsonObject period)
    {
        if (PeriodCalendar.QUARTER.equals(period.getString("kind")))
        {
            LocalDate from = LocalDate.parse(period.getString("from"));

            return "q:" + from.getYear() + "-Q" + ((from.getMonthValue() - 1) / 3 + 1);
        }

        return period.getString("key");
    }

    /**
     * Recomputes a closed period with the rules and data in force and replaces its snapshot (spec
     * "Snapshots and rule versioning": an Admin recalculation of a named closed period with a written
     * reason). The old snapshot stays as history and the change is audited ({@code calc.recalculated}).
     * The caller checks that {@code actor} is an Admin.
     *
     * @return the new snapshot row; fails with {@link IllegalArgumentException} for a live period, a
     *         missing reason or a period with no periodic formulas, and {@link IllegalStateException}
     *         when the period was never frozen
     */
    public Future<JsonObject> recalculate(String periodKey, JsonObject actor, String reason)
    {
        return rules().compose(r -> calendar().compose(cal -> raw("core.people", new JsonObject(), null, null).compose(people ->
        {
            JsonObject period = cal.period(periodKey);

            if (period.getBoolean("live"))
            {
                return Future.failedFuture(new IllegalArgumentException("period: " + periodKey + " has not closed yet."));
            }

            String key = snapshotKey(period);

            return values(period, (JsonArray) people).compose(computed ->
            {
                if (computed == null)
                {
                    return Future.failedFuture(new IllegalArgumentException("period: " + periodKey
                            + " has no formulas to recalculate."));
                }

                return SnapshotStore.replace(sql, SnapshotStore.PERIOD, key, r.getInteger("version"),
                        inputs(period, computed, (JsonArray) people), computed, actor, reason);
            }).onSuccess(row -> invalidate(SNAPSHOTS));
        })));
    }

    /**
     * {@link #recalculate} for every closed period that has a live snapshot, one after the other, with the
     * same reason: after a change that alters many closed periods at once (a live connector re-mapping its
     * history). Each replacement keeps the old snapshot as history and is audited on its own. A period that
     * cannot be recalculated (no longer in the calendar, no formulas) is skipped and listed with its error.
     *
     * @return {@code {recalculated: [keys], skipped: [{key, error}], ms}}
     */
    public Future<JsonObject> recalculateClosed(JsonObject actor, String reason)
    {
        long started = System.currentTimeMillis();

        return SnapshotStore.liveKeys(sql, SnapshotStore.PERIOD)
                .compose(rows ->
                {
                    JsonArray recalculated = new JsonArray();

                    JsonArray skipped = new JsonArray();

                    Future<Void> chain = Future.succeededFuture();

                    for (Object row : rows)
                    {
                        String key = (String) row;

                        chain = chain.compose(v -> recalculate(key, actor, reason).transform(ar ->
                        {
                            if (ar.succeeded())
                            {
                                recalculated.add(key);
                            }
                            else
                            {
                                skipped.add(new JsonObject().put("key", key).put("error", String.valueOf(ar.cause().getMessage())));
                            }

                            return Future.<Void>succeededFuture();
                        }));
                    }

                    return chain.map(v ->
                    {
                        log.info("Recalculated {} closed period(s), skipped {}", recalculated.size(), skipped.size());

                        return new JsonObject()
                                .put("recalculated", recalculated)
                                .put("skipped", skipped)
                                .put("ms", System.currentTimeMillis() - started);
                    });
                });
    }

    private Future<String> close(JsonObject period, JsonArray people, int ruleVersion)
    {
        String key = snapshotKey(period);

        if (periodic(period.getString("kind")).isEmpty())
        {
            return Future.succeededFuture(null);
        }

        return snapshot(key).compose(existing ->
        {
            if (existing != null)
            {
                return Future.succeededFuture(null);
            }

            return values(period, people)
                    .compose(result -> SnapshotStore.freeze(sql, SnapshotStore.PERIOD, key, ruleVersion,
                            inputs(period, result, people), result, null))
                    .map(row -> key)
                    .recover(e -> e instanceof IllegalStateException
                            ? Future.succeededFuture(null)
                            : Future.failedFuture(e));
        });
    }

    private List<Formula> periodic(String kind)
    {
        return registry.formulas().stream().filter(f -> f.periodKinds().contains(kind)).toList();
    }

    /** Every periodic formula's live value for a period, per person when it takes one; null with none. */
    private Future<JsonObject> values(JsonObject period, JsonArray people)
    {
        List<Formula> periodic = periodic(period.getString("kind"));

        if (periodic.isEmpty())
        {
            return Future.succeededFuture(null);
        }

        String key = snapshotKey(period);

        JsonObject result = new JsonObject();

        Future<Void> chain = Future.succeededFuture();

        for (Formula f : periodic)
        {
            JsonObject values = new JsonObject();

            result.put(f.name(), values);

            List<String> subjects = new ArrayList<>();

            if (f.perPerson())
            {
                people.forEach(p -> subjects.add(((JsonObject) p).getString("id")));
            }
            else
            {
                subjects.add(NO_SUBJECT);
            }

            for (String subject : subjects)
            {
                JsonObject params = new JsonObject().put("period", key);

                if (!NO_SUBJECT.equals(subject))
                {
                    params.put("person", subject);
                }

                chain = chain.compose(v -> live(f, params).map(value ->
                {
                    values.put(subject, value);

                    return null;
                }));
            }
        }

        return chain.map(v -> result);
    }

    private JsonObject inputs(JsonObject period, JsonObject result, JsonArray people)
    {
        return new JsonObject()
                .put("period", period.copy())
                .put("formulas", new JsonArray(new ArrayList<>(result.fieldNames())))
                .put("people", people.size())
                .put("computedOn", today().toString());
    }

    /** Sprints that ended before today, then the quarters from the first sprint's to the one before today's. */
    private List<JsonObject> endedPeriods(PeriodCalendar cal)
    {
        LocalDate today = today();

        List<JsonObject> out = new ArrayList<>();

        LocalDate first = null;

        for (Object o : cal.sprints())
        {
            JsonObject s = (JsonObject) o;

            LocalDate from = LocalDate.parse(s.getString("from"));

            first = first == null || from.isBefore(first) ? from : first;

            if (LocalDate.parse(s.getString("to")).isBefore(today))
            {
                out.add(s);
            }
        }

        if (first != null)
        {
            LocalDate q = first.withDayOfMonth(1).withMonth((first.getMonthValue() - 1) / 3 * 3 + 1);

            while (q.plusMonths(3).minusDays(1).isBefore(today))
            {
                out.add(cal.period("q:" + q.getYear() + "-Q" + ((q.getMonthValue() - 1) / 3 + 1)));

                q = q.plusMonths(3);
            }
        }

        return out;
    }

    // ------------------------------------------------------------------ evaluation

    LocalDate today()
    {
        return clock.today();
    }

    /**
     * The raw (unguarded) value; {@code parent} is the calculation that asked, which takes the topics read.
     * {@code liveKey} names a closed period being recomputed: its snapshot is bypassed all the way down,
     * and those results are cached apart (and dropped with {@link #SNAPSHOTS}).
     */
    private Future<Object> raw(String name, JsonObject params, CalcCache.Entry parent, String liveKey)
    {
        return raw(name, params, parent, liveKey, false);
    }

    /**
     * {@link #raw}. A caller that joined a running calculation which then finishes stale (it read a topic
     * invalidated while it ran) asks once more, so it does not get a value older than the invalidation.
     */
    private Future<Object> raw(String name, JsonObject params, CalcCache.Entry parent, String liveKey, boolean retried)
    {
        Formula f = registry.formula(name);

        if (f == null)
        {
            return Future.failedFuture(new IllegalArgumentException("Unknown formula '" + name + "'"));
        }

        JsonObject p = new JsonObject();

        for (String k : f.params())
        {
            if (params.getValue(k) != null)
            {
                p.put(k, params.getValue(k));
            }
        }

        return canonicalPeriod(p).compose(cp -> rules().compose(r ->
        {
            String key = cacheKey(name, cp, r.getInteger("version")) + (liveKey == null ? "" : "|live:" + liveKey);

            CalcCache.Entry entry = cache.get(key);

            boolean joined = true;

            if (entry == null)
            {
                Set<String> topics = new HashSet<>(f.topics());

                topics.add(RULES);

                if (liveKey != null)
                {
                    topics.add(SNAPSHOTS);
                }

                CalcCache.Entry fresh = cache.begin(key, topics);

                entry = cache.putIfAbsent(fresh);

                if (entry == null)
                {
                    entry = fresh;
                    joined = false;

                    evaluate(f, cp, r, fresh, liveKey).onComplete(ar ->
                    {
                        if (ar.succeeded())
                        {
                            cache.finish(fresh);
                        }
                        else
                        {
                            cache.fail(fresh);
                        }

                        fresh.promise.handle(ar);
                    });
                }
            }

            CalcCache.Entry used = entry;

            boolean mayRetry = joined && !retried && !used.future().isComplete();

            return onCaller(used.future()).compose(v ->
            {
                if (mayRetry && used.stale())
                {
                    return raw(name, params, parent, liveKey, true);
                }

                if (parent != null)
                {
                    cache.inherit(parent, used.topics);
                }

                return Future.succeededFuture(v);
            });
        }));
    }

    /**
     * {@code future}, completed on the caller's Vert.x context. A shared calculation, rule set, calendar or
     * snapshot may be running on another verticle's event loop; its callbacks must not run the caller's code
     * there. A completed future is answered at once, with no thread hop; a caller with no context is answered
     * on the thread that completes it.
     */
    static <T> Future<T> onCaller(Future<T> future)
    {
        if (future.isComplete())
        {
            return future.succeeded() ? Future.succeededFuture(future.result()) : Future.failedFuture(future.cause());
        }

        Context caller = Vertx.currentContext();

        Promise<T> promise = Promise.promise();

        future.onComplete(ar ->
        {
            if (caller == null || caller == Vertx.currentContext())
            {
                promise.handle(ar);
            }
            else
            {
                caller.runOnContext(v -> promise.handle(ar));
            }
        });

        return promise.future();
    }

    /** A closed period of a periodic formula from its snapshot, otherwise the live computation. */
    private Future<Object> evaluate(Formula f, JsonObject params, JsonObject rules, CalcCache.Entry owner, String liveKey)
    {
        if (f.periodKinds().isEmpty() || params.getString("period") == null || params.getString("period").equals(liveKey))
        {
            return run(f, params, rules, owner, liveKey);
        }

        cache.depend(owner, SPRINTS);

        return calendar().compose(cal ->
        {
            JsonObject period = cal.period(params.getString("period"));

            if (period.getBoolean("live") || !f.periodKinds().contains(period.getString("kind")))
            {
                return run(f, params, rules, owner, liveKey);
            }

            cache.depend(owner, SNAPSHOTS);

            String subject = params.getString("person", NO_SUBJECT);

            return snapshot(snapshotKey(period)).compose(row ->
            {
                JsonObject values = row == null ? null : row.getJsonObject("result").getJsonObject(f.name());

                if (values != null && values.containsKey(subject))
                {
                    return Future.succeededFuture(ResultGuard.unguard(values.getValue(subject)));
                }

                return run(f, params, rules, owner, liveKey);
            });
        });
    }

    /** Computes live, bypassing the period's snapshot down the whole chain (to freeze or recalculate it). */
    private Future<Object> live(Formula f, JsonObject params)
    {
        return rules().compose(r ->
        {
            // never cached: only the results it reads are, under their |live: keys
            CalcCache.Entry owner = cache.begin(null, Set.of());

            return canonicalPeriod(params).compose(cp -> run(f, cp, r, owner, cp.getString("period")));
        });
    }

    private Future<Object> run(Formula f, JsonObject params, JsonObject rules, CalcCache.Entry owner, String liveKey)
    {
        try
        {
            return f.compute().apply(new FormulaContext(rules, owner, liveKey), params);
        }
        catch (RuntimeException e)
        {
            return Future.failedFuture(e);
        }
    }

    /** Rewrites a {@code period} parameter to one key per period ({@code q:Q3} and {@code q:2026-Q3} alike). */
    private Future<JsonObject> canonicalPeriod(JsonObject params)
    {
        String period = params.getString("period");

        if (period == null)
        {
            return Future.succeededFuture(params);
        }

        return calendar().compose(cal ->
        {
            try
            {
                return Future.succeededFuture(params.copy().put("period", snapshotKey(cal.period(period))));
            }
            catch (IllegalArgumentException e)
            {
                return Future.failedFuture(e);
            }
        });
    }

    private String cacheKey(String name, JsonObject params, int ruleVersion)
    {
        return name + "|" + new JsonObject(new TreeMap<>(params.getMap())).encode() + "|v" + ruleVersion + "|" + today();
    }

    // ------------------------------------------------------------------ shared inputs

    /** {@code {version, rules}} in force, shared by every instance of the cache. */
    private Future<JsonObject> rules()
    {
        return onCaller(cache.rules(() -> SnapshotStore.currentRules(sql).compose(row -> row == null
                ? Future.failedFuture(new IllegalStateException("No rule version: the base seed has not run"))
                : Future.succeededFuture(row))));
    }

    /** The period calendar of today, reloaded when today changes or the sprints do. */
    private Future<PeriodCalendar> calendar()
    {
        LocalDate today = today();

        return onCaller(cache.calendar(today, () -> loadCalendar(today)));
    }

    private Future<PeriodCalendar> loadCalendar(LocalDate today)
    {
        // name and state come from work migrations V296 and V289, the active sprint set in Pulse from V301 (it
        // reads as Jira's state active); read through to_jsonb so a schema without the work module (a test that
        // loads only other modules) still builds the calendar, with none of them
        return sql.queryList("SELECT s.key, s.number, to_jsonb(s) ->> 'name' AS name, "
                        + "CASE WHEN (to_jsonb(s) ->> 'is_manual_active')::boolean THEN 'active' ELSE to_jsonb(s) ->> 'state' END AS state, "
                        + "coalesce((to_jsonb(s) ->> 'is_manual_active')::boolean, false) AS manual, "
                        + "s.starts_on AS \"startsOn\", "
                        + "s.work_ends_on AS \"workEndsOn\", s.ends_on AS \"endsOn\" FROM sprints s ORDER BY s.starts_on")
                .compose(sprints -> sql.queryList("SELECT to_regclass('release_windows') IS NOT NULL AS windows")
                        .compose(found -> sql.queryList(found.getJsonObject(0).getBoolean("windows")
                                // the work module's view dates a release from its sprints and issues when Jira gives
                                // none (work V397); archived releases and releases nothing dates are no period
                                ? "SELECT key, name, starts_on AS \"startsOn\", ends_on AS \"endsOn\", release_date AS "
                                        + "\"releaseDate\", status FROM release_windows WHERE NOT archived AND starts_on IS NOT NULL "
                                        + "AND ends_on IS NOT NULL ORDER BY starts_on"
                                : "SELECT key, name, starts_on AS \"startsOn\", ends_on AS \"endsOn\", release_date AS "
                                        + "\"releaseDate\", status FROM releases WHERE starts_on IS NOT NULL AND ends_on IS NOT NULL "
                                        + "ORDER BY starts_on"))
                        .map(releases -> new PeriodCalendar(sprints, releases, today)));
    }

    private Future<JsonObject> snapshot(String key)
    {
        return onCaller(cache.snapshot(key, k -> SnapshotStore.find(sql, SnapshotStore.PERIOD, k)));
    }

    /** The context handed to one formula body. */
    private final class FormulaContext implements CalcContext
    {
        private final JsonObject rules;

        private final CalcCache.Entry owner;

        private final String liveKey;

        FormulaContext(JsonObject rules, CalcCache.Entry owner, String liveKey)
        {
            this.rules = rules;
            this.owner = owner;
            this.liveKey = liveKey;
        }

        @Override
        public SqlExecutor sql()
        {
            return sql;
        }

        @Override
        public LocalDate today()
        {
            return CalcService.this.today();
        }

        @Override
        public Instant now()
        {
            return clock.now().toInstant();
        }

        @Override
        public JsonObject rules()
        {
            return rules.getJsonObject("rules").copy();
        }

        @Override
        public int ruleVersion()
        {
            return rules.getInteger("version");
        }

        @Override
        public Future<PeriodCalendar> calendar()
        {
            cache.depend(owner, SPRINTS);

            return CalcService.this.calendar();
        }

        @Override
        public Future<Object> get(String formula, JsonObject params)
        {
            return raw(formula, params == null ? new JsonObject() : params, owner, liveKey);
        }

        @Override
        public Future<Object> optional(String formula, JsonObject params)
        {
            return has(formula) ? get(formula, params) : Future.succeededFuture(null);
        }
    }

    /** Formula names, for diagnostics. */
    public Collection<String> formulas()
    {
        return registry.formulas().stream().map(Formula::name).toList();
    }
}
