package com.pulse.platform.live;

import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.secrets.SecretBox;
import com.pulse.platform.secrets.SecretKeyException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;

/**
 * The per-tool webhook secret (task 4.2, change jira-scheduled-sync-and-webhooks design.md decisions 3
 * and 7). Pulse generates it: 32 random bytes, base64url without padding. It is the URL token of
 * {@code POST /api/v1/webhooks/<tool>/<token>} and the HMAC key of a signed delivery.
 *
 * <ul>
 *   <li>It is sealed with {@link SecretBox} in the {@code webhook_secret_*} columns of
 *       {@code integration_connections}, bound to the context {@code <tool>/webhook}, so neither the
 *       tool's API secret nor another tool's webhook secret decrypts in its place.</li>
 *   <li>The full secret leaves Pulse once, inside the URL that {@link #generate} returns; afterwards
 *       only {@code last4} is shown ({@link #view}).</li>
 *   <li>Generating again replaces it, so the old URL and signatures stop working at once.</li>
 * </ul>
 *
 * The public base URL of that URL is config {@code http.publicBaseUrl} (environment
 * {@code PULSE_PUBLIC_BASE_URL}): Pulse cannot know which of its addresses the tool can reach.
 */
public final class WebhookSecrets
{
    public static final String BASE_URL_KEY = "http.publicBaseUrl";

    public static final String BASE_URL_ENV = "PULSE_PUBLIC_BASE_URL";

    /** The public webhook route, without the tool and token. */
    public static final String PATH = "/api/v1/webhooks/";

    private static final int SECRET_BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final ConnectionRepository repo;

    private final SecretBox box;

    public WebhookSecrets(SqlExecutor sql, SecretBox box)
    {
        this.repo = new ConnectionRepository(sql);
        this.box = Objects.requireNonNull(box, "box");
    }

    /**
     * Generates a new secret for {@code tool} and stores it sealed, replacing any earlier one. Resolves
     * to {@code {token, last4, regenerated}}; {@code token} is the plain secret, for the one answer that
     * carries it. Fails with {@link SecretKeyException} (422) without a usable {@code PULSE_SECRET_KEY},
     * and with 409 {@code not_connected} when the tool has no stored connection; nothing is stored then.
     */
    public Future<JsonObject> generate(String tool)
    {
        if (!box.configured())
        {
            return Future.failedFuture(SecretKeyException.missing());
        }

        String token = newToken();

        return box.seal(context(tool), token)
                .compose(sealed -> repo.saveWebhookSecret(tool, sealed).compose(saved ->
                {
                    if (saved == null)
                    {
                        return Future.failedFuture(ApiException.conflict("not_connected",
                                "Connect this tool before generating its webhook secret."));
                    }

                    return Future.succeededFuture(new JsonObject()
                            .put("token", token)
                            .put("last4", sealed.getString("last4"))
                            .put("regenerated", Boolean.TRUE.equals(saved.getBoolean("regenerated"))));
                }));
    }

    /**
     * The plain secret of {@code tool}, to verify one webhook request. Fails with
     * {@link SecretKeyException#UNREADABLE} when there is none or it does not decrypt.
     */
    public Future<String> secret(String tool)
    {
        return repo.webhookSealed(tool).compose(row ->
        {
            if (row == null || row.getString("ciphertext") == null)
            {
                return Future.failedFuture(SecretKeyException.unreadable());
            }

            return box.open(context(tool), row.getString("ciphertext"), row.getString("iv"));
        });
    }

    /**
     * {@code {configured, last4, lastEventAt}}: what the tile detail shows of the webhook. Never the
     * secret or its URL.
     */
    public Future<JsonObject> view(String tool)
    {
        return repo.webhookView(tool).map(row -> row != null ? row : new JsonObject()
                .put("configured", false)
                .putNull("last4")
                .putNull("lastEventAt"));
    }

    /**
     * The public base URL: config {@value #BASE_URL_KEY}, else {@value #BASE_URL_ENV}, without a trailing
     * slash; null when neither is set. Throws {@link IllegalArgumentException} for a value that is not an
     * absolute {@code http} or {@code https} URL without a query or fragment.
     */
    public static String publicBaseUrl(JsonObject config)
    {
        Object fromConfig = config == null ? null : config.getValue(BASE_URL_KEY);

        String raw = fromConfig != null ? fromConfig.toString() : System.getenv(BASE_URL_ENV);

        if (raw == null || raw.isBlank())
        {
            return null;
        }

        String value = raw.strip();

        while (value.endsWith("/"))
        {
            value = value.substring(0, value.length() - 1);
        }

        URI uri;

        try
        {
            uri = new URI(value);
        }
        catch (URISyntaxException e)
        {
            throw new IllegalArgumentException(BASE_URL_KEY + " is not a URL");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);

        if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null)
        {
            throw new IllegalArgumentException(BASE_URL_KEY + " must be an http or https URL with no query, fragment or user");
        }

        return value;
    }

    /** {@code <baseUrl>/api/v1/webhooks/<tool>/<token>}. */
    public static String url(String baseUrl, String tool, String token)
    {
        return baseUrl + PATH + tool + "/" + token;
    }

    private static String context(String tool)
    {
        return tool + "/webhook";
    }

    private static String newToken()
    {
        byte[] bytes = new byte[SECRET_BYTES];

        RANDOM.nextBytes(bytes);

        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
