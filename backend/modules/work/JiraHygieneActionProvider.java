package com.pulse.modules.work;

import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.HygieneFormulas;
import com.pulse.calc.work.JiraHygiene;
import com.pulse.modules.action_center.ActionItems;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Action Center items from the Jira hygiene pass (change jira-hygiene-and-slippage, task 5.2, design.md decision 8;
 * spec insight/action-center "Jira hygiene triggers"). For each report, from {@code work.jiraHygiene} (the hygiene
 * window, detected rows):
 * <ul>
 *   <li>one item per unreviewed late or silent End Time (Dev) push, High when both, else Medium; its main button
 *       opens the Issue drawer and it carries the in-place review actions Mark legit and Keep flagged / Nudge;</li>
 *   <li>one Low item counting the person's other unreviewed violations, opening their Jira violations section.</li>
 * </ul>
 * Ignored rows and rows already reviewed (legit or flagged) raise nothing.
 */
public final class JiraHygieneActionProvider implements ActionProvider
{
    public static final String KEY = "work.jira-hygiene";

    /** Key prefix of a push item: {@code work.jira-push:<violation id>}. */
    public static final String PUSH = "work.jira-push:";

    private static final String SOURCE = "Jira hygiene";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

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
                reads.add(ctx.calc().get(HygieneFormulas.HYGIENE, new JsonObject().put("person", person.getString("id"))));
            }

            return Future.all(reads).map(done ->
            {
                List<JsonObject> items = new ArrayList<>();

                for (int i = 0; i < people.size(); i++)
                {
                    if (reads.get(i).result() instanceof JsonObject h && !ResultGuard.isNotApplicable(h))
                    {
                        items.addAll(items(people.get(i), h));
                    }
                }

                return items;
            });
        });
    }

    /** The items of one person from their {@code work.jiraHygiene} value. */
    static List<JsonObject> items(JsonObject person, JsonObject hygiene)
    {
        String personId = person.getString("id");

        String name = person.getString("name");

        List<JsonObject> out = new ArrayList<>();

        int others = 0;

        for (Object o : hygiene.getJsonArray("items", new JsonArray()))
        {
            JsonObject row = (JsonObject) o;

            if (!"open".equals(row.getString("state")))
            {
                continue;
            }

            JsonObject detail = row.getJsonObject("detail", new JsonObject());

            boolean late = detail.getBoolean("late", false);

            boolean silent = detail.getBoolean("silent", false);

            if (JiraHygiene.END_PUSH.equals(row.getString("rule")) && (late || silent))
            {
                out.add(push(personId, name, row, detail, late, silent));
            }
            else
            {
                others++;
            }
        }

        if (others > 0)
        {
            out.add(ActionItems.item(KEY, ActionItems.LOW, SOURCE, personId, name,
                    others + " Jira hygiene violation" + (others == 1 ? "" : "s") + " to review",
                    "Review", ActionItems.target("overview", "jira-violations", personId)));
        }

        return out;
    }

    private static JsonObject push(String personId, String name, JsonObject row, JsonObject detail, boolean late,
                                   boolean silent)
    {
        String key = row.getString("issueKey");

        String how = late && silent ? "late, silent" : late ? "late" : "silent";

        String text = key + " · End Time (Dev) " + day(detail.getString("from")) + " → " + day(detail.getString("to"))
                + " · push " + detail.getValue("pushNo", 1) + " · " + how;

        JsonArray actions = new JsonArray()
                .add(action("legit", "Mark legit", row))
                .add(action("flagged", "Keep flagged / Nudge", row));

        JsonObject target = ActionItems.target("work-items", null, personId).put("id", key);

        return ActionItems.item(PUSH + row.getString("id"), late && silent ? ActionItems.HIGH : ActionItems.MEDIUM, SOURCE,
                personId, name, text, "Open", target, actions);
    }

    /** {@code {id, label, review, version}}: an in-place review of the violation at the version read. */
    private static JsonObject action(String id, String label, JsonObject row)
    {
        return new JsonObject()
                .put("id", id)
                .put("label", label)
                .put("review", row.getString("id"))
                .put("version", row.getInteger("version"));
    }

    /** {@code 10 Mar} from an ISO instant with offset; the text as given when it is not one. */
    private static String day(String iso)
    {
        if (iso == null)
        {
            return "?";
        }

        try
        {
            return OffsetDateTime.parse(iso).atZoneSameInstant(JiraHygiene.ZONE).format(DAY);
        }
        catch (DateTimeParseException e)
        {
            return iso;
        }
    }
}
