package com.pulse.modules.training;

import com.pulse.platform.module.BadgeProvider;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * The Training menu badge (spec platform/notifications "Menu badges": training actions): the items in
 * the caller's Pending-for-you list (as a mentor or manager) plus, on their own plans, the actions waiting
 * for them and the feedback items not acknowledged yet (spec growth/training-mentoring "unacknowledged
 * items SHALL count in the menu badge"), the same count as My training's "Waiting for you".
 */
public final class TrainingBadge implements BadgeProvider
{
    @Override
    public String screen()
    {
        return "training";
    }

    @Override
    public Future<Integer> countFor(JsonObject user, ModuleContext ctx)
    {
        AssignmentService assignments = new AssignmentService(ctx);

        return Future.all(new MentoringService(ctx, assignments).pending(user), assignments.list(user, null)).map(all ->
        {
            int count = all.<JsonObject>resultAt(0).getJsonArray("items").size();

            // the caller's own plans: actions (sign-off) and feedback to acknowledge, as "Waiting for you"
            for (Object o : all.<JsonArray>resultAt(1))
            {
                JsonObject a = (JsonObject) o;

                if (a.getJsonArray("roles").contains("trainee"))
                {
                    count += a.getJsonArray("actions").size() + a.getLong("toAcknowledge", 0L).intValue();
                }
            }

            return count;
        });
    }
}
