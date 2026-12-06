package com.pulse.platform.live;

import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.shareddata.LocalMap;

/**
 * On-demand reads of a connected tool for a module's API answer (change tfs-build-attribution-and-pr-cleanup, task
 * 4.3): {@link LiveConnector#query} with the stored config and secret, through a guarded client bound to the
 * connector's origins, as a sync reads. Modules never import a connector; they name the tool and the question.
 *
 * <p>An answer that never changes (the commits between two commit ids) is cached in this process's shared data
 * ({@code vertx.sharedData()}, no per-instance state), keyed by tool, question and parameters, so a repeated view
 * makes no second call. Pass {@code cache = false} for anything else.
 */
public final class LiveQueryService
{
    /** The shared-data map of cached answers. */
    static final String CACHE = "pulse.live.query.cache";

    /** Most answers kept; the map is cleared when it is full (they are cheap to read again). */
    static final int CACHE_MAX = 500;

    private final ModuleContext ctx;

    public LiveQueryService(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    /**
     * The tool's answer to {@code name} with {@code params}. Fails with 409 {@code not_connected} when the tool is not
     * connected or not registered, with the connector's failure (usually a {@link LiveHttpException}) otherwise.
     */
    public Future<JsonObject> query(String tool, String name, JsonObject params, boolean cache)
    {
        if (!ctx.connectors().has(tool))
        {
            return Future.failedFuture(notConnected());
        }

        String key = tool + "|" + name + "|" + params.encode();

        LocalMap<String, String> cached = ctx.vertx().sharedData().getLocalMap(CACHE);

        String hit = cache ? cached.get(key) : null;

        if (hit != null)
        {
            return Future.succeededFuture(new JsonObject(hit));
        }

        LiveConnector connector = ctx.connectors().get(tool);

        ConnectionStore store = ctx.connections(ctx.sql());

        return store.view(tool).compose(view ->
        {
            if (!LiveSyncService.connected(view))
            {
                return Future.failedFuture(notConnected());
            }

            JsonObject config = view.getJsonObject("config", new JsonObject());

            JsonArray origins;

            try
            {
                origins = connector.allowedOrigins(config);
            }
            catch (RuntimeException e)
            {
                return Future.failedFuture(e);
            }

            return store.secret(tool).compose(secret -> GuardedHttp.create(ctx.vertx(), tool, origins, ctx.config()).compose(http ->
            {
                LiveContext live = LiveContext.of(tool, config, secret, http, ctx.accounts());

                Future<JsonObject> answer;

                try
                {
                    answer = connector.query(live, name, params);
                }
                catch (RuntimeException e)
                {
                    answer = Future.failedFuture(e);
                }

                return answer.eventually(() ->
                {
                    live.close();

                    return Future.succeededFuture();
                });
            }));
        }).onSuccess(answer ->
        {
            if (cache && answer != null)
            {
                if (cached.size() >= CACHE_MAX)
                {
                    cached.clear();
                }

                cached.put(key, answer.encode());
            }
        });
    }

    private static ApiException notConnected()
    {
        return ApiException.conflict("not_connected", "This tool is not connected.");
    }
}
