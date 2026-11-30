package com.pulse.platform.live;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.4 (change jira-scheduled-sync-and-webhooks): the per-tool debounce of webhook sync requests
 * (design.md decision 5), with a sync whose completion the test controls. No database.
 */
class WebhookDebouncerTest
{
    private static final long WINDOW = 200;

    private Vertx vertx;

    /** One entry per sync call: the tool and the promise that completes it. */
    private final List<JsonObject> calls = new CopyOnWriteArrayList<>();

    private final List<Promise<JsonObject>> pending = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start()
    {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void stop() throws Exception
    {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ helpers

    /** A sync that stays running until the test completes its promise. */
    private Future<JsonObject> held(String tool)
    {
        Promise<JsonObject> promise = Promise.promise();

        calls.add(new JsonObject().put("tool", tool).put("at", System.nanoTime()));
        pending.add(promise);

        return promise.future();
    }

    /** A debouncer created on its own event-loop context, as in the scheduler verticle. */
    private WebhookDebouncer debouncer(Function<String, Future<JsonObject>> sync) throws Exception
    {
        CompletableFuture<WebhookDebouncer> made = new CompletableFuture<>();

        vertx.getOrCreateContext().runOnContext(v -> made.complete(new WebhookDebouncer(vertx, WINDOW, sync)));

        return made.get(5, TimeUnit.SECONDS);
    }

    private void complete(int call, String outcome)
    {
        pending.get(call).complete(new JsonObject().put("outcome", outcome));
    }

    private void awaitCalls(int n) throws Exception
    {
        for (int i = 0; i < 200 && calls.size() < n; i++)
        {
            Thread.sleep(10);
        }

        assertEquals(n, calls.size(), calls.toString());
    }

    /** Sends {@code n} requests from a fresh context, as one HTTP verticle instance would publish them. */
    private void requestFromAnotherContext(WebhookDebouncer debouncer, String tool, int n) throws Exception
    {
        Context other = ((io.vertx.core.impl.VertxInternal) vertx).createEventLoopContext();

        CompletableFuture<Void> sent = new CompletableFuture<>();

        other.runOnContext(v ->
        {
            for (int i = 0; i < n; i++)
            {
                debouncer.request(tool);
            }

            sent.complete(null);
        });

        sent.get(5, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------ tests

    @Test
    void twentyRequestsFromTwoContextsWithinTheWindowSyncOnce() throws Exception
    {
        WebhookDebouncer debouncer = debouncer(this::held);

        long first = System.nanoTime();

        requestFromAnotherContext(debouncer, "jira", 10);
        requestFromAnotherContext(debouncer, "jira", 10);

        awaitCalls(1);

        assertTrue(calls.get(0).getLong("at") - first >= TimeUnit.MILLISECONDS.toNanos(WINDOW - 20),
                "the sync waits for the window");

        complete(0, "success");

        Thread.sleep(WINDOW * 2);

        assertEquals(1, calls.size(), "the burst caused exactly one sync");
    }

    @Test
    void requestsDuringARunCauseExactlyOneFollowUpRun() throws Exception
    {
        WebhookDebouncer debouncer = debouncer(this::held);

        debouncer.request("jira");

        awaitCalls(1);

        // the sync is running: three more changes arrive
        debouncer.request("jira");
        debouncer.request("jira");
        debouncer.request("jira");

        Thread.sleep(WINDOW * 2);

        assertEquals(1, calls.size(), "nothing starts while the tool's sync runs");

        complete(0, "success");

        awaitCalls(2);

        complete(1, "success");

        Thread.sleep(WINDOW * 2);

        assertEquals(2, calls.size(), "one follow-up run, then nothing");
    }

    @Test
    void eachToolHasItsOwnWindow() throws Exception
    {
        WebhookDebouncer debouncer = debouncer(this::held);

        debouncer.request("jira");
        debouncer.request("github");
        debouncer.request("jira");

        awaitCalls(2);

        assertEquals(java.util.Set.of("jira", "github"), java.util.Set.copyOf(calls.stream().map(c -> c.getString("tool")).toList()),
                "one sync per tool, not one for both");
    }

    @Test
    void aSkippedSyncIsRequestedAgainAfterAnotherWindow() throws Exception
    {
        WebhookDebouncer debouncer = debouncer(this::held);

        debouncer.request("jira");

        awaitCalls(1);

        long skippedAt = System.nanoTime();

        complete(0, LiveSyncDriver.SKIPPED);

        awaitCalls(2);

        assertTrue(calls.get(1).getLong("at") - skippedAt >= TimeUnit.MILLISECONDS.toNanos(WINDOW - 20),
                "the retry waits for another window");

        complete(1, "success");

        Thread.sleep(WINDOW * 2);

        assertEquals(2, calls.size());
    }

    @Test
    void aFailedOrNotDueSyncIsNotRetriedButTheNextRequestStillSyncs() throws Exception
    {
        WebhookDebouncer debouncer = debouncer(tool ->
        {
            calls.add(new JsonObject().put("tool", tool));

            return calls.size() == 1 ? Future.failedFuture(new IllegalStateException("boom"))
                    : Future.succeededFuture(new JsonObject().put("outcome", LiveSyncDriver.NOT_DUE));
        });

        debouncer.request("jira");

        awaitCalls(1);

        Thread.sleep(WINDOW * 2);

        assertEquals(1, calls.size(), "a failure is not retried; the next hourly poll is the retry");

        debouncer.request("jira");

        awaitCalls(2);

        Thread.sleep(WINDOW * 2);

        assertEquals(2, calls.size());
    }

    @Test
    void theWindowComesFromConfigWithA30SecondDefault()
    {
        assertEquals(1500, WebhookDebouncer.debounceMs(new JsonObject().put(WebhookDebouncer.DEBOUNCE_KEY, 1500)));
        assertEquals(250, WebhookDebouncer.debounceMs(new JsonObject().put(WebhookDebouncer.DEBOUNCE_KEY, " 250 ")));

        if (System.getenv(WebhookDebouncer.DEBOUNCE_ENV) == null)
        {
            assertEquals(30_000, WebhookDebouncer.debounceMs(new JsonObject()));
        }

        assertThrows(IllegalArgumentException.class,
                () -> WebhookDebouncer.debounceMs(new JsonObject().put(WebhookDebouncer.DEBOUNCE_KEY, "soon")));
        assertThrows(IllegalArgumentException.class,
                () -> WebhookDebouncer.debounceMs(new JsonObject().put(WebhookDebouncer.DEBOUNCE_KEY, 0)));
    }
}
