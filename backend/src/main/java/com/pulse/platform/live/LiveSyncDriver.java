package com.pulse.platform.live;

import com.pulse.platform.http.ApiException;
import com.pulse.platform.ingest.SyncLogRepository;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One entry point for every live sync trigger (task 1.3, change jira-scheduled-sync-and-webhooks
 * design.md decision 1). The hourly poll, the nightly reconcile and the webhook debounce call
 * {@link #sync}; each run goes through {@link LiveSyncService}, so locking, the cursor, partial failure,
 * the sync log and cache invalidation are those of Sync now.
 *
 * <p>For an automatic trigger ({@code hourly}, {@code nightly}, {@code webhook}) the driver first checks
 * the {@code live.autoSync} switch and whether the trigger applies to the tool's sync mode:
 *
 * <pre>
 * trigger            webhooks_hourly   hourly    nightly
 * webhook            runs              ignored   ignored
 * hourly             runs              runs      not due
 * nightly (full)     runs              runs      runs
 * manual             runs              runs      runs
 * </pre>
 *
 * <p>{@link #sync} resolves to {@code {tool, trigger, outcome, total, syncLogId}}, where {@code outcome} is
 * the closed sync log's {@code success} or {@code failed}, or, with no run started and no sync log
 * entry written:
 * <ul>
 *   <li>{@code not_due}: automatic sync is off, or the trigger does not apply to the mode;</li>
 *   <li>{@code skipped}: another sync of the tool holds the lock (it is not queued);</li>
 *   <li>{@code not_connected}: the tool has no stored credentials, so no request is sent.</li>
 * </ul>
 * A failed run resolves too (the tile shows "Sync failed · code"); only an unexpected error fails.
 */
public final class LiveSyncDriver
{
    /** Config key of the automatic sync switch (spec "Automatic sync switch"); on by default. */
    public static final String AUTO_SYNC_KEY = "live.autoSync";

    /** Environment variable read when the config does not set {@link #AUTO_SYNC_KEY}. */
    public static final String AUTO_SYNC_ENV = "PULSE_LIVE_AUTO_SYNC";

    public static final String WEBHOOKS_HOURLY = "webhooks_hourly";

    public static final String HOURLY_MODE = "hourly";

    public static final String NIGHTLY_MODE = "nightly";

    /** Polled every 15 minutes and re-read nightly; the hourly poll skips it (change tfs-live-connector). */
    public static final String QUARTER_HOURLY_MODE = "quarter_hourly";

    public static final String NOT_DUE = "not_due";

    public static final String SKIPPED = "skipped";

    public static final String NOT_CONNECTED = "not_connected";

    /** The automatic triggers each sync mode accepts; {@code manual} is accepted by every mode. */
    private static final Map<String, Set<String>> ACCEPTS = Map.of(
            WEBHOOKS_HOURLY, Set.of(SyncLogRepository.WEBHOOK, SyncLogRepository.HOURLY, SyncLogRepository.NIGHTLY),
            HOURLY_MODE, Set.of(SyncLogRepository.HOURLY, SyncLogRepository.NIGHTLY),
            NIGHTLY_MODE, Set.of(SyncLogRepository.NIGHTLY),
            QUARTER_HOURLY_MODE, Set.of(SyncLogRepository.QUARTER_HOURLY, SyncLogRepository.NIGHTLY));

    private static final Set<String> TRUE = Set.of("true", "1", "yes", "on");

    private static final Set<String> FALSE = Set.of("false", "0", "no", "off");

    private final ModuleContext ctx;

    public LiveSyncDriver(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    /**
     * Syncs {@code tool} for {@code trigger}, reading everything when {@code full}. Fails with
     * {@link IllegalArgumentException} for an unknown trigger or a tool with no live connector.
     */
    public Future<JsonObject> sync(String tool, String trigger, boolean full)
    {
        if (!SyncLogRepository.TRIGGERS.contains(trigger))
        {
            return Future.failedFuture(new IllegalArgumentException("Not a sync trigger: " + trigger));
        }

        LiveConnector connector = ctx.connectors().get(tool);

        if (connector == null)
        {
            return Future.failedFuture(new IllegalArgumentException("No live connector for tool: " + tool));
        }

        return due(tool, trigger).compose(due ->
        {
            if (!due)
            {
                return Future.succeededFuture(outcome(tool, trigger, NOT_DUE));
            }

            return new LiveSyncService(ctx).run(connector, null, trigger, full)
                    .map(entry -> outcome(tool, trigger, entry.getString("outcome"))
                            .put("total", entry.getJsonObject("counts", new JsonObject()).getInteger("total", 0))
                            .put("syncLogId", entry.getString("id")))
                    .recover(err -> refused(err)
                            ? Future.succeededFuture(outcome(tool, trigger, mapped((ApiException) err)))
                            : Future.failedFuture(err));
        });
    }

    /**
     * One scheduled run (design.md decision 2): {@link #sync} for every connected live tool, one tool
     * after another, so the load on the tools and the database stays predictable. A tool with no stored
     * credentials, and every seeded tool, is not listed. Resolves to
     * {@code {tools: [{tool, outcome, total, syncLogId}]}}; a tool's failed sync is an outcome, not a
     * failure (its tile already shows "Sync failed · code"). Fails only on the run's own errors, such as
     * a database error.
     */
    public Future<JsonObject> syncConnected(String trigger, boolean full)
    {
        ConnectionStore store = ctx.connections(ctx.sql());

        JsonArray tools = new JsonArray();

        Future<Void> chain = Future.succeededFuture();

        for (String tool : ctx.connectors().tools())
        {
            chain = chain.compose(v -> store.view(tool)).compose(view ->
            {
                if (!LiveSyncService.connected(view))
                {
                    return Future.succeededFuture();
                }

                return sync(tool, trigger, full).map(out ->
                {
                    tools.add(new JsonObject()
                            .put("tool", tool)
                            .put("outcome", out.getString("outcome"))
                            .put("total", out.getInteger("total"))
                            .put("syncLogId", out.getString("syncLogId")));

                    return null;
                });
            });
        }

        return chain.map(v -> new JsonObject().put("tools", tools));
    }

    /**
     * True when {@code trigger} may sync {@code tool} now: always for {@code manual}; for an automatic
     * trigger only while {@code live.autoSync} is on and the tool's sync mode accepts it. The webhook
     * route uses this to record an event as {@code queued} or {@code ignored}.
     */
    public Future<Boolean> due(String tool, String trigger)
    {
        if (SyncLogRepository.MANUAL.equals(trigger))
        {
            return Future.succeededFuture(true);
        }

        boolean auto;

        try
        {
            auto = autoSync(ctx.config());
        }
        catch (IllegalStateException e)
        {
            return Future.failedFuture(e);
        }

        if (!auto)
        {
            return Future.succeededFuture(false);
        }

        LiveConnector connector = ctx.connectors().get(tool);

        String fallback = connector == null ? WEBHOOKS_HOURLY : connector.defaultSyncMode();

        return new SyncModeRepository(ctx.sql()).mode(tool, fallback).map(mode -> accepts(mode, trigger));
    }

    /** True when sync mode {@code mode} accepts {@code trigger} (the table above). */
    public static boolean accepts(String mode, String trigger)
    {
        if (SyncLogRepository.MANUAL.equals(trigger))
        {
            return true;
        }

        return ACCEPTS.getOrDefault(mode, Set.of()).contains(trigger);
    }

    /**
     * The {@code live.autoSync} switch: the config value, else {@link #AUTO_SYNC_ENV}, else on. Throws
     * {@link IllegalStateException} for a value that is not true or false.
     */
    public static boolean autoSync(JsonObject config)
    {
        Object fromConfig = config == null ? null : config.getValue(AUTO_SYNC_KEY);

        String raw = fromConfig != null ? fromConfig.toString() : System.getenv(AUTO_SYNC_ENV);

        if (raw == null || raw.isBlank())
        {
            return true;
        }

        String v = raw.strip().toLowerCase(Locale.ROOT);

        if (TRUE.contains(v))
        {
            return true;
        }

        if (FALSE.contains(v))
        {
            return false;
        }

        throw new IllegalStateException(AUTO_SYNC_KEY + " (" + AUTO_SYNC_ENV + ") must be true or false, not '" + raw + "'");
    }

    /** A 409 of {@link LiveSyncService}: another sync holds the lock, or the tool is not connected. */
    private static boolean refused(Throwable err)
    {
        return err instanceof ApiException e && e.status() == 409
                && ("sync_running".equals(e.code()) || NOT_CONNECTED.equals(e.code()));
    }

    private static String mapped(ApiException e)
    {
        return "sync_running".equals(e.code()) ? SKIPPED : NOT_CONNECTED;
    }

    private static JsonObject outcome(String tool, String trigger, String outcome)
    {
        return new JsonObject().put("tool", tool).put("trigger", trigger).put("outcome", outcome);
    }
}
