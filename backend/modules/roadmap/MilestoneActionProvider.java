package com.pulse.modules.roadmap;

import com.pulse.modules.action_center.ActionItems;
import com.pulse.modules.work.Reports;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Action center items for a manager (spec growth/roadmap "Propose" and "Done"), one Medium item per
 * milestone of a report:
 * <ul>
 *   <li>{@link #KEY}: a milestone the report proposed, with Confirm, until it is confirmed;</li>
 *   <li>{@link #DONE_REQUESTED}: a pending Done request, with Review, until it is confirmed or sent back
 *       (roadmap-milestone-completion design decision 5).</li>
 * </ul>
 * The viewer's own milestones are skipped: nobody confirms or decides their own.
 */
public final class MilestoneActionProvider implements ActionProvider
{

    public static final String KEY = "roadmap.milestone-proposed";

    public static final String DONE_REQUESTED = "roadmap.milestone-done-requested";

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
            if (people.isEmpty())
            {
                return Future.succeededFuture(List.<JsonObject>of());
            }

            RoadmapRepository repo = new RoadmapRepository(ctx.sql());

            return ctx.policy().scope(user, PolicyService.DOMAIN_PERSON)
                    .compose(scope -> Future.all(repo.proposed(scope), repo.doneRequested(scope)))
                    .map(both ->
                    {
                        String own = user.getString("personId");

                        List<JsonObject> items = new ArrayList<>();

                        add(items, both.resultAt(0), own, KEY, "Milestone proposed: ", "Confirm");

                        add(items, both.resultAt(1), own, DONE_REQUESTED, "Done requested: ", "Review");

                        return items;
                    });
        });
    }

    private static void add(List<JsonObject> items, JsonArray rows, String own, String key, String prefix, String action)
    {
        for (Object row : rows)
        {
            JsonObject m = (JsonObject) row;

            if (m.getString("personId").equals(own))
            {
                continue;
            }

            items.add(ActionItems.item(key, ActionItems.MEDIUM, "Road map", m.getString("personId"), m.getString("personName"),
                    prefix + m.getString("title") + " (" + m.getString("when") + ")", action,
                    ActionItems.target("roadmap", null, m.getString("personId")).put("id", m.getString("id"))));
        }
    }
}
