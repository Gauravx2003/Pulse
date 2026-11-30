package com.pulse.platform.live;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The stub live connector with the webhook capability (tasks 4.2 and 4.3, change
 * jira-scheduled-sync-and-webhooks), registered by the probe module as tool {@value #TOOL}. It reads and
 * syncs as {@link StubLiveConnector}. An event's id is the {@code x-stub-delivery} header, else the SHA-256
 * of the body; its type is the body's {@code type}. A body that is not a JSON object is refused. A signed
 * delivery carries {@value #SIGNATURE_HEADER}.
 */
public class StubWebhookConnector extends StubLiveConnector implements WebhookCapable
{
    public static final String TOOL = "hook";

    public static final String SIGNATURE_HEADER = "X-Stub-Signature";

    @Override
    public String tool()
    {
        return TOOL;
    }

    @Override
    public String source()
    {
        return TOOL;
    }

    @Override
    public JsonObject webhookEvent(JsonObject headers, Buffer body)
    {
        JsonObject event = new JsonObject(body);

        String id = headers.getString("x-stub-delivery");

        return new JsonObject()
                .put("eventId", id != null ? id : sha256(body.toString(StandardCharsets.UTF_8)))
                .put("type", event.getString("type", "unknown"));
    }

    @Override
    public String signatureHeader()
    {
        return SIGNATURE_HEADER;
    }

    private static String sha256(String text)
    {
        try
        {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }
}
