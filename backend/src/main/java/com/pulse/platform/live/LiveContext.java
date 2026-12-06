package com.pulse.platform.live;

import com.pulse.platform.accounts.ExternalAccountService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Objects;

/**
 * What a {@link LiveConnector} gets for one Test connection or one sync (task 24.3, design.md
 * decision 1). A service, not a data bean: the platform builds it, hands it to the connector and
 * closes it afterwards.
 *
 * <ul>
 *   <li>{@link #config()}: the saved (or submitted) non-secret config, validated against the
 *       connector's {@code configSchema}.</li>
 *   <li>{@link #secret()}: the decrypted secret, only for the duration of the call. Never log it,
 *       never put it in a batch, a result or an exception message.</li>
 *   <li>{@link #http()}: the guarded client bound to {@code allowedOrigins(config)}; the only way to
 *       reach the network.</li>
 *   <li>{@link #accounts()}: person matching; call {@code resolve} for every assignee and author.</li>
 *   <li>{@link #lookup}: read-only access to columns of rows the connector stored earlier (change
 *       tfs-live-connector), so it can skip work whose input did not change.</li>
 *   <li>{@link #rules()}: read-only access to the rule set in force (change tfs-build-attribution-and-pr-cleanup),
 *       for the few Rules values that decide what a connector reads, such as the shared build branches.</li>
 * </ul>
 */
public interface LiveContext extends AutoCloseable
{
    /** The tile id the call runs for. */
    String tool();

    JsonObject config();

    String secret();

    GuardedHttp http();

    ExternalAccountService accounts();

    /** The platform's read of stored rows behind {@link #lookup}. */
    @FunctionalInterface
    interface Lookup
    {
        Future<JsonArray> rows(String entity, String source, List<String> externalIds, List<String> columns);
    }

    /**
     * Columns of rows this tool stored earlier (its own source only), by external id: {@code [{external_id,
     * <column>...}]}, nothing for an id never stored. Read only. Without a lookup (tests, Test connection) it answers
     * nothing, which a connector must treat as "not stored yet".
     */
    default Future<JsonArray> lookup(String entity, List<String> externalIds, List<String> columns)
    {
        return Future.succeededFuture(new JsonArray());
    }

    /** The platform's read of the rule set in force behind {@link #rules}. */
    @FunctionalInterface
    interface Rules
    {
        Future<JsonObject> current();
    }

    /**
     * The rule set in force, as stored (a key never saved is absent: the connector applies its own default). Read
     * only. Without a reader (tests, Test connection) it answers an empty object.
     */
    default Future<JsonObject> rules()
    {
        return Future.succeededFuture(new JsonObject());
    }

    /** Releases the HTTP client. Idempotent. */
    @Override
    default void close()
    {
        http().close();
    }

    /** A context over the given parts; the platform (and tests, with a fake service) build it this way. */
    static LiveContext of(String tool, JsonObject config, String secret, GuardedHttp http,
                          ExternalAccountService accounts)
    {
        return of(tool, config, secret, http, accounts, null);
    }

    /** As above, with {@code lookup} reading stored rows under the source {@code tool} (null: none stored). */
    static LiveContext of(String tool, JsonObject config, String secret, GuardedHttp http,
                          ExternalAccountService accounts, Lookup lookup)
    {
        return of(tool, config, secret, http, accounts, lookup, null);
    }

    /** As above, with {@code rules} reading the rule set in force (null: none saved). */
    static LiveContext of(String tool, JsonObject config, String secret, GuardedHttp http,
                          ExternalAccountService accounts, Lookup lookup, Rules rules)
    {
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(http, "http");
        Objects.requireNonNull(accounts, "accounts");

        JsonObject frozen = config == null ? new JsonObject() : config.copy();

        return new LiveContext()
        {
            @Override
            public String tool()
            {
                return tool;
            }

            @Override
            public JsonObject config()
            {
                return frozen.copy();
            }

            @Override
            public String secret()
            {
                return secret;
            }

            @Override
            public GuardedHttp http()
            {
                return http;
            }

            @Override
            public ExternalAccountService accounts()
            {
                return accounts;
            }

            @Override
            public Future<JsonArray> lookup(String entity, List<String> externalIds, List<String> columns)
            {
                return lookup == null ? Future.succeededFuture(new JsonArray())
                        : lookup.rows(entity, tool, externalIds, columns);
            }

            @Override
            public Future<JsonObject> rules()
            {
                return rules == null ? Future.succeededFuture(new JsonObject())
                        : rules.current().map(set -> set == null ? new JsonObject() : set.copy());
            }

            @Override
            public String toString()
            {
                // never print the secret
                return "LiveContext[" + tool + "]";
            }
        };
    }
}
