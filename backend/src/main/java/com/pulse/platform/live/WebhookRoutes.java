package com.pulse.platform.live;

import com.pulse.platform.http.ApiException;
import com.pulse.platform.http.RateLimiter;
import com.pulse.platform.ingest.SyncLogRepository;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.secrets.SecretKeyException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/**
 * The public webhook receiver {@code POST /api/v1/webhooks/:tool/:token} (task 4.3, change
 * jira-scheduled-sync-and-webhooks design.md decisions 3 and 4). It is mounted before the session guard:
 * the tool authenticates with its webhook secret ({@link WebhookSecrets}), never with a session.
 *
 * <p>In front of the handler, in this order: a per-IP limit of {@value #PER_MINUTE} requests a minute
 * (429), then a body read capped at {@value #BODY_LIMIT_BYTES} bytes while it streams (413). The
 * platform's own body reader skips this path ({@code BodyLimits}), so the limit runs before any body is
 * read. Then:
 * <ol>
 *   <li>404 when the tool has no live connector or its connector is not {@link WebhookCapable}.</li>
 *   <li>The secret is opened and the request verified, both in {@code executeBlocking}: with the
 *       connector's signature header present, {@code sha256=<hex HMAC-SHA256(secret, raw body)>} must
 *       match, even when the URL token is right; without it, the URL token must equal the secret. Both
 *       comparisons take constant time. No secret, a secret that does not decrypt, or a mismatch: 401.</li>
 *   <li>Only then is the body parsed, by {@link WebhookCapable#webhookEvent} (also in
 *       {@code executeBlocking}); a body that is not an event of the tool: 400.</li>
 *   <li>The event is recorded once by {@code (tool, eventId)}: {@code duplicate} when already recorded,
 *       else {@code queued} when the tool's sync mode and {@code live.autoSync} accept webhooks
 *       ({@link LiveSyncDriver#due}), {@code ignored} otherwise.</li>
 *   <li>A new event sets the tool's last event time; a {@code queued} one publishes
 *       {@value #SYNC_REQUESTED} {@code {tool}}, which the scheduler debounces into one sync (decision 5).
 *       The request never runs a sync itself.</li>
 *   <li>200 {@code {handling}}.</li>
 * </ol>
 * A refused request records nothing. The body is never logged, and the access log shows the token as
 * {@code :token}.
 */
public final class WebhookRoutes
{
    /** Event bus address of a sync request; the scheduler verticle consumes it (task 4.4). */
    public static final String SYNC_REQUESTED = "live.sync.requested";

    /** The route, relative to the API prefix. */
    public static final String ROUTE = "/webhooks/:tool/:token";

    public static final int PER_MINUTE = 120;

    public static final long BODY_LIMIT_BYTES = 2L * 1024 * 1024;

    private static final int MAX_EVENT_ID = 200;

    private static final int MAX_TYPE = 100;

    private static final Logger log = LoggerFactory.getLogger(WebhookRoutes.class);

    private final Vertx vertx;

    /** Set once at start-up by {@link #start}, after the modules registered their connectors. */
    private volatile ModuleContext ctx;

    public WebhookRoutes(Vertx vertx)
    {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
    }

    /** Mounts the route; call before the session guard. Requests answer 503 until {@link #start}. */
    public WebhookRoutes mount(Router router, String apiPrefix, boolean trustProxy)
    {
        BodyHandler body = BodyHandler.create(false).setBodyLimit(BODY_LIMIT_BYTES);

        // the body read follows the limit, so it is wrapped as BodyLimits wraps its readers: Vert.x refuses
        // a bare BodyHandler after another handler on the same route
        router.post(apiPrefix + ROUTE)
                .handler(RateLimiter.perIp(vertx, "webhooks", PER_MINUTE, 60, trustProxy))
                .handler(body::handle)
                .handler(this::receive);

        return this;
    }

    /** Hands over the module context once the connectors are registered. */
    public void start(ModuleContext ctx)
    {
        this.ctx = Objects.requireNonNull(ctx, "ctx");
    }

    private void receive(RoutingContext rc)
    {
        ModuleContext context = ctx;

        if (context == null)
        {
            rc.fail(503, new IllegalStateException("Webhook receiver not started"));

            return;
        }

        String tool = rc.pathParam("tool");

        if (!(context.connectors().get(tool) instanceof WebhookCapable connector))
        {
            rc.fail(404, ApiException.notFound("not_found", "This tool does not accept webhooks."));

            return;
        }

        String token = rc.pathParam("token");

        Buffer body = rc.body().buffer() == null ? Buffer.buffer() : rc.body().buffer();

        String signatureHeader = connector.signatureHeader();

        String signature = signatureHeader == null ? null : rc.request().getHeader(signatureHeader);

        JsonObject headers = new JsonObject();

        rc.request().headers().names().forEach(name -> headers.put(name.toLowerCase(Locale.ROOT), rc.request().getHeader(name)));

        new WebhookSecrets(context.sql(), context.secrets()).secret(tool)
                .recover(err -> Future.failedFuture(err instanceof SecretKeyException
                        ? refused(tool, "no readable webhook secret") : err))
                .compose(secret -> vertx.executeBlocking(() -> authentic(secret, token, signature, body), false))
                .compose(ok -> ok ? Future.succeededFuture()
                        : Future.failedFuture(refused(tool, signature != null ? "signature mismatch" : "token mismatch")))
                .compose(v -> vertx.executeBlocking(() -> event(connector, headers, body), false)
                        .recover(err -> Future.failedFuture(invalid(tool))))
                .compose(event -> handle(context, tool, event))
                .onSuccess(handling -> rc.json(new JsonObject().put("handling", handling)))
                .onFailure(err -> rc.fail(err instanceof ApiException e ? e.status() : 500, err));
    }

    /** Records the event and, for a new queued one, requests a sync; resolves to its handling. */
    private Future<String> handle(ModuleContext context, String tool, JsonObject event)
    {
        WebhookEventRepository events = new WebhookEventRepository(context.sql());

        return new LiveSyncDriver(context).due(tool, SyncLogRepository.WEBHOOK)
                .compose(due -> events.record(tool, event.getString("eventId"), event.getString("type"),
                        due ? WebhookEventRepository.QUEUED : WebhookEventRepository.IGNORED))
                .compose(recorded ->
                {
                    String handling = recorded.getString("handling");

                    if (WebhookEventRepository.DUPLICATE.equals(handling))
                    {
                        return Future.succeededFuture(handling);
                    }

                    return events.touchLastEvent(tool).map(v ->
                    {
                        if (WebhookEventRepository.QUEUED.equals(handling))
                        {
                            vertx.eventBus().publish(SYNC_REQUESTED, new JsonObject().put("tool", tool));
                        }

                        return handling;
                    });
                });
    }

    /**
     * True when the request is authentic: with a signature, it must be {@code sha256=<hex>} of the raw
     * body keyed with the secret; without one, the token must be the secret. Blocking (HMAC).
     */
    static boolean authentic(String secret, String token, String signature, Buffer body)
    {
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);

        if (signature != null)
        {
            String expected = "sha256=" + HexFormat.of().formatHex(hmac(key, body.getBytes()));

            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    signature.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        }

        return token != null && MessageDigest.isEqual(key, token.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code {eventId, type}} from the connector, checked; throws for anything else. Blocking. */
    private static JsonObject event(WebhookCapable connector, JsonObject headers, Buffer body)
    {
        JsonObject event = connector.webhookEvent(headers, body);

        String eventId = event == null ? null : event.getString("eventId");

        String type = event == null ? null : event.getString("type");

        if (eventId == null || eventId.isBlank() || eventId.length() > MAX_EVENT_ID
                || type == null || type.isBlank() || type.length() > MAX_TYPE)
        {
            throw new IllegalArgumentException("Not an event");
        }

        return new JsonObject().put("eventId", eventId).put("type", type);
    }

    private static byte[] hmac(byte[] key, byte[] data)
    {
        try
        {
            Mac mac = Mac.getInstance("HmacSHA256");

            mac.init(new SecretKeySpec(key, "HmacSHA256"));

            return mac.doFinal(data);
        }
        catch (GeneralSecurityException e)
        {
            throw new IllegalStateException(e);
        }
    }

    /** 401; the reason is logged with the tool only, never the token, signature or body. */
    private static ApiException refused(String tool, String reason)
    {
        log.warn("Webhook for {} refused: {}", tool, reason);

        return ApiException.unauthorized("webhook_unauthorized", "The webhook request could not be verified.");
    }

    private static ApiException invalid(String tool)
    {
        log.warn("Webhook for {} refused: not an event of the tool", tool);

        return ApiException.badRequest("webhook_invalid", "The webhook body is not an event of this tool.");
    }
}
