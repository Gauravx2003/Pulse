package com.pulse.modules.effort;

import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.modules.action_center.ActionItems;
import com.pulse.modules.work.Reports;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Action center items from effort (task 13.1, spec insight/action-center): days in the active sprint
 * with commits but no Jira worklog are Low per report; done extra-mile items awaiting confirmation are
 * one Medium team item for a holder of {@code effort.confirm}. Risk Appetite candidates (change
 * risk-appetite-rm-confirmation, design.md decision 5) are left out of that count: each pending one is its own Medium
 * item with the in-place actions Confirm and Reject ({@code {id, label, item, version}}), for the same holder.
 */
public final class EffortActionProvider implements ActionProvider
{

    public static final String CODE_ONLY = "effort.code-only";

    public static final String TO_CONFIRM = "effort.to-confirm";

    public static final String RISK_CANDIDATES = "effort.risk-candidates";

    /** The key of one Risk Appetite candidate's item, followed by the extra item's id. */
    public static final String RISK_CANDIDATE = "effort.risk-candidate:";

    /** The label of each Risk Appetite signal in an item's text. */
    static final Map<String, String> SIGNALS = Map.of("blocker", "Raised early", "poc", "POC / spike", "refactor", "Refactor / perf");

    private final String key;

    private EffortActionProvider(String key)
    {
        this.key = key;
    }

    public static List<ActionProvider> all()
    {
        return List.of(new EffortActionProvider(CODE_ONLY), new EffortActionProvider(TO_CONFIRM),
                new EffortActionProvider(RISK_CANDIDATES));
    }

    @Override
    public String key()
    {
        return key;
    }

    @Override
    public Future<List<JsonObject>> actionsFor(JsonObject user, ModuleContext ctx)
    {
        return Reports.of(ctx, user).compose(people -> switch (key)
        {
            case CODE_ONLY -> codeOnly(ctx, people);
            case RISK_CANDIDATES -> riskCandidates(ctx, user, people);
            default -> toConfirm(ctx, user, people);
        });
    }

    private Future<List<JsonObject>> codeOnly(ModuleContext ctx, List<JsonObject> people)
    {
        return ctx.calc().get("core.periods", new JsonObject()).compose(periods ->
        {
            Object sprint = ((JsonObject) periods).getValue("activeSprint");

            if (!(sprint instanceof String key) || people.isEmpty())
            {
                return Future.succeededFuture(List.<JsonObject>of());
            }

            List<Future<Object>> work = new ArrayList<>();

            for (JsonObject person : people)
            {
                work.add(ctx.calc().get(WorkloadFormulas.PERIOD_WORK, new JsonObject().put("person", person.getString("id"))
                        .put("period", key)));
            }

            return Future.all(work).map(done ->
            {
                List<JsonObject> items = new ArrayList<>();

                for (int i = 0; i < people.size(); i++)
                {
                    int days = work.get(i).result() instanceof JsonObject w ? w.getInteger("codeOnly", 0) : 0;

                    if (days > 0)
                    {
                        JsonObject person = people.get(i);

                        items.add(ActionItems.item(CODE_ONLY, ActionItems.LOW, "Effort", person.getString("id"), person.getString("name"),
                                days + (days == 1 ? " day" : " days") + " with commits but no Jira worklog", "Open",
                                ActionItems.target("effort", "person", person.getString("id"))));
                    }
                }

                return items;
            });
        });
    }

    private Future<List<JsonObject>> toConfirm(ModuleContext ctx, JsonObject user, List<JsonObject> people)
    {
        if (!PolicyService.permissions(user).contains("effort.confirm") || people.isEmpty())
        {
            return Future.succeededFuture(List.of());
        }

        UUID[] ids = people.stream().map(p -> UUID.fromString(p.getString("id"))).toArray(UUID[]::new);

        return ctx.sql().queryOne("""
                SELECT count(*) AS waiting FROM extra_items
                WHERE state = 'pending' AND is_done AND kind <> 'risk' AND person_id = ANY($1)""", Tuple.of(ids))
                .map(row ->
                {
                    long waiting = row.getLong("waiting");

                    return waiting == 0 ? List.<JsonObject>of() : List.of(ActionItems.item(TO_CONFIRM, ActionItems.MEDIUM,
                            "Extra-mile points", null, ActionItems.TEAM,
                            waiting + " done " + (waiting == 1 ? "item" : "items") + " waiting for your confirmation", "Review",
                            ActionItems.target("effort", "team", null)));
                });
    }

    private Future<List<JsonObject>> riskCandidates(ModuleContext ctx, JsonObject user, List<JsonObject> people)
    {
        if (!PolicyService.permissions(user).contains("effort.confirm") || people.isEmpty())
        {
            return Future.succeededFuture(List.of());
        }

        UUID[] ids = people.stream().map(p -> UUID.fromString(p.getString("id"))).toArray(UUID[]::new);

        return ctx.sql().queryList("""
                SELECT x.id::text AS id, x.version, x.signal, x.ref, x.title, x.person_id::text AS "personId", p.name,
                       coalesce((SELECT i.html_url FROM issues i WHERE i.key = x.ref AND i.html_url IS NOT NULL
                                 ORDER BY i.updated_at DESC LIMIT 1),
                                (SELECT pr.url FROM pull_requests pr WHERE 'PR ' || pr.number = x.ref AND pr.url IS NOT NULL
                                 ORDER BY pr.merged_at DESC NULLS LAST LIMIT 1)) AS url
                FROM extra_items x JOIN people p ON p.id = x.person_id
                WHERE x.kind = 'risk' AND x.state = 'pending' AND x.is_done AND x.person_id = ANY($1)
                ORDER BY x.occurred_on, x.id""", Tuple.of(ids))
                .map(rows ->
                {
                    List<JsonObject> items = new ArrayList<>();

                    for (Object o : rows)
                    {
                        JsonObject row = (JsonObject) o;

                        String text = "Risk Appetite candidate · " + SIGNALS.getOrDefault(row.getString("signal"), row.getString("signal"))
                                + ": " + row.getString("ref") + " · " + row.getString("title");

                        JsonArray actions = new JsonArray()
                                .add(decision("confirm", "\u2713 Confirm", row))
                                .add(decision("reject", "\u2715 Reject", row));

                        // the one button opens the issue in Jira (the PR in TFS for a refactor / perf PR) in a new tab;
                        // only a candidate whose ref is not synced opens the person's Effort tab
                        String url = row.getString("url");

                        JsonObject target = ActionItems.target("effort", "person", row.getString("personId"));

                        String button = "Open";

                        if (url != null)
                        {
                            target.put("url", url);

                            button = row.getString("ref").startsWith("PR ") ? "Open PR" : "Open in Jira";
                        }

                        items.add(ActionItems.item(RISK_CANDIDATE + row.getString("id"), ActionItems.MEDIUM, "Risk Appetite",
                                row.getString("personId"), row.getString("name"), text, button, target, actions));
                    }

                    return items;
                });
    }

    /** {@code {id, label, item, version}}: an in-place confirm or reject of the extra item at the version read. */
    private static JsonObject decision(String id, String label, JsonObject row)
    {
        return new JsonObject()
                .put("id", id)
                .put("label", label)
                .put("item", row.getString("id"))
                .put("version", row.getInteger("version"));
    }
}
