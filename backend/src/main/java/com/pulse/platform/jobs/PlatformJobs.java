package com.pulse.platform.jobs;

import com.pulse.calc.core.PulseClock;
import com.pulse.platform.ingest.SyncLogRepository;
import com.pulse.platform.live.LiveSyncDriver;
import com.pulse.platform.live.WebhookEventRepository;
import com.pulse.platform.module.JobSpec;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.module.RetentionRule;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * The jobs the platform itself owns (task 5.5). Module jobs come from {@link
 * com.pulse.platform.module.PulseModule#jobs()}: the expiring-token check lives with the Integrations
 * module, the weekly pulse prompt and digest with Progress, the stale-signal refresh with Work and the
 * month-end reminder with Attendance.
 */
public final class PlatformJobs
{
    /** Daily purge of raw events past their retention window (spec platform/privacy-retention). */
    public static final String RETENTION_PURGE = "platform.retention-purge";

    /**
     * Hourly incremental sync of every connected live tool whose sync mode includes the hourly poll
     * (change jira-scheduled-sync-and-webhooks design.md decision 2). Minute 5 keeps it off the top of
     * the hour, where the digest and other jobs fire.
     */
    public static final String LIVE_HOURLY_POLL = "live.hourly-poll";

    /**
     * Every-15-minutes incremental sync of every connected live tool in the {@code quarter_hourly} sync mode (change
     * tfs-live-connector design.md decision 6). The hourly poll skips those tools.
     */
    public static final String LIVE_QUARTER_HOURLY_POLL = "live.quarter-hourly-poll";

    /** Nightly full re-read of every connected live tool, whatever its sync mode; before the 02:30 purge. */
    public static final String LIVE_NIGHTLY_RECONCILE = "live.nightly-reconcile";

    /** Counts key of the webhook events the purge deleted (kept {@value WebhookEventRepository#RETENTION_DAYS} days). */
    static final String WEBHOOK_EVENTS = "webhook_events";

    /** The platform's own run logs: kept as long as raw tool events. */
    static final List<RetentionRule> PLATFORM_RETENTION = List.of(
            RetentionRule.rawEvents("sync_log", "started_at"),
            RetentionRule.rawEvents("job_runs", "started_at"));

    private PlatformJobs()
    {
    }

    public static List<JobSpec> all()
    {
        return List.of(
                JobSpec.of(RETENTION_PURGE, "30 2 * * *",
                        "Deletes raw tool events older than their retention window (13 months) and webhook events older "
                                + "than 30 days; scores derived from them stay",
                        PlatformJobs::purge),
                JobSpec.of(LIVE_HOURLY_POLL, "5 * * * *",
                        "Syncs each connected live tool from its cursor, unless its sync mode is Nightly only or every "
                                + "15 minutes",
                        ctx -> new LiveSyncDriver(ctx).syncConnected(SyncLogRepository.HOURLY, false)),
                JobSpec.of(LIVE_QUARTER_HOURLY_POLL, "*/15 * * * *",
                        "Syncs each connected live tool whose sync mode is Every 15 minutes from its cursor",
                        ctx -> new LiveSyncDriver(ctx).syncConnected(SyncLogRepository.QUARTER_HOURLY, false)),
                JobSpec.of(LIVE_NIGHTLY_RECONCILE, "0 1 * * *",
                        "Re-reads everything in each connected live tool's scope, whatever its sync mode",
                        ctx -> new LiveSyncDriver(ctx).syncConnected(SyncLogRepository.NIGHTLY, true)));
    }

    /**
     * Deletes, for every retention rule of the platform and the modules, the rows dated before today
     * minus the window, then the webhook events older than 30 days. A table that is not installed is left
     * out. Counts: rows deleted per table.
     */
    static Future<JsonObject> purge(ModuleContext ctx)
    {
        List<RetentionRule> rules = new ArrayList<>(PLATFORM_RETENTION);

        if (ctx.registry() != null)
        {
            rules.addAll(ctx.registry().retention());
        }

        LocalDate today = ctx.calc().clock().today();

        JsonObject counts = new JsonObject();

        Future<Void> chain = Future.succeededFuture();

        for (RetentionRule rule : rules)
        {
            chain = chain.compose(v -> ctx.sql().queryOne("SELECT to_regclass($1)::text AS t", Tuple.of(rule.table()))
                    .compose(found ->
                    {
                        if (found == null || found.getString("t") == null)
                        {
                            return Future.succeededFuture();
                        }

                        // identifiers are checked by RetentionRule; the cut-off is a parameter
                        return ctx.sql().execute("DELETE FROM " + rule.table() + " WHERE " + rule.column() + " < $1::date",
                                        Tuple.of(today.minusMonths(rule.months())))
                                .map(n ->
                                {
                                    counts.put(rule.table(), counts.getInteger(rule.table(), 0) + n);

                                    return null;
                                });
                    }));
        }

        // webhook events (change jira-scheduled-sync-and-webhooks 4.5) keep 30 days, not months, so they are
        // not a RetentionRule. Their received_at is the real time, so the cut-off is the real date: a pinned
        // demo "today" in the past would never purge them.
        LocalDate realToday = LocalDate.now(PulseClock.ZONE);

        return chain
                .compose(v -> new WebhookEventRepository(ctx.sql())
                        .purgeBefore(realToday.minusDays(WebhookEventRepository.RETENTION_DAYS)))
                .map(deleted -> counts.put(WEBHOOK_EVENTS, deleted));
    }
}
