package com.pulse.platform.live;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The read behind {@link LiveContext#lookup} (change tfs-live-connector, task 2.2, design.md decision 3): selected
 * columns of rows a live connector stored earlier, found by external id under the connector's own source. Read
 * only. The table and column names come from connector code, never from a request; they must still be plain lower-case
 * identifiers and are quoted, so nothing else reaches the statement. Also the read behind {@link LiveContext#rules}.
 */
public final class LiveLookupRepository extends BaseRepository
{
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    public LiveLookupRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /** {@code [{external_id, <column>...}]} of the {@code source} rows of {@code table} with these external ids. */
    public Future<JsonArray> rows(String table, String source, List<String> externalIds, List<String> columns)
    {
        if (externalIds == null || externalIds.isEmpty())
        {
            return Future.succeededFuture(new JsonArray());
        }

        if (!IDENTIFIER.matcher(table == null ? "" : table).matches()
                || columns == null || columns.isEmpty()
                || columns.stream().anyMatch(c -> c == null || !IDENTIFIER.matcher(c).matches()))
        {
            return Future.failedFuture(new IllegalArgumentException("lookup: plain table and column names only"));
        }

        StringBuilder select = new StringBuilder("SELECT external_id");

        columns.forEach(c -> select.append(", \"").append(c).append('"'));

        select.append(" FROM \"").append(table).append("\" WHERE source = $1 AND external_id = ANY($2::text[])");

        return queryList(select.toString(), Tuple.of(source, (Object) externalIds.toArray(String[]::new)));
    }

    /** The rule set in force (the newest {@code rule_versions} row), or an empty object before the base seed. */
    public Future<JsonObject> ruleSet()
    {
        return queryOne("SELECT rule_set FROM rule_versions ORDER BY version DESC LIMIT 1", Tuple.tuple())
                .map(row -> row == null || !(row.getValue("rule_set") instanceof JsonObject set) ? new JsonObject() : set);
    }
}
