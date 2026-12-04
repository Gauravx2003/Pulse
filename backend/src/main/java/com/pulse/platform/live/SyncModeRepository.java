package com.pulse.platform.live;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

/**
 * Reads a tool's stored sync mode ({@code integration_settings.sync_mode}, V140 of the integrations
 * module) for the live sync driver (task 1.3, change jira-scheduled-sync-and-webhooks). The integrations
 * module writes it; the platform only reads it.
 */
public final class SyncModeRepository extends BaseRepository
{
    public SyncModeRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * The tool's sync mode: {@code webhooks_hourly}, {@code hourly}, {@code nightly} or {@code quarter_hourly}. A
     * tool never saved in Settings, or a database without the integrations module, has the default
     * {@code webhooks_hourly}.
     */
    public Future<String> mode(String tool)
    {
        return mode(tool, LiveSyncDriver.WEBHOOKS_HOURLY);
    }

    /** As {@link #mode(String)}, with {@code fallback} for a tool never saved in Settings (its connector's default). */
    public Future<String> mode(String tool, String fallback)
    {
        return queryOne("SELECT to_regclass('integration_settings') IS NOT NULL AS installed", Tuple.tuple())
                .compose(found -> !found.getBoolean("installed")
                        ? Future.succeededFuture((JsonObject) null)
                        : queryOne("SELECT sync_mode FROM integration_settings WHERE tool = $1", Tuple.of(tool)))
                .map(row -> row == null ? fallback : row.getString("sync_mode"));
    }
}
