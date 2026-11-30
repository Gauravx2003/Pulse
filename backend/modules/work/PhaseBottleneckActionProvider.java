package com.pulse.modules.work;

import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.PhaseDwell;
import com.pulse.calc.work.WorkViewFormulas;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.modules.action_center.ActionItems;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Action Center items from phase bottlenecks (change phase-dwell-time-tracker, task 4.1, design.md decision 9; spec
 * insight/action-center "Phase bottleneck triggers"). For each report, from {@code work.openIssues}:
 * <ul>
 *   <li>one item per open issue flagged Review wait or QA wait ({@code phase.bottleneck}), keyed
 *       {@code work.phase-wait:<issue key>}, High past twice the threshold, else Medium;</li>
 *   <li>its main button Open opens the Issue drawer; it carries a Nudge action when rule {@code nudge} is on.</li>
 * </ul>
 * Dormant issues are never flagged ({@link PhaseDwell#bottleneck}), and a flagged In Review issue is not Stale, so
 * these items never feed the stale-issues item of {@link WorkloadActionProvider}.
 */
public final class PhaseBottleneckActionProvider implements ActionProvider
{
    public static final String KEY = "work.phase-wait";

    /** Key prefix of an item: {@code work.phase-wait:<issue key>}. */
    public static final String ITEM = KEY + ":";

    /** Id of the in-place Nudge action. */
    public static final String NUDGE = "nudge";

    private static final String SOURCE = "Phase bottleneck";

    @Override
    public String key()
    {
        return KEY;
    }

    @Override
    public Future<List<JsonObject>> actionsFor(JsonObject user, ModuleContext ctx)
    {
        return Reports.of(ctx, user).compose(people ->
        {
            List<Future<Object>> reads = new ArrayList<>();

            for (JsonObject person : people)
            {
                reads.add(ctx.calc().get(WorkloadFormulas.OPEN_ISSUES, new JsonObject().put("person", person.getString("id"))));
            }

            Future<Object> nudge = ctx.calc().get(WorkViewFormulas.NUDGE_ENABLED, new JsonObject());

            List<Future<?>> all = new ArrayList<>(reads);

            all.add(nudge);

            return Future.all(all).map(done ->
            {
                boolean nudges = !Boolean.FALSE.equals(nudge.result());

                List<JsonObject> items = new ArrayList<>();

                for (int i = 0; i < people.size(); i++)
                {
                    if (reads.get(i).result() instanceof JsonObject open && !ResultGuard.isNotApplicable(open))
                    {
                        items.addAll(items(people.get(i), open, nudges));
                    }
                }

                return items;
            });
        });
    }

    /** The items of one person from their {@code work.openIssues} value. */
    static List<JsonObject> items(JsonObject person, JsonObject open, boolean nudges)
    {
        String personId = person.getString("id");

        String name = person.getString("name");

        List<JsonObject> out = new ArrayList<>();

        for (Object o : open.getJsonArray("issues", new JsonArray()))
        {
            JsonObject issue = (JsonObject) o;

            JsonObject bottleneck = bottleneck(issue);

            if (bottleneck == null || issue.getBoolean("dormant", false))
            {
                continue;
            }

            out.add(item(personId, name, issue.getString("key"), bottleneck, nudges));
        }

        return out;
    }

    /**
     * The issue's {@code phase.bottleneck}, or null when it has none: read through the calc cache, a null value comes
     * back as the not-applicable marker, which is not a bottleneck.
     */
    private static JsonObject bottleneck(JsonObject issue)
    {
        Object phase = issue.getValue("phase");

        if (!(phase instanceof JsonObject p) || ResultGuard.isNotApplicable(p))
        {
            return null;
        }

        Object value = p.getValue("bottleneck");

        return value instanceof JsonObject b && !ResultGuard.isNotApplicable(b) && b.getString("flag") != null ? b : null;
    }

    private static JsonObject item(String personId, String name, String key, JsonObject bottleneck, boolean nudges)
    {
        String where = PhaseDwell.QA_WAIT.equals(bottleneck.getString("flag")) ? "QA" : "review";

        String text = key + " waiting in " + where + " · "
                + String.format(Locale.ROOT, "%.1f", bottleneck.getDouble("days", 0.0)) + " working days";

        String priority = ActionItems.HIGH.equals(bottleneck.getString("severity")) ? ActionItems.HIGH : ActionItems.MEDIUM;

        JsonObject target = ActionItems.target("work-items", null, personId).put("id", key);

        JsonArray actions = nudges
                ? new JsonArray().add(new JsonObject().put("id", NUDGE).put("label", "Nudge").put("issue", key))
                : null;

        return ActionItems.item(ITEM + key, priority, SOURCE, personId, name, text, "Open", target, actions);
    }
}
