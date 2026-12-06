package com.pulse.modules.work;

import com.pulse.calc.work.TeamViews;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.policy.Scope;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Links the End date pushed violations to the workload breakdowns: the issues behind a day of the Team utilization
 * heatmap and of Daily load on Work items. Each issue line with a push not ignored gets {@code push}
 * ({@link TeamViews#pushSummary} plus {@code canReview}, by {@link HygieneService#canReview}'s rule), and each day its
 * {@code pushedHours}, the part of its hours on those issues; the day's utilization is unchanged.
 *
 * <p>The violations are read on every request, after the cached formula: a review made on the screen shows on the
 * next read without waiting for the formula's cache.
 */
public final class PushLinks
{
    private PushLinks()
    {
    }

    /**
     * Marks every day of {@code days} (each holding its issue lines under {@code issues}) in place, so pass copies
     * of cached results. {@code scope} is the user's person scope, for {@code canReview}.
     */
    public static Future<Void> attach(SqlExecutor sql, JsonObject user, Scope scope, List<JsonObject> days)
    {
        Set<UUID> ids = new LinkedHashSet<>();

        for (JsonObject day : days)
        {
            for (Object item : day.getJsonArray("issues", new JsonArray()))
            {
                // hours on no issue have no id (a calc result never holds a null: the guard would mark it)
                if (((JsonObject) item).getValue("issueId") instanceof String id)
                {
                    ids.add(UUID.fromString(id));
                }
            }
        }

        if (ids.isEmpty())
        {
            return Future.succeededFuture();
        }

        return new HygieneRepository(sql).pushViolations(ids.toArray(UUID[]::new)).map(rows ->
        {
            Map<String, JsonObject> pushes = summaries(user, scope, rows);

            for (JsonObject day : days)
            {
                if (day.getValue("issues") instanceof JsonArray issues)
                {
                    day.put("pushedHours", TeamViews.markPushed(issues, pushes));
                }
            }

            return null;
        });
    }

    /** Issue id -> its push summary with {@code canReview}: true when the user may review every push in it. */
    static Map<String, JsonObject> summaries(JsonObject user, Scope scope, JsonArray rows)
    {
        Map<String, JsonArray> byIssue = new LinkedHashMap<>();

        Map<String, Boolean> reviewable = new HashMap<>();

        for (Object item : rows)
        {
            JsonObject row = ((JsonObject) item).copy();

            if (row.getValue("detail") instanceof String text)
            {
                row.put("detail", new JsonObject(text));
            }

            String issueId = row.getString("issueId");

            byIssue.computeIfAbsent(issueId, k -> new JsonArray()).add(row);

            boolean may = !HygieneService.own(user, row) && HygieneService.canReview(user, row.getString("personId"), scope);

            reviewable.merge(issueId, may, Boolean::logicalAnd);
        }

        Map<String, JsonObject> out = new HashMap<>();

        byIssue.forEach((issueId, list) ->
        {
            JsonObject summary = TeamViews.pushSummary(list);

            if (summary != null)
            {
                out.put(issueId, summary.put("canReview", reviewable.getOrDefault(issueId, false)));
            }
        });

        return out;
    }

    /** The day breakdowns of heatmap rows ({@code [{cells: [{breakdown: {issues}}]}]}), for {@link #attach}. */
    public static List<JsonObject> heatmapDays(JsonArray rows)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object row : rows == null ? new JsonArray() : rows)
        {
            for (Object cell : ((JsonObject) row).getJsonArray("cells", new JsonArray()))
            {
                if (((JsonObject) cell).getValue("breakdown") instanceof JsonObject breakdown && breakdown.containsKey("issues"))
                {
                    out.add(breakdown);
                }
            }
        }

        return out;
    }
}
