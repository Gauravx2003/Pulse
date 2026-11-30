package com.pulse.platform.live;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;

/**
 * The optional webhook capability of a {@link LiveConnector} (task 4.1, change
 * jira-scheduled-sync-and-webhooks design.md decision 3). A connector that implements it accepts events
 * at the public {@code POST /api/v1/webhooks/<tool>/<token>}; a connector that does not answers 404 there.
 *
 * <p>A webhook event only requests a sync (decision 4): the payload is never written as data, so
 * neither method reads anything from the tool or maps a row. The platform owns everything else: the
 * secret, the authenticity check, the {@code webhook_events} record, the mode rule and the debounce.
 *
 * <p>Rules:
 * <ul>
 *   <li>Both methods are pure and must not do I/O. {@link #webhookEvent} runs in
 *       {@code executeBlocking}, and only after the request has been authenticated.</li>
 *   <li>Inputs and outputs are {@link JsonObject}; no model classes.</li>
 *   <li>Never log the body or a header value: they may carry tool data or the signature.</li>
 * </ul>
 */
public interface WebhookCapable
{
    /**
     * The event of an authentic request: {@code {eventId, type}}.
     * <ul>
     *   <li>{@code eventId}: stable for one delivery, so a retried delivery gets the same id, and
     *       different for two different changes. Pulse records each {@code (tool, eventId)} once.</li>
     *   <li>{@code type}: the tool's own event name, e.g. {@code jira:issue_updated}.</li>
     * </ul>
     *
     * @param headers the request headers, one entry per header name <b>in lower case</b>
     *                (e.g. {@code x-atlassian-webhook-identifier}), with the first value of each
     * @param body    the raw request body, at most 2 MB
     * @throws RuntimeException when the body is not an event of this tool (e.g. not JSON); the route
     *                          then records nothing and starts no sync
     */
    JsonObject webhookEvent(JsonObject headers, Buffer body);

    /**
     * The name of the header that carries {@code sha256=<hex HMAC-SHA256 of the raw body>} keyed with
     * the webhook secret (Jira: {@code X-Hub-Signature}), or null when the tool sends no signature.
     * When the request carries this header the signature is verified; otherwise the URL token is.
     */
    String signatureHeader();
}
