package com.pulse.modules.bugs;

import com.pulse.modules.action_center.ActionItems;
import com.pulse.modules.work.Reports;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.List;
import java.util.UUID;

/**
 * Action center items from Bugs &amp; support (task 13.1, spec insight/action-center "Effort, training, review and
 * quality triggers", change bugs-support-live-redesign): open High or Critical bugs assigned to the reports, and
 * those nobody is assigned to, are one Medium team item. There is no dispute trigger: bugs carry no code
 * attribution to dispute.
 */
public final class BugActionProvider implements ActionProvider
{

    public static final String HIGH_SEVERITY = "bugs.high-severity";

    public static List<ActionProvider> all()
    {
        return List.of(new BugActionProvider());
    }

    @Override
    public String key()
    {
        return HIGH_SEVERITY;
    }

    @Override
    public Future<List<JsonObject>> actionsFor(JsonObject user, ModuleContext ctx)
    {
        return Reports.of(ctx, user).compose(people -> people.isEmpty() ? Future.succeededFuture(List.<JsonObject>of())
                : highSeverity(ctx, people));
    }

    private Future<List<JsonObject>> highSeverity(ModuleContext ctx, List<JsonObject> people)
    {
        UUID[] ids = people.stream().map(p -> UUID.fromString(p.getString("id"))).toArray(UUID[]::new);

        return ctx.sql().queryList("""
                SELECT key FROM bugs_current
                WHERE status <> 'Resolved' AND severity IN ('Critical', 'High') AND (assignee_id = ANY($1) OR NOT assigned)
                ORDER BY reported_on, key""", Tuple.of(ids))
                .map(rows ->
                {
                    if (rows.isEmpty())
                    {
                        return List.of();
                    }

                    List<String> keys = rows.stream().map(r -> ((JsonObject) r).getString("key")).toList();

                    return List.of(ActionItems.item(HIGH_SEVERITY, ActionItems.MEDIUM, "Bugs", null, ActionItems.TEAM,
                            keys.size() + " high-severity " + (keys.size() == 1 ? "bug" : "bugs") + " open (" + String.join(", ", keys) + ")",
                            "Open", ActionItems.target("bugs", "team", null)));
                });
    }
}
