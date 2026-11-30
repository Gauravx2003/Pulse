package com.pulse.platform.live;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.Set;

/**
 * SQL of {@code webhook_events} and of the last event time in {@code integration_connections} (V191,
 * task 4.1, change jira-scheduled-sync-and-webhooks design.md decisions 3 and 6). An event row holds
 * ids, the tool's event type and how it was handled; the payload body is never stored.
 */
public final class WebhookEventRepository extends BaseRepository
{
    /** How long event rows are kept; {@code PlatformJobs}' retention purge calls {@link #purgeBefore}. */
    public static final int RETENTION_DAYS = 30;

    public static final String QUEUED = "queued";

    public static final String IGNORED = "ignored";

    public static final String DUPLICATE = "duplicate";

    private static final Set<String> RECORDED = Set.of(QUEUED, IGNORED);

    public WebhookEventRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * Records the event once by {@code (tool, eventId)} with {@code handling} ({@code queued} or
     * {@code ignored}). Resolves to {@code {id, handling}} for a new event, or to
     * {@code {handling: "duplicate"}} when the event id is already recorded for the tool; the stored row
     * is then left as it was.
     */
    public Future<JsonObject> record(String tool, String eventId, String type, String handling)
    {
        if (!RECORDED.contains(handling))
        {
            return Future.failedFuture(new IllegalArgumentException("Not a recorded handling: " + handling));
        }

        return queryOne("INSERT INTO webhook_events (tool, event_id, type, handling) VALUES ($1, $2, $3, $4) "
                        + "ON CONFLICT (tool, event_id) DO NOTHING RETURNING id::text AS id, handling",
                Tuple.of(tool, eventId, type, handling))
                .map(row -> row != null ? row : new JsonObject().put("handling", DUPLICATE));
    }

    /**
     * Sets the tool's last event time to now. Resolves to false when the tool has no connection row
     * (no webhook secret can exist then).
     */
    public Future<Boolean> touchLastEvent(String tool)
    {
        return execute("UPDATE integration_connections SET webhook_last_event_at = now() WHERE tool = $1",
                Tuple.of(tool))
                .map(n -> n > 0);
    }

    /** The tool's last authentic event time (ISO-8601), or null when no event has arrived. */
    public Future<String> lastEventAt(String tool)
    {
        return queryOne("SELECT webhook_last_event_at AS \"lastEventAt\" FROM integration_connections WHERE tool = $1",
                Tuple.of(tool))
                .map(row -> row == null ? null : row.getString("lastEventAt"));
    }

    /** Deletes every event received before {@code cutoff} (start of that day); resolves to the rows deleted. */
    public Future<Integer> purgeBefore(LocalDate cutoff)
    {
        return execute("DELETE FROM webhook_events WHERE received_at < $1::date", Tuple.of(cutoff));
    }
}
