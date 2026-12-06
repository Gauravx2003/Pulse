package com.pulse.platform.live;

import com.pulse.calc.core.CalcService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.ingest.ConnectorException;
import com.pulse.platform.ingest.IngestService;
import com.pulse.platform.ingest.SyncLogRepository;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretKeyException;
import io.vertx.core.Future;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Sync now for any registered live connector (task 24.6, design.md decision 4, spec
 * admin/integrations-connectors "One sync per tool at a time" and "Partial sync keeps written pages").
 * Nothing here knows a tool. One run:
 *
 * <ol>
 *   <li>Refuses with 409 {@code not_connected} when the tool has no stored secret.</li>
 *   <li>Takes the per-tool lock ({@link SyncStateRepository#lock}); a concurrent call gets 409
 *       {@code sync_running}.</li>
 *   <li>Opens a {@code sync_log} entry and decrypts the secret into the {@link LiveContext} only. A
 *       secret that does not decrypt fails the run with code {@code key} before any request.</li>
 *   <li>Calls {@code fetchPages(ctx, cursor, sink)}, or {@code fetchPages(ctx, null, sink)} for a full
 *       read; the sink ingests each page through {@link IngestService} in its own transaction, always
 *       under the connector's own source.</li>
 *   <li>Closes the {@code sync_log} entry with the counts per entity, plus any whole-number count the
 *       connector returns beside its cursor, and advances the cursor only on success.</li>
 *   <li>Publishes the {@link CalcService} invalidation event whenever a page was ingested, and
 *       {@link #SYNC_SUCCEEDED} when the run succeeded.</li>
 * </ol>
 *
 * <p>A 401, 403, 429, 5xx, timeout, refused request or bad payload stops the run: pages already
 * ingested stay, the cursor does not move, and the entry closes with outcome {@code failed} and the
 * code as its message (the tile shows "Sync failed · code"). The run then resolves (it does not fail)
 * with that entry; the caller records the credential activity. No secret reaches a log, an entry or
 * a response.
 *
 * <p>Every trigger runs this same path (change jira-scheduled-sync-and-webhooks design.md decision 1):
 * the entry records the trigger ({@code manual} for Sync now). A full read ignores the stored cursor
 * for the read only: the cursor it started from is still passed to {@link SyncStateRepository#succeed},
 * so a cursor reset during the run is not overwritten, and on success the cursor becomes the greatest
 * one the full read saw, which is never older than the stored one.
 *
 * <p>A run is also a full read when the connector's {@link LiveConnector#mappingVersion} is newer than the
 * version stored for the tool (V192): rows the tool has not changed since the cursor would otherwise keep
 * the old mapping. A successful full read records the connector's version.
 *
 * <p>A full read is resumable (V195, change jira-future-sprints): when the connector puts a {@code cursor} on a
 * page batch (its records come oldest first, so every record before the cursor is stored), the cursor is saved
 * with the mapping version after that page is ingested. A full read that fails keeps it, and the next full read
 * of the same version reads from it instead of from the start; it then counts as the full read it continues
 * (the version is recorded on success). Any successful run, and a cursor reset, clears it.
 */
public final class LiveSyncService
{
    /** A {@code running} lock not refreshed for this long belongs to a run that stopped mid-sync. */
    public static final int STALE_LOCK_SECONDS = 15 * 60;

    /**
     * Event-bus address published after every successful run, {@code {tool, trigger}}, whatever the trigger. The
     * scheduler runs the jobs declared with {@link com.pulse.platform.module.JobSpec#alsoAfterSync} for that tool.
     */
    public static final String SYNC_SUCCEEDED = "live.sync.succeeded";

    /** Code of a failure that is neither a tool answer nor a known refusal. */
    public static final String ERROR = "error";

    private static final Logger log = LoggerFactory.getLogger(LiveSyncService.class);

    private final ModuleContext ctx;

    public LiveSyncService(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    /**
     * Runs one sync of {@code connector}. Resolves to the closed {@code sync_log} row
     * ({@code outcome} {@code success} or {@code failed}); fails with 409 when the tool is not connected
     * or a sync of it is already running.
     *
     * @param triggeredBy user who clicked Sync now, or null for the system
     * @param trigger     {@code manual}, {@code hourly}, {@code nightly} or {@code webhook}
     *                    ({@link SyncLogRepository#TRIGGERS}), written to the entry
     * @param full        read every record from no cursor instead of from the stored cursor
     */
    public Future<JsonObject> run(LiveConnector connector, UUID triggeredBy, String trigger, boolean full)
    {
        if (!SyncLogRepository.TRIGGERS.contains(trigger))
        {
            return Future.failedFuture(new IllegalArgumentException("Not a sync trigger: " + trigger));
        }

        String tool = connector.tool();

        ConnectionStore store = ctx.connections(ctx.sql());

        SyncStateRepository state = new SyncStateRepository(ctx.sql());

        return store.view(tool).compose(view ->
        {
            if (!connected(view))
            {
                return Future.failedFuture(ApiException.conflict("not_connected",
                        "This tool is not connected. Test and save its credentials first."));
            }

            return state.lock(tool, STALE_LOCK_SECONDS).compose(locked ->
            {
                if (locked == null)
                {
                    return Future.failedFuture(ApiException.conflict("sync_running",
                            "A sync of this tool is already running."));
                }

                JsonObject config = view.getJsonObject("config", new JsonObject());

                // rows written by an older mapping are only re-mapped when the tool returns them again: read
                // everything once instead of only what changed since the cursor
                boolean remap = locked.getInteger("mappingVersion", 1) < connector.mappingVersion();

                // a full read that stopped part-way continues from its last stored page, when read with this mapping
                String resume = (full || remap) && Integer.valueOf(connector.mappingVersion()).equals(locked.getInteger("fullCursorVersion"))
                        ? locked.getString("fullCursor") : null;

                return locked(connector, config, locked.getString("cursor"), full || remap, resume, triggeredBy, trigger, store, state)
                        .recover(err -> state.fail(tool, ERROR).transform(v -> Future.failedFuture(err)));
            });
        });
    }

    /** True when the tool has a stored secret and is not disconnected. */
    public static boolean connected(JsonObject view)
    {
        return view != null && "connected".equals(view.getString("state"))
                && Boolean.TRUE.equals(view.getBoolean("hasSecret"));
    }

    /**
     * The run while holding the lock; every path but an unexpected database error releases it.
     * {@code cursor} is the stored one: the read starts from it unless {@code full}, and the cursor
     * update is conditional on it either way.
     */
    private Future<JsonObject> locked(LiveConnector connector, JsonObject config, String cursor, boolean full, String resume,
                                      UUID triggeredBy, String trigger, ConnectionStore store, SyncStateRepository state)
    {
        String tool = connector.tool();

        SyncLogRepository logs = new SyncLogRepository(ctx.sql());

        JsonObject entities = new JsonObject();

        return logs.start(tool, triggeredBy, false, trigger).compose(entry ->
        {
            UUID id = UUID.fromString(entry.getString("id"));

            String since = full ? resume : cursor;

            if (full && resume != null)
            {
                log.info("Live sync of {} resumes its full read from {}", tool, resume);
            }

            return read(connector, config, since, full, store, state, entities).transform(ar ->
            {
                JsonObject counts = counts(connector, entities);

                if (ar.succeeded())
                {
                    String next = ar.result() == null ? null : ar.result().getString("cursor");

                    extras(ar.result(), counts);

                    counts.put("cursor", next);

                    // a read from no cursor saw every record, so every stored row now has the current mapping
                    return logs.finish(id, "success", counts, summary(entities))
                            .compose(row -> state.succeed(tool, next, cursor)
                                    .compose(v -> since == null || full ? state.mapped(tool, connector.mappingVersion())
                                            : Future.<Void>succeededFuture())
                                    .map(row));
                }

                String code = code(ar.cause());

                // the code only: an error message could carry anything the tool or connector put there
                log.warn("Live sync of {} failed: {}", tool, code);

                return logs.finish(id, "failed", counts, code).compose(row -> state.fail(tool, code).map(row));
            }).onSuccess(row ->
            {
                if (!entities.isEmpty())
                {
                    CalcService.publish(ctx.vertx(), topics(entities));
                }

                if ("success".equals(row.getString("outcome")))
                {
                    ctx.vertx().eventBus().publish(SYNC_SUCCEEDED, new JsonObject().put("tool", tool).put("trigger", trigger));
                }
            });
        });
    }

    /**
     * Decrypts the secret, builds the context and reads every page from {@code since} (null: everything);
     * closes the context afterwards.
     */
    private Future<JsonObject> read(LiveConnector connector, JsonObject config, String since, boolean full, ConnectionStore store,
                                    SyncStateRepository state, JsonObject entities)
    {
        String tool = connector.tool();

        return store.secret(tool).compose(secret ->
        {
            JsonArray origins;

            try
            {
                origins = connector.allowedOrigins(config);
            }
            catch (RuntimeException e)
            {
                return Future.failedFuture(e);
            }

            // the client also trusts the PEM configured for the tool (live.tls.trust.<tool>), read off the event loop
            return GuardedHttp.create(ctx.vertx(), tool, origins, ctx.config())
                    .compose(http ->
                    {
                        LiveLookupRepository stored = new LiveLookupRepository(ctx.sql());

                        return fetch(connector, LiveContext.of(tool, config, secret, http, ctx.accounts(), stored::rows,
                                stored::ruleSet), since, state, entities, full);
                    });
        });
    }

    /** Runs the connector's read on {@code live} and closes it whatever the outcome. */
    private Future<JsonObject> fetch(LiveConnector connector, LiveContext live, String since, SyncStateRepository state,
                                     JsonObject entities, boolean full)
    {
        Future<JsonObject> pages;

        try
        {
            pages = connector.fetchPages(live, since, page -> ingest(connector, page, state, entities, full));
        }
        catch (RuntimeException e)
        {
            pages = Future.failedFuture(e);
        }

        return pages.eventually(v ->
        {
            live.close();

            return Future.succeededFuture();
        });
    }

    /**
     * Ingests one page in its own transaction, under the connector's source whatever the page says, so
     * a live run can never write seed rows. Adds the page's counts to {@code entities}. In a full read, the
     * page's {@code cursor} (when it has one) is then saved as the read's progress.
     */
    private Future<Void> ingest(LiveConnector connector, JsonObject page, SyncStateRepository state,
                                JsonObject entities, boolean full)
    {
        if (page == null)
        {
            return Future.failedFuture(LiveHttpException.failed(LiveHttpException.BAD_PAYLOAD, "Empty page"));
        }

        JsonObject batch = page.copy().put("source", connector.source());

        return new IngestService(ctx.sql()).ingest(batch)
                .compose(result ->
                {
                    add(entities, result.getJsonObject("entities", new JsonObject()));

                    String progress = page.getValue("cursor") instanceof String c && !c.isBlank() ? c : null;

                    return full && progress != null
                            ? state.touch(connector.tool()).compose(v -> state.progress(connector.tool(), progress, connector.mappingVersion()))
                            : state.touch(connector.tool());
                });
    }

    // ------------------------------------------------------------------ results

    /** Adds one page's {@code {table: {inserted, updated, unchanged}}} to the run's totals. */
    static void add(JsonObject totals, JsonObject page)
    {
        for (String table : page.fieldNames())
        {
            JsonObject c = page.getJsonObject(table);

            JsonObject t = totals.getJsonObject(table);

            if (t == null)
            {
                t = new JsonObject().put("inserted", 0).put("updated", 0).put("unchanged", 0);

                totals.put(table, t);
            }

            for (String key : List.of("inserted", "updated", "unchanged"))
            {
                t.put(key, t.getInteger(key) + c.getInteger(key, 0));
            }
        }
    }

    /** The {@code sync_log.counts} of a run, the same shape as a Phase 1 sync. */
    private static JsonObject counts(LiveConnector connector, JsonObject entities)
    {
        int total = 0;

        for (String table : entities.fieldNames())
        {
            total += rows(entities.getJsonObject(table));
        }

        return new JsonObject().put("source", connector.source()).put("total", total).put("entities", entities.copy());
    }

    /**
     * Copies the connector's own counts from the {@code fetchPages} result into the log's counts: every
     * whole-number field beside {@code cursor}, such as Jira's {@code truncatedWorklogs}. The platform's
     * own keys ({@code source}, {@code total}, {@code entities}, {@code cursor}) are never overwritten.
     */
    static void extras(JsonObject result, JsonObject counts)
    {
        if (result == null)
        {
            return;
        }

        for (String name : result.fieldNames())
        {
            Object value = result.getValue(name);

            boolean whole = value instanceof Integer || value instanceof Long;

            if (whole && !"cursor".equals(name) && !counts.containsKey(name))
            {
                counts.put(name, value);
            }
        }
    }

    private static int rows(JsonObject c)
    {
        return c.getInteger("inserted") + c.getInteger("updated") + c.getInteger("unchanged");
    }

    private static String summary(JsonObject entities)
    {
        List<String> parts = new ArrayList<>();

        for (String table : entities.fieldNames())
        {
            parts.add(rows(entities.getJsonObject(table)) + " " + table.replace('_', ' '));
        }

        return "Synced " + (parts.isEmpty() ? "no records" : String.join(", ", parts));
    }

    /** Every touched table as a topic, plus {@link CalcService#ALL} so no cached figure survives. */
    static String[] topics(JsonObject entities)
    {
        Set<String> topics = new LinkedHashSet<>();

        topics.add(CalcService.ALL);
        topics.addAll(entities.fieldNames());

        return topics.toArray(String[]::new);
    }

    /**
     * The code the tile shows after "Sync failed · ": the HTTP status ({@code 401}, {@code 429},
     * {@code 500}), a guard code ({@code timeout}, {@code redirect}, {@code origin}, ...), {@code key}
     * for a secret that can't be decrypted, {@code bad_payload} for a page that is not a valid batch,
     * else {@code error}. Never a message.
     */
    static String code(Throwable err)
    {
        if (err instanceof LiveHttpException e)
        {
            return e.code();
        }

        if (err instanceof SecretKeyException)
        {
            return SecretKeyException.SYNC_ERROR;
        }

        if (err instanceof ConnectorException c)
        {
            return c.status() > 0 ? String.valueOf(c.status()) : ERROR;
        }

        if (err instanceof IllegalArgumentException || err instanceof ClassCastException
                || err instanceof DecodeException || err instanceof NullPointerException)
        {
            return LiveHttpException.BAD_PAYLOAD;
        }

        return ERROR;
    }
}
