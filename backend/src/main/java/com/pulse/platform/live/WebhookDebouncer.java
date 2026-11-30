package com.pulse.platform.live;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Turns the webhook receiver's sync requests into one sync per burst (task 4.4, change
 * jira-scheduled-sync-and-webhooks design.md decision 5). It lives in the single scheduler verticle, so
 * every request, whichever HTTP instance received the webhook, lands here, and its per-tool state is
 * verticle-local, not per-HTTP-instance state.
 *
 * <p>Per tool:
 * <ul>
 *   <li>The first request starts a timer of {@code live.webhookDebounceMs} (default 30 s); later
 *       requests within the window are absorbed. When it fires, the tool syncs once with trigger
 *       {@code webhook}.</li>
 *   <li>A request while that sync runs flags one follow-up run, which starts as soon as the sync ends,
 *       so a change made during a run is picked up promptly. More requests during the run still give one.</li>
 *   <li>A sync {@code skipped} because another sync of the tool holds the lock (a Sync now, the nightly
 *       read) is requested again after another window: the change it was for is not yet read.</li>
 * </ul>
 * All state is touched on the context the debouncer was created on. A request lost in a restart is
 * harmless: its event row stays, and the next hourly poll reads the change.
 */
public final class WebhookDebouncer
{
    /** Config key of the debounce window in milliseconds. */
    public static final String DEBOUNCE_KEY = "live.webhookDebounceMs";

    /** Environment variable read when the config does not set {@link #DEBOUNCE_KEY}. */
    public static final String DEBOUNCE_ENV = "PULSE_LIVE_WEBHOOK_DEBOUNCE_MS";

    public static final long DEFAULT_DEBOUNCE_MS = 30_000L;

    private static final Logger log = LoggerFactory.getLogger(WebhookDebouncer.class);

    private final Vertx vertx;

    private final Context context;

    private final long debounceMs;

    private final Function<String, Future<JsonObject>> sync;

    private final Map<String, JsonObject> tools = new HashMap<>();

    /**
     * A debouncer on the current context that calls {@code sync} (tool to the driver's outcome) at most once
     * at a time per tool.
     */
    public WebhookDebouncer(Vertx vertx, long debounceMs, Function<String, Future<JsonObject>> sync)
    {
        if (debounceMs < 1)
        {
            throw new IllegalArgumentException(DEBOUNCE_KEY + " must be positive");
        }

        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.context = vertx.getOrCreateContext();
        this.debounceMs = debounceMs;
        this.sync = Objects.requireNonNull(sync, "sync");
    }

    /** The production debouncer: {@link LiveSyncDriver#sync} with trigger {@code webhook}, incremental. */
    public static WebhookDebouncer of(Vertx vertx, JsonObject config, LiveSyncDriver driver)
    {
        return new WebhookDebouncer(vertx, debounceMs(config), tool -> driver.sync(tool, "webhook", false));
    }

    /** Requests a sync of {@code tool}; safe to call from any thread. */
    public void request(String tool)
    {
        Objects.requireNonNull(tool, "tool");

        context.runOnContext(v -> onRequest(tool));
    }

    /**
     * The window: config {@value #DEBOUNCE_KEY}, else {@value #DEBOUNCE_ENV}, else 30 s. Throws
     * {@link IllegalArgumentException} for a value that is not a positive number of milliseconds.
     */
    public static long debounceMs(JsonObject config)
    {
        Object fromConfig = config == null ? null : config.getValue(DEBOUNCE_KEY);

        String raw = fromConfig != null ? fromConfig.toString() : System.getenv(DEBOUNCE_ENV);

        if (raw == null || raw.isBlank())
        {
            return DEFAULT_DEBOUNCE_MS;
        }

        long ms;

        try
        {
            ms = Long.parseLong(raw.strip().toLowerCase(Locale.ROOT));
        }
        catch (NumberFormatException e)
        {
            throw new IllegalArgumentException(DEBOUNCE_KEY + " (" + DEBOUNCE_ENV + ") must be milliseconds, not '" + raw + "'");
        }

        if (ms < 1)
        {
            throw new IllegalArgumentException(DEBOUNCE_KEY + " (" + DEBOUNCE_ENV + ") must be positive");
        }

        return ms;
    }

    // ------------------------------------------------------------------ on the context only

    private JsonObject state(String tool)
    {
        return tools.computeIfAbsent(tool, t -> new JsonObject()
                .put("armed", false)
                .put("running", false)
                .put("followUp", false));
    }

    private void onRequest(String tool)
    {
        JsonObject s = state(tool);

        if (s.getBoolean("running"))
        {
            s.put("followUp", true);

            return;
        }

        arm(tool);
    }

    /** Starts the window unless one is already open. */
    private void arm(String tool)
    {
        JsonObject s = state(tool);

        if (s.getBoolean("armed"))
        {
            return;
        }

        s.put("armed", true);

        vertx.setTimer(debounceMs, id -> context.runOnContext(v ->
        {
            s.put("armed", false);

            run(tool);
        }));
    }

    private void run(String tool)
    {
        JsonObject s = state(tool);

        s.put("running", true);

        Future<JsonObject> run;

        try
        {
            run = sync.apply(tool);
        }
        catch (RuntimeException e)
        {
            run = Future.failedFuture(e);
        }

        run.onComplete(done -> context.runOnContext(v ->
        {
            s.put("running", false);

            String outcome = done.succeeded() && done.result() != null ? done.result().getString("outcome") : null;

            if (done.failed())
            {
                log.error("Webhook sync of {} failed", tool, done.cause());
            }
            else
            {
                log.info("Webhook sync of {}: {}", tool, outcome);
            }

            if (s.getBoolean("followUp"))
            {
                // requested during the run: one more run now, which reads what changed meanwhile
                s.put("followUp", false);

                run(tool);
            }
            else if (LiveSyncDriver.SKIPPED.equals(outcome))
            {
                // another sync holds the lock; this request's change is not read yet
                arm(tool);
            }
        }));
    }
}
