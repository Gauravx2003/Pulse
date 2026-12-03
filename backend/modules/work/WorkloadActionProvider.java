package com.pulse.modules.work;

import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.WorkFormulas;
import com.pulse.calc.work.WorkViewFormulas;
import com.pulse.calc.work.Workload;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.modules.action_center.ActionItems;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Action center items from the live sprint (task 13.1, spec insight/action-center "Work and people
 * triggers"): a report over the overload threshold (the Critical band, above rule {@code over}) is High
 * with Rebalance, never an onboarding joiner; {@code staleItems} (2) or more stale issues is Medium, the
 * count read from {@code work.thresholds}.
 *
 * <p>Stale issues are the live sprint's (Stale, Overdue or Not started, as before) and, with or without an
 * active sprint, every open issue of {@code work.openIssues} that is Stale or Overdue and not dormant (change
 * jira-open-issue-flags decision 4); an issue in both counts once. The item reads
 * "3 issues need attention: 1 overdue, 2 stale (PROJ-1, PROJ-2, PROJ-3)", each issue counted under its first
 * reason in the order overdue, stale, not started.
 */
public final class WorkloadActionProvider implements ActionProvider
{

    public static final String OVERLOAD = "work.overload";

    public static final String STALE = "work.stale";

    private static final String CRITICAL = "Critical";

    private final String key;

    private WorkloadActionProvider(String key)
    {
        this.key = key;
    }

    public static List<ActionProvider> all()
    {
        return List.of(new WorkloadActionProvider(OVERLOAD), new WorkloadActionProvider(STALE));
    }

    @Override
    public String key()
    {
        return key;
    }

    @Override
    public Future<List<JsonObject>> actionsFor(JsonObject user, ModuleContext ctx)
    {
        return Reports.of(ctx, user).compose(people ->
        {
            List<Future<Object>> live = new ArrayList<>();

            List<Future<Object>> onboarding = new ArrayList<>();

            List<Future<Object>> open = new ArrayList<>();

            for (JsonObject person : people)
            {
                JsonObject params = new JsonObject().put("person", person.getString("id"));

                live.add(ctx.calc().get(WorkloadFormulas.LIVE_SPRINT, params));

                onboarding.add(OVERLOAD.equals(key) ? ctx.calc().get(WorkViewFormulas.ONBOARDING, params)
                        : Future.succeededFuture(null));

                open.add(STALE.equals(key) ? ctx.calc().get(WorkloadFormulas.OPEN_ISSUES, params) : Future.succeededFuture(null));
            }

            Future<Object> thresholds = ctx.calc().get(WorkFormulas.THRESHOLDS, new JsonObject());

            List<Future<?>> all = new ArrayList<>(live);

            all.addAll(onboarding);

            all.addAll(open);

            all.add(thresholds);

            return Future.all(all).map(done ->
            {
                List<JsonObject> items = new ArrayList<>();

                int staleItems = ((JsonObject) thresholds.result()).getInteger("staleItems");

                for (int i = 0; i < people.size(); i++)
                {
                    JsonObject person = people.get(i);

                    JsonObject m = live.get(i).result() instanceof JsonObject l && !ResultGuard.isNotApplicable(l) ? l : null;

                    if (STALE.equals(key))
                    {
                        Map<String, String> reasons = staleReasons(m, open.get(i).result());

                        List<String> stale = new ArrayList<>(reasons.keySet());

                        if (stale.size() >= staleItems)
                        {
                            items.add(ActionItems.item(key, ActionItems.MEDIUM, "Work items", person.getString("id"),
                                    person.getString("name"), staleText(reasons),
                                    "Open", ActionItems.target("work-items", null, person.getString("id"))
                                            .put("view", "open").put("keys", new JsonArray(new ArrayList<Object>(stale)))));
                        }

                        continue;
                    }

                    if (m == null)
                    {
                        continue;
                    }

                    String sprint = m.getString("sprintName", m.getString("sprint", ""));

                    boolean joiner = onboarding.get(i).result() instanceof JsonObject plan && !ResultGuard.isNotApplicable(plan);

                    JsonArray band = m.getJsonArray("band", new JsonArray());

                    if (!joiner && band.size() > 1 && CRITICAL.equals(band.getString(1)))
                    {
                        items.add(ActionItems.item(key, ActionItems.HIGH, "Workload", person.getString("id"), person.getString("name"),
                                "At " + m.getValue("util") + "% of capacity in " + sprint + " — "
                                        + String.format(Locale.ROOT, "%.1f", m.getDouble("work", 0.0)) + " d of work for "
                                        + m.getValue("cap") + " d",
                                "Rebalance", ActionItems.target("utilization", null, null)));
                    }
                }

                return items;
            });
        });
    }

    /** The reasons, in the order an issue is counted under the first it has. */
    static final List<String> REASONS = List.of("Overdue", "Stale", "Not started");

    /**
     * The stale issues of one person, key to reason: the live sprint's {@code stale} (none without an active sprint,
     * reasons from its {@code staleFlags}), then the open issues that are Stale or Overdue and not dormant, each key
     * once under its first reason of {@link #REASONS}.
     */
    static Map<String, String> staleReasons(JsonObject live, Object open)
    {
        Map<String, Set<String>> flags = new LinkedHashMap<>();

        if (live != null)
        {
            JsonObject byKey = live.getJsonObject("staleFlags", new JsonObject());

            live.getJsonArray("stale", new JsonArray()).forEach(k ->
            {
                Set<String> labels = flags.computeIfAbsent(String.valueOf(k), x -> new LinkedHashSet<>());

                byKey.getJsonArray(String.valueOf(k), new JsonArray()).forEach(l -> labels.add(String.valueOf(l)));
            });
        }

        if (open instanceof JsonObject o && !ResultGuard.isNotApplicable(o))
        {
            for (Object item : o.getJsonArray("issues", new JsonArray()))
            {
                JsonObject issue = (JsonObject) item;

                if (issue.getBoolean("dormant", false))
                {
                    continue;
                }

                for (String label : List.of("Overdue", "Stale"))
                {
                    if (Workload.hasFlag(issue, label))
                    {
                        flags.computeIfAbsent(issue.getString("key"), x -> new LinkedHashSet<>()).add(label);
                    }
                }
            }
        }

        Map<String, String> out = new LinkedHashMap<>();

        flags.forEach((k, labels) -> out.put(k, REASONS.stream().filter(labels::contains).findFirst().orElse("Stale")));

        return out;
    }

    /** "3 issues need attention: 1 overdue, 2 stale (PROJ-1, PROJ-2, PROJ-3)". */
    static String staleText(Map<String, String> reasons)
    {
        List<String> parts = new ArrayList<>();

        for (String reason : REASONS)
        {
            long n = reasons.values().stream().filter(reason::equals).count();

            if (n > 0)
            {
                parts.add(n + " " + reason.toLowerCase(Locale.ROOT));
            }
        }

        int count = reasons.size();

        return count + (count == 1 ? " issue needs" : " issues need") + " attention: " + String.join(", ", parts)
                + " (" + String.join(", ", reasons.keySet()) + ")";
    }
}
